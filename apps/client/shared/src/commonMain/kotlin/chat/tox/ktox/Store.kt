package chat.tox.ktox

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Content
import chat.tox.sync.Content.Tag
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.Index
import chat.tox.sync.ReadMark
import java.io.File
import java.io.IOException

/** An exception thrown when a newer kTox made the store. */
internal class NewerStore(
    message: String,
) : IOException(message)

internal data class StoredFriend(
    val name: String,
    val statusMessage: String,
    val unread: Int,
    /** The hash of the friend's avatar that we have. Empty if we have no avatar for them. */
    val avatarHash: String = "",
    val mute: Mute? = null,
    val draft: Draft = Draft(),
    val nickname: String = "",
    val hideAfterZero: Boolean = false,
    val picturesAsQoi: Boolean = false,
)

internal data class StoredGroup(
    val unread: Int,
    val mute: Mute?,
    val draft: Draft = Draft(),
    val kind: GroupKind = GroupKind.GROUP,
    val relayBot: PeerKey? = null,
    val ignored: Set<PeerKey> = emptySet(),
)

/** A stored event of a linked account. [row] is the [MessageId] of the message it shows. */
internal class StoredEvent(
    val row: Long,
    val id: EventId,
    val event: Event,
    /** The display time of the event. It's never before the display time of its parents. */
    val effective: Long,
)

