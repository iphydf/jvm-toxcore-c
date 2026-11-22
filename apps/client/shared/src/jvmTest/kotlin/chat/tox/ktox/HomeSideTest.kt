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
import chat.tox.sync.ReadMark
import chat.tox.sync.Scope
import chat.tox.sync.SessionMessage
import chat.tox.sync.Subject
import chat.tox.sync.Value
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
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

    /** Tox also reports a device as online when it switches between TCP and UDP. The device may not notice that. */
    @Test
    fun aHomeKeepsSyncingIfTheConnectionToADeviceChanges() {
        val phone = key(2)
        val pushed = mutableListOf<SessionMessage>()
        Store(File(dir, "home.db").path, TestPlatform()::openDatabase).use { store ->
            val home = Home(key(1), store) { _, sent -> pushed += sent }
            home.named(phone, "Phone")
            home.online(phone)
            for (packet in Frame.frames(SessionMessage.hello.encode())) home.received(phone, packet.toByteArray())
            home.online(phone)
            pushed.clear()
            home.named(phone, "Tablet")
            assertEquals(listOf(SessionMessage.Events::class), pushed.map { it::class })
        }
    }

    @Test
    fun aHomeAsksOnlyOnceForAnEventThatItCantTake() {
        // A device can't write facts.
        assertEquals(listOf(0) to listOf(false, false), changes(Content.Fact(Subject.Account, Value.Name("Me")), rename))
    }

    private val bob = FriendKey.of(key(3))
    private val bobsChat = GraphId.friend(key(1), bob.pk)
    private val allRead =
        ClientState(friends = listOf(Friend(bob, "Bob", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, null, null)))

    /** Start a home from [store] and connect a phone. */
    private inner class Started(
        store: Store,
    ) {
        private val phone = key(2)
        private val sent = mutableListOf<SessionMessage>()

        /** The read marks that the phone got. */
        val marks get() = sent.filterIsInstance<SessionMessage.Read>().flatMap { it.marks }

        /** How many times the phone read a chat here. */
        var reads = 0
            private set
        private val client =
            Proxy.newProxyInstance(HomeClient::class.java.classLoader, arrayOf(HomeClient::class.java)) { _, method, _ ->
                // Kotlin adds a hash to the JVM names of methods that take value classes.
                if (method.name.substringBefore('-') == "readHere") reads++
                null
            } as HomeClient
        private val home = Home(key(1), store) { _, messages -> sent += messages }
        val side = HomeSide(client, store, home) { DeviceInfo("kTox", "", "", emptyList()) }

        init {
            home.named(phone, "Phone")
            home.online(phone)
            fromPhone(SessionMessage.hello)
        }

        fun fromPhone(message: SessionMessage) {
            for (packet in Frame.frames(message.encode())) {
                (home.received(phone, packet.toByteArray()) as? Home.Taken.Read)?.let { side.readMarks(it.marks, allRead) }
            }
        }
    }

    /** Get two messages from Bob. Test with the read marks for both. */
    private fun twoMessages(use: (Store, ReadMark, ReadMark) -> Unit) =
        Store(File(dir, "home.db").path, TestPlatform()::openDatabase).use { store ->
            for (text in listOf("Hi", "Still there?")) {
                Started(store).side.received(store.addMessage(bob, outgoing = false, action = false, text, 1, delivered = true), "Bob")
            }
            val (first, second) = store.eventsByRank(bobsChat).map { ReadMark(bobsChat, it.event.rank, it.id) }
            use(store, first, second)
        }

    @Test
    fun aChatStaysUnreadUntilADeviceReadsTheNewestMessage() =
        twoMessages { store, first, second ->
            val home = Started(store)
            home.fromPhone(SessionMessage.Read(listOf(first)))
            assertEquals(0, home.reads)
            home.fromPhone(SessionMessage.Read(listOf(second)))
            assertEquals(1, home.reads)
        }

    @Test
    fun aHomeTellsTheDevicesWhatTheUserRead() =
        twoMessages { store, _, second ->
            val home = Started(store)
            assertEquals(emptyList(), home.marks)
            home.side.reconcile(allRead)
            assertEquals(listOf(second), home.marks)
            // It remembers the mark after a restart.
            assertEquals(listOf(second), Started(store).marks)
        }
}
