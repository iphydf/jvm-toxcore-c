package chat.tox.ktox

import chat.tox.sync.AccountState
import chat.tox.sync.Bytes
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.Json
import chat.tox.sync.PublicKey
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.fail

/**
 * Run `device.json` conformance cases against a kTox device. Every implementation runs these cases to verify
 * identical behaviour.
 */
class LinkedConformanceTest {
    private val dirs = mutableListOf<File>()

    @AfterTest
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    @Test
    fun devices() {
        val text =
            LinkedConformanceTest::class.java.getResourceAsStream("/conformance/device.json")?.use { it.readBytes().decodeToString() }
                ?: fail("No device.json in the resources")
        val file = Json.parse(text) as Map<*, *>
        val failures =
            (file["devices"] as List<*>).mapNotNull { case ->
                case as Map<*, *>
                val expected = case["accepts"] as List<*>
                val actual = accepts(file, case)
                if (expected == actual) null else "${case["name"]}\n  expected $expected\n  actual   $actual"
            }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /** Get the labels of the files that the device accepts without asking. */
    private fun accepts(
        file: Map<*, *>,
        case: Map<*, *>,
    ): List<String> {
        val keys = file["keys"] as Map<*, *>
        val me = PublicKey(Bytes.of((keys["me"] as String).unhex()))
        val device = PublicKey(Bytes.of((keys["device"] as String).unhex()))
        val events =
            (case["events"] as List<*>).map {
                it as Map<*, *>
                it["label"] as String to Bytes.of((it["bytes"] as String).unhex())
            }
        val dir = createTempDirectory("ktox-device").toFile().also(dirs::add)
        Store(File(dir, "chats.db").path, TestPlatform()::openDatabase).use { store ->
            store.addEvents(events.map { (_, bytes) -> Triple(EventId.of(bytes), Event.decode(bytes).getOrThrow(), bytes) })
            val account = AccountState()
            for (e in store.eventsByRank(GraphId.account(me))) account.apply(e.id, e.event.content)
            val friendChats = account.friendKeys(me, device).map { GraphId.friend(me, it) }.toSet()
            val offered = store.events(events.map { (_, bytes) -> EventId.of(bytes) })
            val accepted = store.autoAccepted(offered, friendChats, (file["auto_accept"] as Number).toLong()).map { it.id }
            return events.filter { (_, bytes) -> EventId.of(bytes) in accepted }.map { it.first }
        }
    }
}