/** Save chats, friends and settings in SQLite. Limit access to the Tox thread. */
internal class Store(
    path: String,
    open: (String) -> SQLiteConnection = { BundledSQLiteDriver().open(it) },
) : AutoCloseable {
    private val db: SQLiteConnection = open(path)

    /** Unencrypted copy for a backup. It only exists while we make the backup. */
    private val copy = File("$path.copy")

    init {
        copy.delete()
        db.execSQL("PRAGMA journal_mode = WAL")
        val version = query("PRAGMA user_version") { it.getLong(0).toInt() }.single()
        if (version == 0) {
            db.write {
                SCHEMA.forEach(db::execSQL)
                db.execSQL("PRAGMA user_version = $SCHEMA_VERSION")
            }
        } else if (version < SCHEMA_VERSION) {
            db.write {
                MIGRATIONS.drop(version - 1).forEach { it(this) }
                db.execSQL("PRAGMA user_version = $SCHEMA_VERSION")
            }
        } else if (version > SCHEMA_VERSION) {
            db.close()
            throw NewerStore("Unsupported chats.db schema $version (max supported: $SCHEMA_VERSION)")
        }
    }

    override fun close() = db.close()

    /** Copy everything to an unencrypted database for a backup. We pass the file to [use] and then delete it. */
    fun copy(use: (File) -> Unit) {
        try {
            BundledSQLiteDriver().open(copy.path).use { to ->
                // Don't write any other unencrypted files.
                to.execSQL("PRAGMA journal_mode = OFF")
                to.write {
                    for ((table, sql) in schema("table")) {
                        to.execSQL(sql)
                        copyRows(table, to)
                    }
                    schema("index").forEach { (_, sql) -> to.execSQL(sql) }
                    to.execSQL("PRAGMA user_version = $SCHEMA_VERSION")
                }
            }
            use(copy)
        } finally {
            copy.delete()
        }
    }

    /** Get the names and SQL of our tables or indexes. We skip the internal ones of SQLite and Android. */
    private fun schema(type: String): List<Pair<String, String>> =
        query("SELECT name, sql FROM sqlite_master WHERE type = ? AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata'", type) {
            it.getText(0) to it.getText(1)
        }

    private fun copyRows(
        table: String,
        to: SQLiteConnection,
    ) = db.prepare("SELECT * FROM $table").use { from ->
        to.prepare("INSERT INTO $table VALUES (${marks(from.getColumnCount())})").use { insert ->
            while (from.step()) {
                for (i in 0 until from.getColumnCount()) {
                    when (val type = from.getColumnType(i)) {
                        SQLITE_DATA_NULL -> insert.bindNull(i + 1)
                        SQLITE_DATA_INTEGER -> insert.bindLong(i + 1, from.getLong(i))
                        SQLITE_DATA_TEXT -> insert.bindText(i + 1, from.getText(i))
                        SQLITE_DATA_BLOB -> insert.bindBlob(i + 1, from.getBlob(i))
                        else -> error("can't copy a value of type $type")
                    }
                }
                insert.step()
                insert.reset()
            }
        }
    }

    /**
     * Cancel the files in the chats of a restored profile, because a backup has no files. Unfinished files from others
     * can start again, and we will write them to [files].
     */
    fun withoutFiles(files: File) {
        db.write {
            for (table in listOf("messages", "group_messages")) {
                update(
                    "UPDATE $table SET file_state = ? WHERE file_state = ? OR (outgoing = 1 AND file_state IS NOT NULL)",
                    FileState.CANCELLED.value,
                    FileState.DONE.value,
                )
                update("UPDATE $table SET file_done = 0 WHERE file_state IS NOT NULL")
                val paths = query("SELECT id, file_path FROM $table WHERE file_path IS NOT NULL") { it.getLong(0) to File(it.getText(1)) }
                for ((id, old) in paths) {
                    val path = File(files, old.invariantSeparatorsPath.substringAfterLast("/${files.name}/")).path
                    update("UPDATE $table SET file_path = ? WHERE id = ?", path, id)
                }
            }
            update("DELETE FROM blobs")
        }
    }

    /** Get the placeholders for [n] arguments, e.g. `?, ?, ?`. */
    private fun marks(n: Int) = List(n) { "?" }.joinToString()

    /** Add a column (`name TYPE`) to [table] if it's not there yet. */
    private fun addColumn(
        table: String,
        column: String,
    ) {
        val name = column.substringBefore(' ')
        if (name !in query("SELECT name FROM pragma_table_info('$table')") { it.getText(0) }) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column")
        }
    }

    fun friends(): Map<FriendKey, StoredFriend> =
        query(
            "SELECT key, name, status_message, unread, avatar_hash, muted, muted_until, $DRAFT, nickname, hide_after_zero, " +
                "pictures_as_qoi FROM friends",
        ) {
            it.key(0, FriendKey) to
                StoredFriend(
                    it.getText(1),
                    it.getText(2),
                    it.getLong(3).toInt(),
                    it.getText(4),
                    mute(it, 5),
                    draft(it, 7),
                    it.getText(10),
                    it.getBoolean(11),
                    it.getBoolean(12),
                )
        }.toMap()

    fun setHideAfterZero(
        key: FriendKey,
        hide: Boolean,
    ) = update("UPDATE friends SET hide_after_zero = ? WHERE key = ?", hide, key)

    fun setPicturesAsQoi(
        key: FriendKey,
        qoi: Boolean,
    ) = update("UPDATE friends SET pictures_as_qoi = ? WHERE key = ?", qoi, key)

    fun setNickname(
        key: FriendKey,
        nickname: String,
    ) = update("UPDATE friends SET nickname = ? WHERE key = ?", nickname, key)

    fun setFriendDraft(
        key: FriendKey,
        draft: Draft,
    ) = update("UPDATE friends SET $SET_DRAFT WHERE key = ?", draft.text, draft.reply?.name, draft.reply?.text, key)

    /**
     * Read a draft from the columns `draft`, `draft_reply_name` and `draft_reply`, starting at [column]. For a [group],
     * `draft_to_key` and `draft_to_name` come next.
     */
    private fun draft(
        row: SQLiteStatement,
        column: Int,
        group: Boolean = false,
    ) = Draft(
        row.getText(column),
        if (row.isNull(column + 2)) null else Reply(row.getText(column + 1), row.getText(column + 2)),
        if (!group || row.isNull(column + 3)) null else Recipient(row.key(column + 3, PeerKey), row.getText(column + 4)),
    )

    fun setFriendMute(
        key: FriendKey,
        mute: Mute?,
    ) = update("UPDATE friends SET muted = ?, muted_until = ? WHERE key = ?", mute != null, mute?.until, key)

    /** Read a mute from the columns `muted` and `muted_until`, starting at [column]. */
    private fun mute(
        row: SQLiteStatement,
        column: Int,
        mentions: Boolean = false,
    ): Mute? =
        if (!row.getBoolean(column)) {
            null
        } else {
            Mute(if (row.isNull(column + 1)) null else row.getLong(column + 1), mentions)
        }

    fun addFriend(key: FriendKey) = update("INSERT OR IGNORE INTO friends (key) VALUES (?)", key)

    fun setFriendName(
        key: FriendKey,
        name: String,
    ) = update("UPDATE friends SET name = ? WHERE key = ?", name, key)

    fun setFriendStatusMessage(
        key: FriendKey,
        statusMessage: String,
    ) = update("UPDATE friends SET status_message = ? WHERE key = ?", statusMessage, key)

    fun setUnread(
        key: FriendKey,
        unread: Int,
    ) = update("UPDATE friends SET unread = ? WHERE key = ?", unread.toLong(), key)

    fun setAvatarHash(
        key: FriendKey,
        hash: String,
    ) = update("UPDATE friends SET avatar_hash = ? WHERE key = ?", hash, key)

    fun files(friend: FriendKey): List<File> =
        query("SELECT file_path FROM messages WHERE friend = ? AND file_path IS NOT NULL", friend) { File(it.getText(0)) }

    fun deleteFriend(key: FriendKey) {
        update("DELETE FROM friends WHERE key = ?", key)
        update("DELETE FROM messages WHERE friend = ?", key)
    }

    fun addMessage(
        friend: FriendKey,
        outgoing: Boolean,
        action: Boolean,
        text: String,
        time: Long,
        delivered: Boolean,
    ): Message {
        val id =
            insert(
                "INSERT INTO messages (friend, outgoing, action, text, time, delivered) VALUES (?, ?, ?, ?, ?, ?)",
                friend,
                outgoing,
                action,
                text,
                time,
                delivered,
            )
        return Message(MessageId(id), friend, outgoing, action, text, time, delivered)
    }

    /** Add a call that ended to the chat. [outgoing] is true if we called. */
    fun addCall(
        friend: FriendKey,
        outgoing: Boolean,
        note: CallNote,
        time: Long,
    ): Message {
        val id =
            insert(
                """
                INSERT INTO messages (friend, outgoing, action, text, time, delivered, call_video, call_outcome, call_seconds)
                VALUES (?, ?, 0, '', ?, 1, ?, ?, ?)
                """,
                friend,
                outgoing,
                time,
                note.video,
                note.outcome.value.toLong(),
                note.seconds,
            )
        return messageById(MessageId(id))
    }

    fun addFile(
        friend: FriendKey,
        outgoing: Boolean,
        name: String,
        size: Long,
        fileId: String,
        file: File,
        time: Long,
    ): Message {
        val id =
            insert(
                """
                INSERT INTO messages (friend, outgoing, action, text, time, delivered, file_name, file_size, file_state, file_done,
                    file_id, file_path)
                VALUES (?, ?, 0, '', ?, ?, ?, ?, ?, 0, ?, ?)
                """,
                friend,
                outgoing,
                time,
                !outgoing,
                name,
                size,
                FileState.OFFERED.value.toLong(),
                fileId,
                file.path,
            )
        return messageById(MessageId(id))
    }

    fun messageById(id: MessageId): Message = query("$SELECT_MESSAGE WHERE id = ?", id.value, row = ::message).single()

    fun setFileState(
        id: MessageId,
        state: FileState,
        done: Long,
    ) = update("UPDATE messages SET file_state = ?, file_done = ? WHERE id = ?", state.value.toLong(), done, id.value)

    /** Get the file ID of a file message. A transfer keeps this ID across reconnections. */
    fun fileId(id: MessageId): String = query("SELECT file_id FROM messages WHERE id = ?", id.value) { it.getText(0) }.single()

    /** Get the files that are offered, active or paused. [outgoing] picks sent or received files. */
    fun unfinishedFiles(
        friend: FriendKey,
        outgoing: Boolean,
    ): List<Message> =
        query(
            "$SELECT_MESSAGE WHERE friend = ? AND outgoing = ? AND file_state IN (?, ?, ?) ORDER BY id",
            friend,
            outgoing,
            FileState.OFFERED.value.toLong(),
            FileState.ACTIVE.value.toLong(),
            FileState.PAUSED.value.toLong(),
            row = ::message,
        )

    /** Get the unfinished file from [friend] with [fileId], if we have one. */
    fun incomingFile(
        friend: FriendKey,
        fileId: String,
    ): Message? = unfinishedFiles(friend, outgoing = false).firstOrNull { fileId(it.id) == fileId }

    fun markDelivered(id: MessageId) = update("UPDATE messages SET delivered = 1 WHERE id = ?", id.value)

    /** Return undelivered outgoing messages oldest first. */
    fun undelivered(friend: FriendKey): List<Message> =
        query("$SELECT_MESSAGE WHERE friend = ? AND outgoing = 1 AND delivered = 0 ORDER BY id", friend, row = ::message)

    /** Get up to [limit] messages before [before] (or the newest), oldest first. */
    fun messages(
        friend: FriendKey,
        before: MessageId?,
        limit: Int,
    ): List<Message> =
        query(
            "$SELECT_MESSAGE WHERE friend = ? AND id < ? ORDER BY id DESC LIMIT ?",
            friend,
            before?.value ?: Long.MAX_VALUE,
            limit.toLong(),
            row = ::message,
        ).asReversed()

    fun lastMessage(friend: FriendKey): Message? = messages(friend, null, 1).firstOrNull()

    /** Return up to [limit] friend calls newest first. */
    fun calls(limit: Int): List<Message> =
        query("$SELECT_MESSAGE WHERE call_outcome IS NOT NULL ORDER BY id DESC LIMIT ?", limit.toLong(), row = ::message)

    /** Get the groups we're in. */
    fun groups(): Map<GroupId, StoredGroup> {
        val ignored =
            query("SELECT chat_id, peer_key FROM ignored_peers") { it.key(0, GroupId) to it.key(1, PeerKey) }
                .groupBy({ it.first }, { it.second })
        return query(
            "SELECT chat_id, unread, muted, muted_until, mute_mentions, $DRAFT, draft_to_key, draft_to_name, kind, relay_bot FROM groups",
        ) {
            val id = it.key(0, GroupId)
            id to
                StoredGroup(
                    it.getLong(1).toInt(),
                    mute(it, 2, it.getBoolean(4)),
                    draft(it, 5, group = true),
                    GroupKind.of(it.getLong(10).toInt()),
                    if (it.isNull(11)) null else it.key(11, PeerKey),
                    ignored[id].orEmpty().toSet(),
                )
        }.toMap()
    }

    fun setGroupDraft(
        id: GroupId,
        draft: Draft,
    ) = update(
        "UPDATE groups SET $SET_DRAFT, draft_to_key = ?, draft_to_name = ? WHERE chat_id = ?",
        draft.text,
        draft.reply?.name,
        draft.reply?.text,
        draft.to?.key,
        draft.to?.name,
        id,
    )

    /** Set the relay bot peer of a group, or clear it with `null`. */
    fun setRelayBot(
        id: GroupId,
        bot: PeerKey?,
    ) = update("UPDATE groups SET relay_bot = ? WHERE chat_id = ?", bot, id)

    fun setIgnored(
        id: GroupId,
        peer: PeerKey,
        ignored: Boolean,
    ) = if (ignored) {
        update("INSERT OR IGNORE INTO ignored_peers (chat_id, peer_key) VALUES (?, ?)", id, peer)
    } else {
        update("DELETE FROM ignored_peers WHERE chat_id = ? AND peer_key = ?", id, peer)
    }

    fun setGroupMute(
        id: GroupId,
        mute: Mute?,
    ) = update(
        "UPDATE groups SET muted = ?, muted_until = ?, mute_mentions = ? WHERE chat_id = ?",
        mute != null,
        mute?.until,
        mute?.mentions == true,
        id,
    )

    fun addGroup(
        id: GroupId,
        kind: GroupKind,
    ) = update("INSERT OR IGNORE INTO groups (chat_id, kind) VALUES (?, ?)", id, kind.value.toLong())

    fun setGroupUnread(
        id: GroupId,
        unread: Int,
    ) = update("UPDATE groups SET unread = ? WHERE chat_id = ?", unread.toLong(), id)

    fun deleteGroup(id: GroupId) {
        update("DELETE FROM groups WHERE chat_id = ?", id)
        update("DELETE FROM group_messages WHERE chat_id = ?", id)
        update("DELETE FROM ignored_peers WHERE chat_id = ?", id)
    }

    fun addGroupMessage(message: GroupMessage): GroupMessage {
        val id =
            insert(
                """
                INSERT INTO group_messages (chat_id, peer_key, peer_name, outgoing, action, private, text, time, sent, to_key, to_name,
                    file_name, file_size, file_state, file_done, file_path)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                message.group,
                message.peerKey ?: "",
                message.peerName,
                message.outgoing,
                message.action,
                message.private,
                message.text,
                message.time,
                message.sent,
                message.to?.key,
                message.to?.name,
                message.file?.name,
                message.file?.size,
                message.file?.state?.value,
                message.file?.done,
                message.file?.file?.path,
            )
        return message.copy(id = GroupMessageId(id))
    }

    /** Get up to [limit] of a group's messages before [before] (or the newest), oldest first. */
    fun groupMessages(
        group: GroupId,
        before: GroupMessageId?,
        limit: Int,
    ): List<GroupMessage> =
        query(
            "$SELECT_GROUP_MESSAGE WHERE chat_id = ? AND id < ? ORDER BY id DESC LIMIT ?",
            group,
            before?.value ?: Long.MAX_VALUE,
            limit.toLong(),
            row = ::groupMessage,
        ).asReversed()

    /** Get the group messages with no event yet, oldest first. */
    fun groupMessagesWithoutEvent(): List<GroupMessage> =
        query("$SELECT_GROUP_MESSAGE WHERE event IS NULL ORDER BY id", row = ::groupMessage)

    private fun groupMessage(row: SQLiteStatement) =
        GroupMessage(
            id = GroupMessageId(row.getLong(0)),
            group = row.key(1, GroupId),
            peerKey = if (row.getText(2).isEmpty()) null else row.key(2, PeerKey),
            peerName = row.getText(3),
            outgoing = row.getBoolean(4),
            action = row.getBoolean(5),
            private = row.getBoolean(6),
            text = row.getText(7),
            time = row.getLong(8),
            sent = row.getBoolean(9),
            to = if (row.isNull(10)) null else Recipient(row.key(10, PeerKey), row.getText(11)),
            file =
                if (row.isNull(12)) {
                    null
                } else {
                    FileTransfer(
                        row.getText(12),
                        row.getLong(13),
                        FileState.of(row.getLong(14).toInt()),
                        row.getLong(15),
                        File(row.getText(16)),
                    )
                },
        )

    /** Update a group file: name and size once known, progress, and the info with the chunk hashes. */
    fun setGroupFile(
        id: GroupMessageId,
        file: FileTransfer,
        info: Bytes?,
    ) = update(
        "UPDATE group_messages SET file_name = ?, file_size = ?, file_state = ?, file_done = ?, file_path = ?, file_info = ? WHERE id = ?",
        file.name,
        file.size,
        file.state.value,
        file.done,
        file.file.path,
        info,
        id.value,
    )

    /** Get the group file shared as [hash], with its info if we have it. */
    fun groupFile(
        group: GroupId,
        hash: Bytes,
    ): Pair<GroupMessage, Bytes?>? =
        query(
            "$SELECT_GROUP_FILE WHERE chat_id = ? AND file_hash = ? ORDER BY id DESC LIMIT 1",
            group,
            hash,
        ) { groupMessage(it) to (if (it.isNull(17)) null else Bytes.of(it.getBlob(17))) }.singleOrNull()

    fun groupFileHash(id: GroupMessageId): Bytes? =
        query(
            "SELECT file_hash FROM group_messages WHERE id = ?",
            id.value,
        ) { if (it.isNull(0)) null else Bytes.of(it.getBlob(0)) }.singleOrNull()

    fun setGroupFileHash(
        id: GroupMessageId,
        hash: Bytes,
    ) = update("UPDATE group_messages SET file_hash = ? WHERE id = ?", hash, id.value)

    /** Get the group files that we have the info for. We seed the complete ones and continue the rest. */
    fun groupFiles(group: GroupId): List<Pair<GroupMessage, Bytes>> =
        query("$SELECT_GROUP_FILE WHERE chat_id = ? AND file_info IS NOT NULL", group) {
            groupMessage(it) to Bytes.of(it.getBlob(17))
        }

    fun lastGroupMessage(group: GroupId): GroupMessage? = groupMessages(group, null, 1).firstOrNull()

    fun invites(): List<GroupInvite> =
        query("SELECT friend, name, data, time, kind FROM group_invites ORDER BY time") {
            GroupInvite(it.key(0, FriendKey), it.getText(1), it.getText(2), it.getLong(3), GroupKind.of(it.getLong(4).toInt()))
        }

    fun addInvite(invite: GroupInvite) =
        update(
            "INSERT OR REPLACE INTO group_invites (friend, name, data, time, kind) VALUES (?, ?, ?, ?, ?)",
            invite.friend,
            invite.name,
            invite.data,
            invite.time,
            invite.kind.value.toLong(),
        )

    fun deleteInvite(invite: GroupInvite) = update("DELETE FROM group_invites WHERE friend = ? AND data = ?", invite.friend, invite.data)

    fun requests(): List<FriendRequest> =
        query("SELECT key, message, time FROM requests ORDER BY time") {
            FriendRequest(it.key(0, FriendKey), it.getText(1), it.getLong(2))
        }

    fun addRequest(request: FriendRequest) =
        update(
            "INSERT OR REPLACE INTO requests (key, message, time) VALUES (?, ?, ?)",
            request.key,
            request.message,
            request.time,
        )

    fun deleteRequest(key: FriendKey) = update("DELETE FROM requests WHERE key = ?", key)

    fun settings(): Settings {
        val values = query("SELECT name, value FROM settings") { it.getText(0) to it.getText(1) }.toMap()
        val defaults = Settings()
        val proxy =
            ProxyKind.entries.firstOrNull { it.stored == values["proxy"] }?.let { kind ->
                Proxy(kind, values["proxy_host"].orEmpty(), values["proxy_port"]?.toIntOrNull() ?: 0)
            }
        return Settings(
            udp = values["udp"]?.toBooleanStrict() ?: defaults.udp,
            ipv6 = values["ipv6"]?.toBooleanStrict() ?: defaults.ipv6,
            localDiscovery = values["local_discovery"]?.toBooleanStrict() ?: defaults.localDiscovery,
            proxy = proxy,
            nodes = values["nodes"].orEmpty(),
        )
    }

    /**
     * Return the auto-accept byte limit for friend files (0 disables
     * auto-accept).
     */
    fun autoAccept(): Long =
        query("SELECT value FROM settings WHERE name = 'auto_accept'") { it.getText(0).toLongOrNull() }.singleOrNull()
            ?: DEFAULT_AUTO_ACCEPT

    fun setAutoAccept(bytes: Long) = update("INSERT OR REPLACE INTO settings (name, value) VALUES ('auto_accept', ?)", "$bytes")

    fun saveSettings(settings: Settings) {
        listOf(
            "udp" to "${settings.udp}",
            "ipv6" to "${settings.ipv6}",
            "local_discovery" to "${settings.localDiscovery}",
            "proxy" to
                settings.proxy
                    ?.kind
                    ?.stored
                    .orEmpty(),
            "proxy_host" to settings.proxy?.host.orEmpty(),
            "proxy_port" to "${settings.proxy?.port ?: 0}",
            "nodes" to settings.nodes,
        ).forEach { (name, value) -> update("INSERT OR REPLACE INTO settings (name, value) VALUES (?, ?)", name, value) }
    }

    // Blobs and message events on a home.

    fun addBlob(
        blob: BlobId,
        file: File,
    ) = update("INSERT OR REPLACE INTO blobs (blob, path) VALUES (?, ?)", blob.bytes, file.path)

    fun blobPath(blob: BlobId): File? = query("SELECT path FROM blobs WHERE blob = ?", blob.bytes) { File(it.getText(0)) }.singleOrNull()

    fun setMessageEvent(
        id: MessageId,
        event: EventId,
    ) = update("UPDATE messages SET event = ? WHERE id = ?", event.bytes, id.value)

    fun messageEvent(id: MessageId): EventId? =
        query("SELECT event FROM messages WHERE id = ?", id.value) { row -> if (row.isNull(0)) null else EventId(Bytes.of(row.getBlob(0))) }
            .singleOrNull()

    /** Get the messages of [event]. A long message is split into several. */
    fun messagesOf(event: EventId): List<Message> = query("$SELECT_MESSAGE WHERE event = ? ORDER BY id", event.bytes, row = ::message)

    /** Get the messages with no event yet, oldest first. */
    fun messagesWithoutEvent(): List<Message> = query("$SELECT_MESSAGE WHERE event IS NULL ORDER BY id", row = ::message)

    fun setGroupMessageEvent(
        id: GroupMessageId,
        event: EventId,
    ) = update("UPDATE group_messages SET event = ? WHERE id = ?", event.bytes, id.value)

    fun groupMessageEvent(id: GroupMessageId): EventId? =
        query("SELECT event FROM group_messages WHERE id = ?", id.value) { row ->
            if (row.isNull(0)) null else EventId(Bytes.of(row.getBlob(0)))
        }.singleOrNull()

    // Events of linked accounts.

    /** Add the [events] that aren't here yet, in one transaction. */
    fun addEvents(events: List<Triple<EventId, Event, Bytes>>) {
        if (events.isEmpty()) return
        db.write {
            for ((i, event, bytes) in events) {
                // Never show an event before its parents. Device clocks can disagree.
                val parents = event.parents.chunked(MAX_ARGS).flatMap { chunk -> effective(chunk) }
                update(
                    "INSERT OR IGNORE INTO sync_events (id, graph, rank, time, effective, kind, refers, parents, bytes) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    i.bytes,
                    event.graph.bytes,
                    event.rank.toLong(),
                    event.time,
                    (parents + event.time).max(),
                    event.content.tag.toLong(),
                    event.content.refersTo?.bytes,
                    Bytes.concat(event.parents.map { it.bytes }),
                    bytes,
                )
            }
        }
    }

    private fun effective(ids: List<EventId>): List<Long> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            query("SELECT effective FROM sync_events WHERE id IN (${marks(ids.size)})", *ids.map { it.bytes }.toTypedArray()) {
                it.getLong(0)
            }
        }

    /** Get the read mark of each chat. */
    fun readMarks(): List<ReadMark> =
        query("SELECT graph, rank, event FROM read_marks") {
            ReadMark(GraphId(Bytes.of(it.getBlob(0))), it.getLong(1).toULong(), EventId(Bytes.of(it.getBlob(2))))
        }

    /** Save [marks]. A chat keeps its mark if that is a later one. */
    fun addReadMarks(marks: List<ReadMark>) {
        for (chunk in marks.chunked(MAX_ARGS / 3)) {
            update(
                "INSERT INTO read_marks (graph, rank, event) VALUES ${chunk.joinToString { "(?, ?, ?)" }} ON CONFLICT (graph) " +
                    "DO UPDATE SET rank = excluded.rank, event = excluded.event WHERE (excluded.rank, excluded.event) > (rank, event)",
                *chunk.flatMap { listOf(it.graph.bytes, it.rank.toLong(), it.event.bytes) }.toTypedArray(),
            )
        }
    }

    fun hasEvents(graph: GraphId): Boolean = query("SELECT 1 FROM sync_events WHERE graph = ? LIMIT 1", graph.bytes) { true }.isNotEmpty()

    /** Get the index of every event here. A replica starts from this index. */
    fun eventIndex(): Index =
        Index().apply {
            query("SELECT id, graph, rank, parents, length(bytes) FROM sync_events") { row ->
                val parents = row.getBlob(3)
                add(
                    EventId(Bytes.of(row.getBlob(0))),
                    GraphId(Bytes.of(row.getBlob(1))),
                    row.getLong(2).toULong(),
                    (0 until parents.size / ID_SIZE).map { EventId(Bytes.of(parents.copyOfRange(it * ID_SIZE, (it + 1) * ID_SIZE))) },
                    row.getLong(4).toInt(),
                )
            }
        }

    /** Get the bytes of the events in [ids] that are here. */
    fun eventBytes(ids: Collection<EventId>): Map<EventId, Bytes> =
        ids
            .chunked(MAX_ARGS)
            .flatMap { chunk ->
                query("SELECT id, bytes FROM sync_events WHERE id IN (${marks(chunk.size)})", *chunk.map { it.bytes }.toTypedArray()) {
                    EventId(Bytes.of(it.getBlob(0))) to Bytes.of(it.getBlob(1))
                }
            }.toMap()

    /** Get the events in [ids] that are here. */
    fun events(ids: Collection<EventId>): List<StoredEvent> =
        ids.chunked(MAX_ARGS).flatMap { chunk ->
            queryEvents("$SELECT_EVENT WHERE id IN (${marks(chunk.size)})", *chunk.map { it.bytes }.toTypedArray())
        }

    /** Get the events of [graph] by rank, then ID. The last writer wins in this order. */
    fun eventsByRank(graph: GraphId): List<StoredEvent> = queryEvents("$SELECT_EVENT WHERE graph = ? ORDER BY rank, id", graph.bytes)

    /** Get the event in [row], if it's there. */
    fun eventAt(row: Long): StoredEvent? = queryEvents("$SELECT_EVENT WHERE row = ?", row).singleOrNull()

    /**
     * Get up to [limit] events of [graph] with a content tag in [kinds], newest first in display order. They start
     * before [before], or at the newest if [before] is `null`.
     */
    fun shownEvents(
        graph: GraphId,
        kinds: Set<ULong>,
        before: StoredEvent?,
        limit: Int,
    ): List<StoredEvent> =
        queryEvents(
            "$SELECT_EVENT WHERE graph = ? AND kind IN (${kinds.joinToString()}) AND (rank, effective, id) < (?, ?, ?) " +
                "ORDER BY rank DESC, effective DESC, id DESC LIMIT ?",
            graph.bytes,
            before?.event?.rank?.toLong() ?: Long.MAX_VALUE,
            before?.effective ?: Long.MAX_VALUE,
            before?.id?.bytes ?: ByteArray(0),
            limit.toLong(),
        )

    /** Get the messages, files and missed calls to us in [graph], above [rank] and written at or after [since]. */
    fun unread(
        graph: GraphId,
        rank: Long,
        since: Long,
    ): List<StoredEvent> =
        toUs(
            queryEvents(
                "$SELECT_EVENT WHERE graph = ? AND kind IN (${THEIRS.joinToString()}) AND rank > ? AND time >= ? ORDER BY rank, id",
                graph.bytes,
                rank,
                since,
            ),
        )

    /** Get the newest message, file or missed call to us in [graph]. */
    fun newestToUs(graph: GraphId): StoredEvent? {
        var page = shownEvents(graph, THEIRS, null, NEWEST)
        while (page.isNotEmpty()) {
            toUs(page).firstOrNull()?.let { return it }
            page = shownEvents(graph, THEIRS, page.last(), NEWEST)
        }
        return null
    }

    private fun toUs(events: List<StoredEvent>): List<StoredEvent> {
        val ends =
            eventsAbout(events.filter { it.event.content is Content.CallStarted }.map { it.id })
                .groupBy({ it.event.content.refersTo }, { it.event.content as? Content.CallEnded })
        return events.filter { e ->
            when (val c = e.event.content) {
                is Content.File -> c.incoming

                // Only missed calls count.
                is Content.CallStarted -> c.incoming && ends[e.id].orEmpty().any { it != null && it.duration == null && !it.declined }

                else -> true
            }
        }
    }

    /** Get the events about any of [ids]: that they were sent or delivered, that a file or call ended, and so on. */
    fun eventsAbout(ids: Collection<EventId>): List<StoredEvent> =
        ids.chunked(MAX_ARGS).flatMap { chunk ->
            queryEvents("$SELECT_EVENT WHERE refers IN (${marks(chunk.size)})", *chunk.map { it.bytes }.toTypedArray())
        }

    /**
     * Get the unsent messages and files in the group of [graph]. A message is unsent if no group message refers to it
     * and no event marks it as sent, ended or refused.
     */
    fun unsentGroupEvents(graph: GraphId): List<StoredEvent> =
        queryEvents(
            "$SELECT_EVENT e WHERE graph = ? AND kind IN (${Tag.SEND}, ${Tag.SEND_PRIVATELY}, ${Tag.FILE}) " +
                "AND NOT EXISTS (SELECT 1 FROM group_messages WHERE event = e.id) " +
                "AND NOT EXISTS (SELECT 1 FROM sync_events m WHERE m.refers = e.id AND m.kind IN (${Tag.SENT}, ${Tag.FILE_ENDED}, ${Tag.REFUSED})) ORDER BY rank, id",
            graph.bytes,
        )

    /** Return up to [limit] chat call events newest first. */
    fun callEvents(limit: Int): List<StoredEvent> =
        queryEvents("$SELECT_EVENT WHERE kind = ${Tag.CALL_STARTED} ORDER BY time DESC LIMIT ?", limit.toLong())

    /** Get the events that [sql] selects with [SELECT_EVENT]. */
    private fun queryEvents(
        sql: String,
        vararg args: Any?,
    ): List<StoredEvent> = query(sql, *args, row = ::storedEvent).filterNotNull()

    /** Get the event in [row], or null if it doesn't decode. Test builds stored events in formats we no longer read. */
    private fun storedEvent(row: SQLiteStatement): StoredEvent? {
        val bytes = Bytes.of(row.getBlob(2))
        val event = Event.decode(bytes).getOrNull() ?: return null
        return StoredEvent(row.getLong(0), EventId(Bytes.of(row.getBlob(1))), event, row.getLong(3))
    }

    private fun message(row: SQLiteStatement) =
        Message(
            id = MessageId(row.getLong(0)),
            friend = row.key(1, FriendKey),
            outgoing = row.getBoolean(2),
            action = row.getBoolean(3),
            text = row.getText(4),
            time = row.getLong(5),
            delivered = row.getBoolean(6),
            file =
                if (row.isNull(7)) {
                    null
                } else {
                    FileTransfer(
                        name = row.getText(7),
                        size = row.getLong(8),
                        state = FileState.of(row.getLong(9).toInt()),
                        done = row.getLong(10),
                        file = File(row.getText(11)),
                    )
                },
            call =
                if (row.isNull(12)) {
                    null
                } else {
                    CallNote(row.getBoolean(12), CallOutcome.of(row.getLong(13).toInt()), row.getLong(14))
                },
        )

    /** Get the key in [column]. This can't fail, as the store only has keys that we put there. */
    private fun <K : Key> SQLiteStatement.key(
        column: Int,
        keys: Keys<K>,
    ): K = checkNotNull(keys.parse(getText(column))) { "not a key: ${getText(column)}" }

    private fun update(
        sql: String,
        vararg args: Any?,
    ) {
        query(sql, *args) { }
    }

    /**
     * Run an `INSERT` and return the ID of the new row. We can't use `RETURNING`, because the Android driver doesn't
     * run it as a query. Outside a transaction, the driver reads on a different connection than it writes on. On that
     * connection, `last_insert_rowid()` is 0.
     */
    private fun insert(
        sql: String,
        vararg args: Any?,
    ): Long {
        val insert = {
            update(sql, *args)
            query("SELECT last_insert_rowid()") { it.getLong(0) }.single()
        }
        return if (db.inTransaction()) insert() else db.write(insert)
    }

    /** Run [block] in a transaction. After a plain `BEGIN`, SQLCipher on Android only allows reading. */
    private fun <T> SQLiteConnection.write(block: () -> T): T {
        execSQL("BEGIN IMMEDIATE")
        try {
            return block().also { execSQL("COMMIT") }
        } catch (e: Exception) {
            execSQL("ROLLBACK")
            throw e
        }
    }

    private fun <T> query(
        sql: String,
        vararg args: Any?,
        row: (SQLiteStatement) -> T,
    ): List<T> =
        db.prepare(sql).use { statement ->
            args.forEachIndexed { i, arg ->
                when (arg) {
                    is String -> statement.bindText(i + 1, arg)
                    is Key -> statement.bindText(i + 1, arg.hex)
                    is Long -> statement.bindLong(i + 1, arg)
                    is Boolean -> statement.bindBoolean(i + 1, arg)
                    is Int -> statement.bindLong(i + 1, arg.toLong())
                    is ByteArray -> statement.bindBlob(i + 1, arg)
                    is Bytes -> statement.bindBlob(i + 1, arg.toByteArray())
                    null -> statement.bindNull(i + 1)
                    else -> error("can't bind ${arg::class}")
                }
            }
            buildList { while (statement.step()) add(row(statement)) }
        }

    private companion object {
        const val SELECT_MESSAGE =
            "SELECT id, friend, outgoing, action, text, time, delivered, file_name, file_size, file_state, file_done, file_path, " +
                "call_video, call_outcome, call_seconds " +
                "FROM messages"

        const val SELECT_GROUP_MESSAGE =
            "SELECT id, chat_id, peer_key, peer_name, outgoing, action, private, text, time, sent, to_key, to_name, " +
                "file_name, file_size, file_state, file_done, file_path FROM group_messages"

        const val SELECT_GROUP_FILE =
            "SELECT id, chat_id, peer_key, peer_name, outgoing, action, private, text, time, sent, to_key, to_name, " +
                "file_name, file_size, file_state, file_done, file_path, file_info FROM group_messages"

        const val SELECT_EVENT = "SELECT row, id, bytes, effective FROM sync_events"

        /** Bound arguments per query. Older SQLite versions take up to 999. */
        const val MAX_ARGS = 500

        /** The bytes in an event ID. */
        const val ID_SIZE = 32

        /** The content tags of events from others. Only these count as unread. */
        val THEIRS = setOf(Tag.RECEIVED, Tag.FILE, Tag.CALL_STARTED, Tag.RECEIVED_PRIVATELY)

        /** The number of events that [newestToUs] reads at once. */
        const val NEWEST = 20

        const val SCHEMA_VERSION = 7

        /**
         * Migrations from each version to the next. The first takes version 1 to 2. A new store gets the newest version
         * from [SCHEMA] directly.
         */
        val MIGRATIONS =
            listOf<Store.() -> Unit>(
                {
                    // Some version 1 stores, made by test builds, have these already.
                    addColumn("messages", "call_video INTEGER")
                    addColumn("messages", "call_outcome INTEGER")
                    addColumn("messages", "call_seconds INTEGER")
                },
                {
                    MUTE_COLUMNS.forEach { addColumn("friends", it) }
                    (MUTE_COLUMNS + GROUP_MUTE_COLUMN).forEach { addColumn("groups", it) }
                    // Previous versions limited group notifications to mentions. Preserve this mute behaviour until the user
                    // unmutes.
                    db.execSQL("UPDATE groups SET muted = 1, mute_mentions = 1")
                    db.execSQL(CALLS_INDEX)
                },
                {
                    DRAFT_COLUMNS.forEach {
                        addColumn("friends", it)
                        addColumn("groups", it)
                    }
                },
                {
                    addColumn("friends", NICKNAME_COLUMN)
                    GROUP_COLUMNS.forEach { addColumn("groups", it) }
                    RECIPIENT_COLUMNS.forEach { addColumn("group_messages", it) }
                    addColumn("group_invites", KIND_COLUMN)
                    db.execSQL(IGNORED_PEERS)
                },
                {
                    FRIEND_SWITCHES.forEach { addColumn("friends", it) }
                    SYNC_EVENTS.forEach(db::execSQL)
                    addColumn("messages", EVENT_COLUMN)
                    addColumn("group_messages", EVENT_COLUMN)
                    GROUP_FILE_COLUMNS.forEach { addColumn("group_messages", it) }
                    EVENT_INDEXES.forEach(db::execSQL)
                    db.execSQL(BLOBS)
                },
                {
                    db.execSQL(READ_MARKS)
                },
            )

        /** The columns of a [Mute]. `muted_until` is `NULL` for a mute that doesn't end. */
        val MUTE_COLUMNS = listOf("muted INTEGER NOT NULL DEFAULT 0", "muted_until INTEGER")
        const val GROUP_MUTE_COLUMN = "mute_mentions INTEGER NOT NULL DEFAULT 0"

        /** The columns of a [Draft]. `draft_reply` is `NULL` if the draft isn't a reply. */
        val DRAFT_COLUMNS = listOf("draft TEXT NOT NULL DEFAULT ''", "draft_reply_name TEXT", "draft_reply TEXT")
        const val DRAFT = "draft, draft_reply_name, draft_reply"
        const val SET_DRAFT = "draft = ?, draft_reply_name = ?, draft_reply = ?"

        /** A name we gave the friend. If empty, we use their own name. */
        const val NICKNAME_COLUMN = "nickname TEXT NOT NULL DEFAULT ''"

        /** The columns for [Friend.hideAfterZero] and [Friend.picturesAsQoi]. */
        val FRIEND_SWITCHES = listOf("hide_after_zero INTEGER NOT NULL DEFAULT 0", "pictures_as_qoi INTEGER NOT NULL DEFAULT 0")

        /** [GroupKind] column for groups and invites. */
        const val KIND_COLUMN = "kind INTEGER NOT NULL DEFAULT 0"

        /** The [Recipient] of a private group draft or outgoing private message. */
        val RECIPIENT_COLUMNS = listOf("to_key TEXT", "to_name TEXT")
        val GROUP_COLUMNS = listOf(KIND_COLUMN, "relay_bot TEXT", "draft_to_key TEXT", "draft_to_name TEXT")

        const val IGNORED_PEERS =
            "CREATE TABLE ignored_peers (chat_id TEXT NOT NULL, peer_key TEXT NOT NULL, PRIMARY KEY (chat_id, peer_key))"

        const val CALLS_INDEX = "CREATE INDEX messages_calls ON messages (id) WHERE call_outcome IS NOT NULL"

        /** The columns of a group file. Group files have the columns of friend files, plus the share hash and the info. */
        val GROUP_FILE_COLUMNS =
            listOf(
                "file_name TEXT",
                "file_size INTEGER",
                "file_state INTEGER",
                "file_done INTEGER",
                "file_path TEXT",
                "file_hash BLOB",
                "file_info BLOB",
            )

        /** This home table maps blob IDs to file paths for device downloads. */
        const val BLOBS = "CREATE TABLE blobs (blob BLOB PRIMARY KEY, path TEXT NOT NULL)"

        /** Read marks of a home or a linked device. */
        const val READ_MARKS = "CREATE TABLE read_marks (graph BLOB PRIMARY KEY, rank INTEGER NOT NULL, event BLOB NOT NULL)"

        /** On a home: the event ID of a message for the devices. */
        const val EVENT_COLUMN = "event BLOB"

        val EVENT_INDEXES =
            listOf(
                "CREATE INDEX messages_by_event ON messages (event) WHERE event IS NOT NULL",
                "CREATE INDEX group_messages_by_event ON group_messages (event) WHERE event IS NOT NULL",
            )

        /**
         * The events of a linked account. The row of an event is the [MessageId] of the message it shows. `effective`
         * is the display time, never before the parents. `refers` is the event it is about, and `parents` holds the
         * parent IDs one after another.
         */
        val SYNC_EVENTS =
            listOf(
                """
                CREATE TABLE sync_events (
                    row INTEGER PRIMARY KEY,
                    id BLOB NOT NULL UNIQUE,
                    graph BLOB NOT NULL,
                    rank INTEGER NOT NULL,
                    time INTEGER NOT NULL,
                    effective INTEGER NOT NULL,
                    kind INTEGER NOT NULL,
                    refers BLOB,
                    parents BLOB NOT NULL,
                    bytes BLOB NOT NULL
                )
                """,
                "CREATE INDEX sync_events_shown ON sync_events (graph, rank, effective, id)",
                "CREATE INDEX sync_events_refers ON sync_events (refers) WHERE refers IS NOT NULL",
                "CREATE INDEX sync_events_calls ON sync_events (time) WHERE kind = ${Tag.CALL_STARTED}",
            )

        val SCHEMA =
            listOf(
                """
                CREATE TABLE friends (
                    key TEXT PRIMARY KEY,
                    name TEXT NOT NULL DEFAULT '',
                    status_message TEXT NOT NULL DEFAULT '',
                    unread INTEGER NOT NULL DEFAULT 0,
                    avatar_hash TEXT NOT NULL DEFAULT '',
                    muted INTEGER NOT NULL DEFAULT 0,
                    muted_until INTEGER,
                    draft TEXT NOT NULL DEFAULT '',
                    draft_reply_name TEXT,
                    draft_reply TEXT,
                    nickname TEXT NOT NULL DEFAULT '',
                    hide_after_zero INTEGER NOT NULL DEFAULT 0,
                    pictures_as_qoi INTEGER NOT NULL DEFAULT 0
                )
                """,
                """
                CREATE TABLE messages (
                    id INTEGER PRIMARY KEY,
                    friend TEXT NOT NULL,
                    outgoing INTEGER NOT NULL,
                    action INTEGER NOT NULL,
                    text TEXT NOT NULL,
                    time INTEGER NOT NULL,
                    delivered INTEGER NOT NULL,
                    -- Set for files only.
                    file_name TEXT,
                    file_size INTEGER,
                    file_state INTEGER,
                    file_done INTEGER,
                    file_id TEXT,
                    file_path TEXT,
                    -- Set for calls only.
                    call_video INTEGER,
                    call_outcome INTEGER,
                    call_seconds INTEGER,
                    event BLOB
                )
                """,
                "CREATE INDEX messages_by_friend ON messages (friend, id)",
                CALLS_INDEX,
                "CREATE TABLE requests (key TEXT PRIMARY KEY, message TEXT NOT NULL, time INTEGER NOT NULL)",
                """
                CREATE TABLE groups (
                    chat_id TEXT PRIMARY KEY,
                    unread INTEGER NOT NULL DEFAULT 0,
                    muted INTEGER NOT NULL DEFAULT 0,
                    muted_until INTEGER,
                    mute_mentions INTEGER NOT NULL DEFAULT 0,
                    draft TEXT NOT NULL DEFAULT '',
                    draft_reply_name TEXT,
                    draft_reply TEXT,
                    kind INTEGER NOT NULL DEFAULT 0,
                    relay_bot TEXT,
                    draft_to_key TEXT,
                    draft_to_name TEXT
                )
                """,
                """
                CREATE TABLE group_messages (
                    id INTEGER PRIMARY KEY,
                    chat_id TEXT NOT NULL,
                    peer_key TEXT NOT NULL,
                    peer_name TEXT NOT NULL,
                    outgoing INTEGER NOT NULL,
                    action INTEGER NOT NULL,
                    private INTEGER NOT NULL,
                    text TEXT NOT NULL,
                    time INTEGER NOT NULL,
                    sent INTEGER NOT NULL,
                    to_key TEXT,
                    to_name TEXT,
                    event BLOB,
                    file_name TEXT,
                    file_size INTEGER,
                    file_state INTEGER,
                    file_done INTEGER,
                    file_path TEXT,
                    file_hash BLOB,
                    file_info BLOB
                )
                """,
                "CREATE INDEX group_messages_by_group ON group_messages (chat_id, id)",
                """
                CREATE TABLE group_invites (
                    friend TEXT NOT NULL,
                    name TEXT NOT NULL,
                    data TEXT NOT NULL,
                    time INTEGER NOT NULL,
                    kind INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (friend, data)
                )
                """,
                IGNORED_PEERS,
                "CREATE TABLE settings (name TEXT PRIMARY KEY, value TEXT NOT NULL)",
            ) + SYNC_EVENTS + EVENT_INDEXES + BLOBS + READ_MARKS
    }
}
