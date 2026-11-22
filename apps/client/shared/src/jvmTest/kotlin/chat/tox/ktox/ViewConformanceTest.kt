package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.ChatId
import chat.tox.sync.Content
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.Json
import chat.tox.sync.PublicKey
import chat.tox.sync.Subject
import chat.tox.sync.Value
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail

/** Runs the view cases of the sync conformance cases against kTox. Every client runs them, to show chats alike. */
class ViewConformanceTest {
    private val dirs = mutableListOf<File>()

    @AfterTest
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    @Test
    fun views() = check("view.json")

    @Test
    fun randomViews() = check("view_random.json")

    private fun check(name: String) {
        val text =
            ViewConformanceTest::class.java.getResourceAsStream("/conformance/$name")?.use { it.readBytes().decodeToString() }
                ?: fail("No $name in the resources")
        val file = Json.parse(text) as Map<*, *>
        val me = ((file["keys"] as Map<*, *>)["me"] as String).unhex()
        val failures =
            (file["views"] as List<*>).mapNotNull { case ->
                case as Map<*, *>
                val expected = Json.encode(case["view"])
                val actual = Json.encode(view(me, case))
                if (expected == actual) null else "${case["name"]} ${case["story"] ?: ""}\n  expected $expected\n  actual   $actual"
            }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /** Gets the view of the case's chat on a profile linked to the account. */
    private fun view(
        me: ByteArray,
        case: Map<*, *>,
    ): List<Map<String, Any?>> =
        runBlocking {
            val dir = createTempDirectory("ktox-view").toFile().also(dirs::add)
            val platform = TestPlatform()
            val account = PublicKey(Bytes.of(me))
            val chat = case["chat"] as Map<*, *>
            val friend = (chat["friend"] as String?)?.let { PublicKey(Bytes.of(it.unhex())) }
            val group = (chat["group"] as String?)?.let { ChatId.Group(Bytes.of(it.unhex())) }
            // Without this event, the profile has no such chat.
            val has =
                if (friend !=
                    null
                ) {
                    Content.WantFriend(friend, null, null)
                } else {
                    Content.Fact(Subject.Chat(group!!), Value.Joined(true))
                }
            val events =
                listOf(Event(GraphId.account(account), account, emptyList(), 0u, 0, has).encode()) +
                    (case["events"] as List<*>).map { Bytes.of(((it as Map<*, *>)["bytes"] as String).unhex()) }
            Store(File(dir, "chats.db").path, platform::openDatabase).use { store ->
                store.addEvents(events.map { Triple(EventId.of(it), Event.decode(it).getOrThrow(), it) })
            }
            // Store the blobs that the device has already.
            File(dir, "blobs").mkdirs()
            for (blob in (case["held"] as List<*>?).orEmpty()) File(File(dir, "blobs"), blob as String).writeBytes(byteArrayOf(1, 2, 3))
            // The home never answers: the profile shows only the stored events.
            Link(address(me).hex(), "00112233445566778899aabbccddeeff", 0).write(dir, platform)
            val client = LinkedClient(dir, ProfileId("1"), platform, CallLine(), emptyList())
            client.start()
            try {
                val count = (case["view"] as List<*>).size
                withTimeout(TIMEOUT_MS) {
                    if (friend != null) {
                        val key = FriendKey(friend.bytes.hex())
                        client.state.first { it.friends.any { f -> f.key == key } }
                        client.open(key)
                        client.state
                            .first { it.chat?.messages?.size == count }
                            .chat!!
                            .messages
                            .map(::entry)
                    } else {
                        val id = GroupId(group!!.id.hex())
                        client.state.first { it.groups.any { g -> g.id == id } }
                        client.openGroup(id)
                        client.state
                            .first { it.groupChat?.messages?.size == count }
                            .groupChat!!
                            .messages
                            .map(::entry)
                    }
                }
            } finally {
                client.close()
            }
        }

    /** The Tox address of [key], with no nospam. */
    private fun address(key: ByteArray): Bytes {
        val bytes = key + ByteArray(4)
        val check = ByteArray(2)
        bytes.forEachIndexed { i, b -> check[i % 2] = (check[i % 2].toInt() xor b.toInt()).toByte() }
        return Bytes.of(bytes + check)
    }

    private fun entry(m: Message): Map<String, Any?> {
        val state =
            when {
                !m.outgoing -> "received"
                m.refused != null || m.file?.state == FileState.CANCELLED -> "failed"
                m.file?.state == FileState.DONE || (m.file == null && m.delivered) -> "delivered"
                m.file == null && m.sent -> "sent"
                else -> "pending"
            }
        return entry(m.file, m.text, m.outgoing, state, m.refused)
    }

    private fun entry(m: GroupMessage): Map<String, Any?> {
        val state =
            when {
                !m.outgoing -> "received"
                m.refused != null || m.file?.state == FileState.CANCELLED -> "failed"
                m.file?.state == FileState.DONE || (m.file == null && m.sent) -> "sent"
                else -> "pending"
            }
        return entry(m.file, m.text, m.outgoing, state, m.refused)
    }

    private fun entry(
        file: FileTransfer?,
        text: String,
        mine: Boolean,
        state: String,
        reason: String?,
    ): Map<String, Any?> =
        listOfNotNull(
            "kind" to if (file != null) "file" else "text",
            "text" to (file?.name ?: text),
            "mine" to mine,
            "state" to state,
            reason?.let { "reason" to it },
        ).toMap()

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
