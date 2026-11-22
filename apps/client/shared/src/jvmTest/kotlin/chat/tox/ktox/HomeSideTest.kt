package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.ChatId
import chat.tox.sync.Content
import chat.tox.sync.DeviceInfo
import chat.tox.sync.EventId
import chat.tox.sync.EventStore
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.PublicKey
import chat.tox.sync.Scope
import chat.tox.sync.SessionMessage
import chat.tox.sync.Subject
import chat.tox.sync.Value
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import java.io.File
import java.lang.reflect.Proxy
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeSideTest {
    private val dir = createTempDirectory("ktox-home-side").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun aGroupFileFromBeforeTheFirstDeviceIsAFileForTheDevices() {
        val group =
            Group(
                GroupId.numbered(9),
                "Club",
                "",
                ToxGroupPrivacyState.PRIVATE,
                true,
                emptyList(),
                ToxGroupRole.FOUNDER,
                "",
                0,
                false,
                0,
                null,
                null,
            )
        val picture = File(dir, "cat.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val client =
            Proxy.newProxyInstance(
                HomeClient::class.java.classLoader,
                arrayOf(HomeClient::class.java),
            ) { _, _, _ -> null } as HomeClient
        Store(File(dir, "chats.db").path, TestPlatform()::openDatabase).use { store ->
            store.addGroupMessage(
                GroupMessage(
                    GroupMessageId(0),
                    group.id,
                    null,
                    "Me",
                    true,
                    false,
                    false,
                    "",
                    0,
                    true,
                    file = FileTransfer(picture.name, 3, FileState.DONE, 3, picture),
                ),
            )
            val me = PublicKey(Bytes.of(ByteArray(32) { 1 }))
            HomeSide(client, store, Home(me, store) { _, _ -> }) {
                DeviceInfo("kTox", "", "", emptyList())
            }.backfill(ClientState(groups = listOf(group)))

            val written = store.eventsByRank(GraphId.chat(ChatId.Group(group.id.bytes))).map { it.event.content }
            assertEquals(listOf(Content.File::class, Content.FileEnded::class), written.map { it::class })
            assertEquals("cat.png", (written[0] as Content.File).name)
        }
    }

    private fun key(byte: Byte) = PublicKey(Bytes.of(ByteArray(32) { byte }))

    /** Send changes from a device in reverse order. Return what the home asks for, and whether it keeps each change. */
    private fun changes(vararg contents: Content): Pair<List<Int>, List<Boolean>> {
        val phone = key(2)
        val asked = mutableListOf<EventId>()
        Store(File(dir, "home.db").path, TestPlatform()::openDatabase).use { store ->
            val home = Home(key(1), store) { _, sent -> asked += sent.filterIsInstance<SessionMessage.Want>().flatMap { it.ids } }
            home.named(phone, "Phone")
            home.online(phone)
            val device = EventStore()
            val events = contents.map { device.create(home.graph, phone, 0, it) }
            val messages = listOf(SessionMessage.hello) + events.reversed().map { (_, bytes) -> SessionMessage.Events(listOf(bytes)) }
            for (packet in messages.flatMap { Frame.frames(it.encode()) }) home.received(phone, packet.toByteArray())
            val ids = events.map { it.first }
            return asked.map { ids.indexOf(it) } to ids.map { home.index.member(it) }
        }
    }

    private val rename = Content.Wish(Subject.Account, Value.Name("Me"))

    @Test
    fun aHomeKeepsAChangeForARemovedFriend() {
        val chat = Scope.Conversation(GraphId.friend(key(1), key(3)))
        assertEquals(listOf(0) to listOf(true, true), changes(Content.ClearSetting(chat, 0u), rename))
    }

    @Test
    fun aHomeAsksOnlyOnceForAnEventThatItCantTake() {
        // A device can't write facts.
        assertEquals(listOf(0) to listOf(false, false), changes(Content.Fact(Subject.Account, Value.Name("Me")), rename))
    }
}
