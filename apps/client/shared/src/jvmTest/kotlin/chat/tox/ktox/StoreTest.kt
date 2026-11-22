package chat.tox.ktox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Content
import chat.tox.sync.Content.Tag
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.MsgPack
import chat.tox.sync.PublicKey
import chat.tox.sync.ReadMark
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class StoreTest {
    private val dir: File = createTempDirectory("ktox-store").toFile()
    private val store = Store(File(dir, "chats.db").path, StrictConnection::open)
    private val alice = FriendKey.numbered(0xa)

    @AfterTest
    fun cleanUp() {
        store.close()
        dir.deleteRecursively()
    }

    @Test
    fun messages_pageFromTheNewest() {
        val all = (1..5).map { store.addMessage(alice, outgoing = false, action = false, "m$it", it.toLong(), delivered = true) }
        assertEquals(listOf("m4", "m5"), store.messages(alice, null, 2).map { it.text })
        assertEquals(listOf("m2", "m3"), store.messages(alice, all[3].id, 2).map { it.text })
        assertEquals("m5", store.lastMessage(alice)?.text)
    }

    @Test
    fun events_skipThoseThatNoLongerDecode() {
        val me = PublicKey(Bytes.of(ByteArray(PUBLIC_KEY_SIZE) { 1 }))
        val graph = GraphId.account(me)
        val info = Content.DeviceInfo(me, "kTox", "Pixel 9", "Android 17", emptyList())
        // Test builds wrote device infos without the accounts.
        val old =
            MsgPack.array(
                MsgPack.uint(Event.VERSION),
                MsgPack.array(
                    MsgPack.bin(graph.bytes),
                    MsgPack.bin(me.bytes),
                    MsgPack.array(),
                    MsgPack.uint(0),
                    MsgPack.sint(0),
                    MsgPack.array(
                        MsgPack.uint(Tag.DEVICE_INFO),
                        MsgPack.array(MsgPack.bin(me.bytes), MsgPack.str("kTox"), MsgPack.str("Pixel 9"), MsgPack.str("Android 17")),
                    ),
                ),
            )
        val new = Event(graph, me, listOf(EventId.of(old)), 1u, 1, info).encode()
        store.addEvents(
            listOf(
                Triple(EventId.of(old), Event(graph, me, emptyList(), 0u, 0, info), old),
                Triple(EventId.of(new), Event.decode(new).getOrThrow(), new),
            ),
        )
        assertEquals(listOf(EventId.of(new)), store.eventsByRank(graph).map { it.id })
    }

    @Test
    fun version1_keepsItsChats() = version1()

    /** Test builds made version 1 stores with the call columns too. */
    @Test
    fun version1WithCallColumns_keepsItsChats() = version1(", call_video INTEGER, call_outcome INTEGER, call_seconds INTEGER")

    private fun version1(callColumns: String = "") {
        val old = File(dir, "old.db")
        BundledSQLiteDriver().open(old.path).use { db ->
            db.execSQL(
                "CREATE TABLE messages (id INTEGER PRIMARY KEY, friend TEXT NOT NULL, outgoing INTEGER NOT NULL, " +
                    "action INTEGER NOT NULL, text TEXT NOT NULL, time INTEGER NOT NULL, delivered INTEGER NOT NULL, " +
                    "file_name TEXT, file_size INTEGER, file_state INTEGER, file_done INTEGER, file_id TEXT, file_path TEXT$callColumns)",
            )
            db.execSQL(VERSION_1_FRIENDS)
            db.execSQL(VERSION_1_GROUPS)
            db.execSQL(VERSION_1_GROUP_MESSAGES)
            db.execSQL(VERSION_1_GROUP_INVITES)
            db.execSQL("INSERT INTO messages (friend, outgoing, action, text, time, delivered) VALUES ('${alice.hex}', 0, 0, 'hi', 1, 1)")
            db.execSQL("PRAGMA user_version = 1")
        }
        Store(old.path, StrictConnection::open).use { store ->
            store.addCall(alice, outgoing = true, CallNote(video = false, CallOutcome.ANSWERED, 42), 2)
            assertEquals(listOf("hi", "Call, 0:42"), store.messages(alice, null, 10).map { it.callText() })
        }
        // Verify both messages persist after reopen.
        Store(old.path, StrictConnection::open).use { store -> assertEquals(2, store.messages(alice, null, 10).size) }
    }

    /** Before mutes, groups only notified of mentions. They stay that way, muted with mentions. */
    @Test
    fun version2_groupsKeepNotifyingOfMentionsOnly() {
        val old = File(dir, "old.db")
        val group = GroupId.numbered(0xb)
        BundledSQLiteDriver().open(old.path).use { db ->
            db.execSQL(VERSION_1_FRIENDS)
            db.execSQL(
                "CREATE TABLE messages (id INTEGER PRIMARY KEY, friend TEXT NOT NULL, outgoing INTEGER NOT NULL, " +
                    "action INTEGER NOT NULL, text TEXT NOT NULL, time INTEGER NOT NULL, delivered INTEGER NOT NULL, " +
                    "file_name TEXT, file_size INTEGER, file_state INTEGER, file_done INTEGER, file_id TEXT, file_path TEXT, " +
                    "call_video INTEGER, call_outcome INTEGER, call_seconds INTEGER)",
            )
            db.execSQL(VERSION_1_GROUPS)
            db.execSQL(VERSION_1_GROUP_MESSAGES)
            db.execSQL(VERSION_1_GROUP_INVITES)
            db.execSQL("INSERT INTO friends (key, name, unread) VALUES ('${alice.hex}', 'Alice', 1)")
            db.execSQL("INSERT INTO groups (chat_id, unread) VALUES ('${group.hex}', 2)")
            db.execSQL("PRAGMA user_version = 2")
        }
        Store(old.path, StrictConnection::open).use { store ->
            assertEquals(StoredFriend("Alice", "", 1), store.friends()[alice])
            assertEquals(StoredGroup(2, Mute(null, mentions = true)), store.groups()[group])
        }
    }

    @Test
    fun version3_keepsMutesWithNoDrafts() {
        val old = File(dir, "old.db")
        val group = GroupId.numbered(0xb)
        BundledSQLiteDriver().open(old.path).use { db ->
            db.execSQL(VERSION_2_MESSAGES)
            db.execSQL(VERSION_1_FRIENDS)
            db.execSQL(VERSION_1_GROUPS)
            db.execSQL(VERSION_1_GROUP_MESSAGES)
            db.execSQL(VERSION_1_GROUP_INVITES)
            for (column in listOf("muted INTEGER NOT NULL DEFAULT 0", "muted_until INTEGER")) {
                db.execSQL("ALTER TABLE friends ADD COLUMN $column")
                db.execSQL("ALTER TABLE groups ADD COLUMN $column")
            }
            db.execSQL("ALTER TABLE groups ADD COLUMN mute_mentions INTEGER NOT NULL DEFAULT 0")
            db.execSQL("INSERT INTO friends (key, name, muted, muted_until) VALUES ('${alice.hex}', 'Alice', 1, 1234)")
            db.execSQL("INSERT INTO groups (chat_id, muted, mute_mentions) VALUES ('${group.hex}', 1, 1)")
            db.execSQL("PRAGMA user_version = 3")
        }
        Store(old.path, StrictConnection::open).use { store ->
            assertEquals(StoredFriend("Alice", "", 0, mute = Mute(1234, mentions = false)), store.friends()[alice])
            assertEquals(StoredGroup(0, Mute(null, mentions = true)), store.groups()[group])
        }
    }

    @Test
    fun version4_keepsItsChatsAsGroups() {
        val old = File(dir, "old.db")
        val group = GroupId.numbered(0xb)
        val draftColumns = listOf("draft TEXT NOT NULL DEFAULT ''", "draft_reply_name TEXT", "draft_reply TEXT")
        BundledSQLiteDriver().open(old.path).use { db ->
            db.execSQL(VERSION_2_MESSAGES)
            db.execSQL(VERSION_1_FRIENDS)
            db.execSQL(VERSION_1_GROUPS)
            db.execSQL(VERSION_1_GROUP_MESSAGES)
            db.execSQL(VERSION_1_GROUP_INVITES)
            for (table in listOf("friends", "groups")) {
                db.execSQL("ALTER TABLE $table ADD COLUMN muted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $table ADD COLUMN muted_until INTEGER")
                for (column in draftColumns) db.execSQL("ALTER TABLE $table ADD COLUMN $column")
            }
            db.execSQL("ALTER TABLE groups ADD COLUMN mute_mentions INTEGER NOT NULL DEFAULT 0")
            db.execSQL("INSERT INTO friends (key, name, draft) VALUES ('${alice.hex}', 'Alice', 'so')")
            db.execSQL("INSERT INTO groups (chat_id) VALUES ('${group.hex}')")
            db.execSQL(
                "INSERT INTO group_messages (chat_id, peer_key, peer_name, outgoing, action, private, text, time, sent) " +
                    "VALUES ('${group.hex}', '${PeerKey.numbered(0xc).hex}', 'Carol', 0, 0, 1, 'psst', 1, 1)",
            )
            db.execSQL("INSERT INTO group_invites (friend, name, data, time) VALUES ('${alice.hex}', 'Team', '00', 1)")
            db.execSQL("PRAGMA user_version = 4")
        }
        Store(old.path, StrictConnection::open).use { store ->
            assertEquals(StoredFriend("Alice", "", 0, draft = Draft("so")), store.friends()[alice])
            assertEquals(StoredGroup(0, null), store.groups()[group])
            assertEquals(listOf("psst"), store.groupMessages(group, null, 10).map { it.text })
            assertEquals(listOf(GroupKind.GROUP), store.invites().map { it.kind })
        }
    }

    @Test
    fun groupsAndConferences_roundTrip() {
        val group = GroupId.numbered(0xb)
        val conference = GroupId.numbered(0xc)
        val carol = Recipient(PeerKey.numbered(0xd), "Carol")
        store.addFriend(alice)
        store.setNickname(alice, "Al")
        store.addGroup(group, GroupKind.GROUP)
        store.addGroup(conference, GroupKind.CONFERENCE)
        store.setRelayBot(conference, PeerKey.numbered(0xe))
        store.setIgnored(group, carol.key, ignored = true)
        store.setGroupDraft(group, Draft("between us", to = carol))
        store.addGroupMessage(
            GroupMessage(GroupMessageId(0), group, PeerKey.numbered(0xf), "Me", true, false, true, "psst", 1, true, carol),
        )
        store.addInvite(GroupInvite(alice, "", "00", 1, GroupKind.AUDIO_CONFERENCE))
        assertEquals("Al", store.friends()[alice]?.nickname)
        assertEquals(StoredGroup(0, null, Draft("between us", to = carol), ignored = setOf(carol.key)), store.groups()[group])
        assertEquals(StoredGroup(0, null, kind = GroupKind.CONFERENCE, relayBot = PeerKey.numbered(0xe)), store.groups()[conference])
        assertEquals(carol, store.lastGroupMessage(group)?.to)
        assertEquals(listOf(GroupKind.AUDIO_CONFERENCE), store.invites().map { it.kind })
        store.setIgnored(group, carol.key, ignored = false)
        store.deleteGroup(conference)
        assertEquals(setOf(group), store.groups().keys)
        assertEquals(emptySet(), store.groups()[group]?.ignored)
    }

    @Test
    fun version5_friendsStartWithTheirSwitchesOff() {
        val old = File(dir, "old.db")
        BundledSQLiteDriver().open(old.path).use { db ->
            db.execSQL(VERSION_2_MESSAGES)
            db.execSQL(VERSION_1_GROUP_MESSAGES)
            db.execSQL(VERSION_1_FRIENDS)
            for (column in listOf(
                "muted INTEGER NOT NULL DEFAULT 0",
                "muted_until INTEGER",
                "draft TEXT NOT NULL DEFAULT ''",
                "draft_reply_name TEXT",
                "draft_reply TEXT",
                "nickname TEXT NOT NULL DEFAULT ''",
            )) {
                db.execSQL("ALTER TABLE friends ADD COLUMN $column")
            }
            db.execSQL("INSERT INTO friends (key, name, nickname) VALUES ('${alice.hex}', 'Alice', 'Al')")
            db.execSQL("PRAGMA user_version = 5")
        }
        Store(old.path, StrictConnection::open).use { store ->
            assertEquals(StoredFriend("Alice", "", 0, nickname = "Al"), store.friends()[alice])
        }
    }

    @Test
    fun readMarks_onlyMoveForward() {
        fun mark(
            rank: ULong,
            event: Int,
        ) = ReadMark(GraphId.account(alice.pk), rank, EventId(FriendKey.numbered(event).bytes))
        for (mark in listOf(mark(2u, 1), mark(1u, 3), mark(2u, 2), mark(2u, 1))) store.addReadMarks(listOf(mark))
        assertEquals(listOf(mark(2u, 2)), store.readMarks())
    }

    @Test
    fun friendSwitchesAndAutoAccept_roundTrip() {
        store.addFriend(alice)
        store.setHideAfterZero(alice, true)
        store.setPicturesAsQoi(alice, true)
        assertEquals(StoredFriend("", "", 0, hideAfterZero = true, picturesAsQoi = true), store.friends()[alice])
        assertEquals(DEFAULT_AUTO_ACCEPT, store.autoAccept())
        store.setAutoAccept(0)
        assertEquals(0, store.autoAccept())
    }

    @Test
    fun drafts_roundTrip() {
        val group = GroupId.numbered(0xb)
        store.addFriend(alice)
        store.addGroup(group, GroupKind.GROUP)
        val draft = Draft("I'd say", Reply("Alice", "What do you think?\nOf this"))
        store.setFriendDraft(alice, draft)
        store.setGroupDraft(group, Draft("half a thought"))
        assertEquals(draft, store.friends()[alice]?.draft)
        assertEquals(Draft("half a thought"), store.groups()[group]?.draft)
        store.setFriendDraft(alice, Draft())
        assertEquals(Draft(), store.friends()[alice]?.draft)
    }

    @Test
    fun mutes_roundTrip() {
        val group = GroupId.numbered(0xb)
        store.addFriend(alice)
        store.addGroup(group, GroupKind.GROUP)
        assertEquals(StoredGroup(0, null), store.groups()[group])
        store.setFriendMute(alice, Mute(1234, mentions = false))
        store.setGroupMute(group, Mute(null, mentions = true))
        assertEquals(Mute(1234, mentions = false), store.friends()[alice]?.mute)
        assertEquals(Mute(null, mentions = true), store.groups()[group]?.mute)
        store.setFriendMute(alice, null)
        assertEquals(null, store.friends()[alice]?.mute)
    }

    @Test
    fun calls_latestFirstWithoutOtherMessages() {
        val bob = FriendKey.numbered(0xc)
        store.addCall(alice, outgoing = true, CallNote(video = false, CallOutcome.ANSWERED, 42), 1)
        store.addMessage(alice, outgoing = false, action = false, "hi", 2, delivered = true)
        store.addCall(bob, outgoing = false, CallNote(video = true, CallOutcome.MISSED, 0), 3)
        assertEquals(listOf(bob, alice), store.calls(10).map { it.friend })
        assertEquals(listOf(bob), store.calls(1).map { it.friend })
    }

    /**
     * Preserve text after zero bytes. UI may hide trailing bytes, but we store full
     * messages.
     */
    @Test
    fun messages_keepZeroBytes() {
        store.addMessage(alice, outgoing = false, action = false, "hi\u0000secret", 1, delivered = true)
        assertEquals("hi\u0000secret", store.lastMessage(alice)?.text)
    }

    @Test
    fun undelivered_untilMarked() {
        val sent = store.addMessage(alice, outgoing = true, action = false, "hi", 1, delivered = false)
        assertEquals(listOf(sent), store.undelivered(alice))
        store.markDelivered(sent.id)
        assertEquals(emptyList(), store.undelivered(alice))
    }

    @Test
    fun friend_keepsNameAndUnread_andDeleteTakesTheChat() {
        store.addFriend(alice)
        store.setFriendName(alice, "Alice")
        store.setUnread(alice, 3)
        store.addMessage(alice, outgoing = false, action = false, "hi", 1, delivered = true)
        assertEquals(StoredFriend("Alice", "", 3), store.friends()[alice])
        store.deleteFriend(alice)
        assertEquals(emptyMap(), store.friends())
        assertEquals(null, store.lastMessage(alice))
    }

    /** Get all rows of all tables in [database]. */
    private fun rows(database: File): Map<String, List<List<String>>> =
        BundledSQLiteDriver().open(database.path).use { db ->
            fun read(sql: String) =
                db.prepare(sql).use { row ->
                    buildList {
                        while (row.step()) {
                            add(
                                List(row.getColumnCount()) { if (row.isNull(it)) "null" else row.getBlob(it).hex() },
                            )
                        }
                    }
                }
            val tables = read("SELECT name FROM sqlite_master WHERE type = 'table'").map { (name) -> name.unhex().decodeToString() }
            tables.associateWith { read("SELECT * FROM $it") } +
                ("indexes" to read("SELECT sql FROM sqlite_master WHERE type = 'index' ORDER BY name"))
        }

    private fun file(
        state: FileState,
        path: String,
    ) = FileTransfer("cat.png", 10, state, 10, File(path))

    @Test
    fun copy_hasEveryTable() {
        val group = GroupId.numbered(0xb)
        store.addFriend(alice)
        store.addMessage(alice, outgoing = false, action = false, "hi\u0000secret", 1, delivered = true)
        store.addRequest(FriendRequest(FriendKey.numbered(0xc), "Hello", 2))
        store.addGroup(group, GroupKind.GROUP)
        store.setIgnored(group, PeerKey.numbered(0xd), true)
        store.addInvite(GroupInvite(alice, "Club", "ab", 3))
        store.addGroupMessage(
            GroupMessage(GroupMessageId(0), group, null, "", outgoing = true, action = false, private = false, "hi all", 4, sent = true),
        )
        store.saveSettings(Settings(udp = false))
        store.addBlob(BlobId(alice.bytes), File("cat.png"))
        val graph = GraphId.account(alice.pk)
        val event = Event(graph, alice.pk, emptyList(), 0u, 5, Content.WantFriend(alice.pk, null, null))
        store.addEvents(listOf(Triple(EventId.of(event.encode()), event, event.encode())))
        store.addReadMarks(listOf(ReadMark(graph, 0u, EventId.of(event.encode()))))

        store.copy { copy ->
            assertEquals(rows(File(dir, "chats.db")), rows(copy))
            assertEquals(emptyList(), rows(copy).filterValues { it.isEmpty() }.keys.toList())
            Store(copy.path, StrictConnection::open).use { assertEquals("hi\u0000secret", it.lastMessage(alice)?.text) }
        }
        assertEquals(emptyList(), dir.list().orEmpty().filter { "copy" in it })
    }

    /** kTox may have crashed during a backup. */
    @Test
    fun copy_isDeletedAtTheNextStart() {
        val left = File(dir, "chats.db.copy").apply { writeText("chats") }
        Store(File(dir, "chats.db").path, StrictConnection::open).close()
        assertEquals(false, left.exists())
    }

    @Test
    fun withoutFiles_onlyUnfinishedFilesFromOthersGoOn() {
        val group = GroupId.numbered(0xb)
        val files = File(dir, "profiles/3/files")
        for (outgoing in listOf(true, false)) {
            for (state in listOf(FileState.DONE, FileState.ACTIVE, FileState.PAUSED)) {
                val old = "/data/files/profiles/1/files/${state.value}/cat.png"
                val message = store.addFile(alice, outgoing, "cat.png", 10, "id", File(old), 1)
                store.setFileState(message.id, state, 5)
                val shared = GroupMessage(GroupMessageId(0), group, null, "", outgoing, action = false, private = false, "", 1, sent = true)
                store.addGroupMessage(shared.copy(file = file(state, old)))
            }
        }
        store.addMessage(alice, outgoing = true, action = false, "hi", 2, delivered = true)

        store.withoutFiles(files)
        val expected =
            List(4) { FileState.CANCELLED } + listOf(FileState.ACTIVE, FileState.PAUSED)
        val messages = store.messages(alice, null, 10)
        assertEquals(expected, messages.mapNotNull { it.file?.state })
        assertEquals(expected, store.groupMessages(group, null, 10).map { it.file?.state })
        assertEquals("hi", messages.last().text)
        val moved = messages.mapNotNull { it.file } + store.groupMessages(group, null, 10).mapNotNull { it.file }
        assertEquals(setOf(0L), moved.map { it.done }.toSet())
        assertEquals(setOf("1", "2", "4").map { File(files, "$it/cat.png") }.toSet(), moved.map { it.file }.toSet())
    }

    @Test
    fun settings_roundTrip() {
        assertEquals(Settings(), store.settings())
        val changed = Settings(udp = false, ipv6 = false, localDiscovery = true)
        store.saveSettings(changed)
        assertEquals(changed, store.settings())
    }

    private companion object {
        // The friends and groups tables of versions 1 and 2.
        const val VERSION_1_FRIENDS =
            "CREATE TABLE friends (key TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT '', status_message TEXT NOT NULL DEFAULT '', " +
                "unread INTEGER NOT NULL DEFAULT 0, avatar_hash TEXT NOT NULL DEFAULT '')"

        /** The messages table from version 2 on, with the call columns. */
        const val VERSION_2_MESSAGES =
            "CREATE TABLE messages (id INTEGER PRIMARY KEY, friend TEXT NOT NULL, outgoing INTEGER NOT NULL, " +
                "action INTEGER NOT NULL, text TEXT NOT NULL, time INTEGER NOT NULL, delivered INTEGER NOT NULL, " +
                "file_name TEXT, file_size INTEGER, file_state INTEGER, file_done INTEGER, file_id TEXT, file_path TEXT, " +
                "call_video INTEGER, call_outcome INTEGER, call_seconds INTEGER)"

        const val VERSION_1_GROUPS = "CREATE TABLE groups (chat_id TEXT PRIMARY KEY, unread INTEGER NOT NULL DEFAULT 0)"

        // The group messages and invites of versions 1 to 4.
        const val VERSION_1_GROUP_MESSAGES =
            "CREATE TABLE group_messages (id INTEGER PRIMARY KEY, chat_id TEXT NOT NULL, peer_key TEXT NOT NULL, " +
                "peer_name TEXT NOT NULL, outgoing INTEGER NOT NULL, action INTEGER NOT NULL, private INTEGER NOT NULL, " +
                "text TEXT NOT NULL, time INTEGER NOT NULL, sent INTEGER NOT NULL)"
        const val VERSION_1_GROUP_INVITES =
            "CREATE TABLE group_invites (friend TEXT NOT NULL, name TEXT NOT NULL, data TEXT NOT NULL, time INTEGER NOT NULL, " +
                "PRIMARY KEY (friend, data))"
    }
}
