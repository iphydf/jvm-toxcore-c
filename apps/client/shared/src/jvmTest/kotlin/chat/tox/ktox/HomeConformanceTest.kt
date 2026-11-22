package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.Content
import chat.tox.sync.DeviceInfo
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.Json
import chat.tox.sync.PublicKey
import chat.tox.sync.SessionMessage
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import java.io.File
import java.lang.reflect.Proxy
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail

/**
 * Run the home cases from `home.json` against a kTox home. Every home runs them, so that all homes treat the events of
 * a device alike.
 */
class HomeConformanceTest {
    private val dirs = mutableListOf<File>()

    @AfterTest
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    @Test
    fun homes() {
        val text =
            HomeConformanceTest::class.java.getResourceAsStream("/conformance/home.json")?.use { it.readBytes().decodeToString() }
                ?: fail("No home.json in the resources")
        val file = Json.parse(text) as Map<*, *>
        val failures =
            (file["homes"] as List<*>).mapNotNull { case ->
                case as Map<*, *>
                val expected = chosen(case["outcome"])
                val away = case["away"]?.let(::chosen)
                val (waiting, actual) = outcome(file, case)
                if (expected == actual && waiting == away) {
                    null
                } else {
                    "${case["name"]}\n  expected $away $expected\n  actual   $waiting $actual"
                }
            }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /** Some outcomes depend on whether the home shares files in groups. kTox does. */
    private fun chosen(outcome: Any?) =
        when (outcome) {
            is String -> outcome
            else -> (outcome as Map<*, *>)["with_group_files"] as String
        }

    /**
     * Give the case's event to a home in the chats of the file, and name the outcome. A case with `away` gets two
     * outcomes: one while the home is out of the groups, and one after it restarts and is back.
     */
    private fun outcome(
        file: Map<*, *>,
        case: Map<*, *>,
    ): Pair<String?, String> {
        val keys = file["keys"] as Map<*, *>
        val me = PublicKey(Bytes.of((keys["me"] as String).unhex()))
        val device = PublicKey(Bytes.of((keys["device"] as String).unhex()))
        val chats = file["home"] as Map<*, *>

        fun hexes(kind: String) = (chats[kind] as List<*>).map { it as String }

        val dir = createTempDirectory("ktox-home").toFile().also(dirs::add)
        val platform = TestPlatform()
        val sent = mutableListOf<SessionMessage>()
        val calls = mutableListOf<String>()
        // The client records which methods the home calls.
        val client =
            Proxy.newProxyInstance(HomeClient::class.java.classLoader, arrayOf(HomeClient::class.java)) { _, method, _ ->
                // Kotlin adds a hash to the JVM names of methods that take value classes.
                calls.add(method.name.substringBefore('-'))
                null
            } as HomeClient
        Store(File(dir, "chats.db").path, platform::openDatabase).use { store ->
            // Add the device to the account.
            val paired = Event(GraphId.account(me), me, emptyList(), 0u, 0, Content.Device(device, "Device")).encode()
            store.addEvents(listOf(Triple(EventId.of(paired), Event.decode(paired).getOrThrow(), paired)))

            fun started() = Home(me, store) { to, messages -> if (to == device) sent.addAll(messages) }
            val home = started()
            val side = HomeSide(client, store, home) { DeviceInfo("kTox", "", "", emptyList()) }
            val state =
                ClientState(
                    friends =
                        hexes("friends").map {
                            Friend(FriendKey.parse(it)!!, "Friend", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, null, null)
                        },
                    groups =
                        hexes("groups").map { group(it, GroupKind.GROUP) } +
                            hexes("conferences").map { group(it, GroupKind.CONFERENCE) } +
                            hexes("away").map { group(it, GroupKind.GROUP).copy(connected = false) },
                )

            fun fromDevice(message: SessionMessage) = Frame.frames(message.encode()).mapNotNull { home.received(device, it.toByteArray()) }

            // Write the chats of the client into the account, like a real home. The first reconcile includes the
            // gone groups, which records them in the account. Then Tox loses the gone groups.
            val gone = hexes("gone").map { group(it, GroupKind.GROUP) }
            side.reconcile(state.copy(groups = state.groups + gone))
            side.reconcile(state)
            home.online(device)
            fromDevice(SessionMessage.hello)
            val event = Bytes.of((((case["events"] as List<*>)[0] as Map<*, *>)["bytes"] as String).unhex())
            sent.clear()
            for (taken in fromDevice(SessionMessage.Events(listOf(event)))) {
                if (taken is Home.Taken.Events) side.taken(taken.events, state)
            }
            val id = EventId.of(event)

            fun named(): String {
                val refused =
                    sent.filterIsInstance<SessionMessage.Events>().flatMap { it.events }.any {
                        (Event.decode(it).getOrNull()?.content as? Content.Refused)?.event == id
                    }
                val account = Event.decode(event).getOrNull()?.graph == GraphId.account(me)
                return when {
                    refused -> "refused"

                    account -> if (store.eventBytes(listOf(id)).isEmpty()) "dropped" else "kept"

                    "sendFor" in calls || "sendGroupFor" in calls -> "sends"

                    // The client will then fetch the device blob.
                    "sendFileFor" in calls || "shareFileFor" in calls -> "fetches"

                    else -> "dropped"
                }
            }
            if (case["away"] == null) return null to named()
            val waiting = named()
            if (waiting != "dropped") return waiting to waiting
            // Restart the home. It is not in the away and gone groups until it reconnects.
            val restarted = HomeSide(client, store, started()) { DeviceInfo("kTox", "", "", emptyList()) }
            restarted.reconcile(state)
            val back = state.groups.map { it.copy(connected = true) } + gone
            restarted.reconcile(state.copy(groups = back))
            return "waits" to named()
        }
    }

    private fun group(
        hex: String,
        kind: GroupKind,
    ) = Group(
        GroupId.parse(hex)!!,
        "Group",
        "",
        ToxGroupPrivacyState.PRIVATE,
        true,
        emptyList(),
        ToxGroupRole.USER,
        "",
        0,
        false,
        0,
        null,
        null,
        kind = kind,
    )
}
