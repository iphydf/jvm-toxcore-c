package chat.tox.sync

// All events are immutable. We hash encoded bytes to compute event IDs. We
// derive all account state from events.

enum class MessageKind { NORMAL, ACTION }

enum class ChatKind { GROUP, CONFERENCE }

/** An account that a client holds: [account] is the key of its home, and [home] is true if the client is that home. */
data class HeldAccount(
    val account: PublicKey,
    val name: String,
    val home: Boolean,
) {
    fun encode(): Bytes = MsgPack.array(listOf(MsgPack.bin(account.bytes), MsgPack.str(name), MsgPack.bool(home)))

    companion object {
        fun read(r: Reader): HeldAccount = r.fields { HeldAccount(PublicKey(field { key() }), field { str() }, field { bool() }) }
    }
}

/**
 * Event content. Conversation graph kinds start at tag 0 and account kinds
 * start at tag 64.
 *
 * Message events store raw Tox bytes. A display client decodes message bytes
 * when rendering.
 */
sealed class Content {
    /** A message in a group or conference. [sender] is the sender's name at the time. */
    data class Received(
        val from: PublicKey?,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** A device asks the home to send this. [sender] is our name at the time. */
    data class Send(
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** Tox took the [Send]. */
    data class Sent(
        val intent: EventId,
    ) : Content()

    data class Delivered(
        val intent: EventId,
    ) : Content()

    data class Notice(
        val text: String,
    ) : Content()

    /** For a file from a device, [blob] is the blob that the device asks the home to send. */
    data class File(
        val sender: String,
        val fileId: Bytes?,
        val name: String,
        val size: ULong,
        val incoming: Boolean,
        val blob: BlobId?,
    ) : Content()

    /** [blob] is the home file copy. Linked devices can fetch this blob. */
    data class FileEnded(
        val file: EventId,
        val ok: Boolean,
        val blob: BlobId?,
    ) : Content()

    /** A device accepts or declines a file. */
    data class FileAnswered(
        val file: EventId,
        val accepted: Boolean,
    ) : Content()

    data class CallStarted(
        val sender: String,
        val incoming: Boolean,
        val video: Boolean,
    ) : Content()

    /**
     * [duration] is the connected time in ms, or null if the call didn't
     * connect. [declined] is true if it rang here and the user declined.
     */
    data class CallEnded(
        val call: EventId,
        val duration: ULong?,
        val declined: Boolean,
    ) : Content()

    /** A private message in a group. [sender] is the sender's name at the time. */
    data class ReceivedPrivately(
        val from: PublicKey,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** A device asks the home to send this privately. [sender] is our name at the time. */
    data class SendPrivately(
        val to: PublicKey,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    data class PeerJoined(
        val peer: PublicKey,
        val name: String,
    ) : Content()

    /** [name] is the name the peer had when leaving. */
    data class PeerLeft(
        val peer: PublicKey,
        val name: String,
    ) : Content()

    data class PeerRenamed(
        val peer: PublicKey,
        val old: String,
        val name: String,
    ) : Content()

    /** [by] is null if the home doesn't know the key of the peer who set it. */
    data class TopicSet(
        val by: PublicKey?,
        val name: String,
        val topic: String,
    ) : Content()

    /** The name of a chat: a conference title or a group name. [by] is as in [TopicSet]. */
    data class TitleSet(
        val by: PublicKey?,
        val name: String,
        val title: String,
    ) : Content()

    /** [by] gave [peer] a role, or kicked them if [role] is null. The keys are as in [TopicSet]. */
    data class Moderated(
        val by: PublicKey?,
        val name: String,
        val peer: PublicKey?,
        val peerName: String,
        val role: Role?,
    ) : Content()

    /** An event from a device that the home took but can't carry out. [reason] says why. */
    data class Refused(
        val event: EventId,
        val reason: String,
    ) : Content()

    data class WantFriend(
        val pk: PublicKey,
        val requestMessage: String?,
        val nospam: UInt?,
    ) : Content()

    data class UnwantFriend(
        val pk: PublicKey,
    ) : Content()

    data class ReadUpTo(
        val graph: GraphId,
        val event: EventId,
        val rank: ULong,
    ) : Content()

    data class FriendRequest(
        val pk: PublicKey,
        val message: String,
    ) : Content()

    data class MergeChat(
        val chat: ChatId,
        val bot: PublicKey,
        val into: ChatId,
        val intoBot: PublicKey,
        val merged: Boolean,
    ) : Content()

    data class RelayBot(
        val chat: ChatId,
        val bot: PublicKey,
        val relays: Boolean,
    ) : Content()

    data class Fact(
        val subject: Subject,
        val value: Value,
    ) : Content()

    data class Wish(
        val subject: Subject,
        val value: Value,
    ) : Content()

    /** [name] is empty for conferences. [invite] is the data Tox joins the chat with. */
    data class ChatInvite(
        val from: PublicKey,
        val kind: ChatKind,
        val name: String,
        val invite: Bytes,
    ) : Content()

    /** Join or decline an invite. [password] is for groups that have one. */
    data class AnswerInvite(
        val invite: EventId,
        val join: Boolean,
        val password: String?,
    ) : Content()

    /**
     * [chat] is the chat joined, or null if Tox refused. [needsPassword] is
     * true if the password was missing or wrong.
     */
    data class InviteJoined(
        val invite: EventId,
        val chat: ChatId?,
        val needsPassword: Boolean,
    ) : Content()

    data class SettingContent(
        val scope: Scope,
        val setting: Kept,
    ) : Content()

    data class ClearSetting(
        val scope: Scope,
        val settingKind: UInt,
    ) : Content()

    data class Device(
        val pk: PublicKey,
        val name: String,
    ) : Content()

    data class DeviceGone(
        val pk: PublicKey,
    ) : Content()

    /** Asks the home to found a group or conference. Only groups have a [privacy]. */
    data class NewChat(
        val kind: ChatKind,
        val name: String,
        val privacy: Privacy,
    ) : Content()

    /** Asks the home to join a public group by chat ID. */
    data class JoinChat(
        val chatId: Bytes,
        val password: String?,
    ) : Content()

    data class InviteToChat(
        val chat: ChatId,
        val friend: PublicKey,
    ) : Content()

    /** The result of a [NewChat] or [JoinChat]. [chat] is null if Tox refused. */
    data class ChatJoined(
        val intent: EventId,
        val chat: ChatId?,
    ) : Content()

    /** Web Push endpoint of [device]: the [url], the P-256 public [key], the [auth] secret, and whether to send a [preview]. An empty [url] clears it. */
    data class PushEndpoint(
        val device: PublicKey,
        val url: String,
        val key: Bytes,
        val auth: Bytes,
        val preview: Boolean = false,
    ) : Content()

    /**
     * Describes [device]: the client [app], the [host] (device name of a phone, host name of a computer), the [os] and
     * the [accounts] the client holds.
     */
    data class DeviceInfo(
        val device: PublicKey,
        val app: String,
        val host: String,
        val os: String,
        val accounts: List<HeldAccount>,
    ) : Content()

    /** Content from a newer version. We store such content and pass it on, but don't understand it. */
    data class Unknown(
        val unknownTag: ULong,
    ) : Content()

    object Tag {
        const val RECEIVED = 0uL
        const val SEND = 1uL
        const val SENT = 2uL
        const val DELIVERED = 3uL
        const val NOTICE = 4uL
        const val FILE = 5uL
        const val FILE_ENDED = 6uL
        const val FILE_ANSWERED = 7uL
        const val CALL_STARTED = 8uL
        const val CALL_ENDED = 9uL
        const val RECEIVED_PRIVATELY = 10uL
        const val SEND_PRIVATELY = 11uL
        const val PEER_JOINED = 12uL
        const val PEER_LEFT = 13uL
        const val PEER_RENAMED = 14uL
        const val TOPIC_SET = 15uL
        const val TITLE_SET = 16uL
        const val MODERATED = 17uL
        const val REFUSED = 18uL
        const val WANT_FRIEND = 64uL
        const val UNWANT_FRIEND = 65uL
        const val READ_UP_TO = 66uL
        const val FRIEND_REQUEST = 67uL
        const val MERGE_CHAT = 68uL
        const val RELAY_BOT = 69uL
        const val FACT = 70uL
        const val WISH = 71uL
        const val CHAT_INVITE = 72uL
        const val ANSWER_INVITE = 73uL
        const val INVITE_JOINED = 74uL
        const val SETTING_CONTENT = 75uL
        const val CLEAR_SETTING = 76uL
        const val DEVICE = 77uL
        const val DEVICE_GONE = 78uL
        const val NEW_CHAT = 79uL
        const val JOIN_CHAT = 80uL
        const val INVITE_TO_CHAT = 81uL
        const val CHAT_JOINED = 82uL
        const val PUSH_ENDPOINT = 83uL
        const val DEVICE_INFO = 84uL
    }

    val tag: ULong
        get() =
            when (this) {
                is Received -> Tag.RECEIVED
                is Send -> Tag.SEND
                is Sent -> Tag.SENT
                is Delivered -> Tag.DELIVERED
                is Notice -> Tag.NOTICE
                is File -> Tag.FILE
                is FileEnded -> Tag.FILE_ENDED
                is FileAnswered -> Tag.FILE_ANSWERED
                is CallStarted -> Tag.CALL_STARTED
                is CallEnded -> Tag.CALL_ENDED
                is ReceivedPrivately -> Tag.RECEIVED_PRIVATELY
                is SendPrivately -> Tag.SEND_PRIVATELY
                is PeerJoined -> Tag.PEER_JOINED
                is PeerLeft -> Tag.PEER_LEFT
                is PeerRenamed -> Tag.PEER_RENAMED
                is TopicSet -> Tag.TOPIC_SET
                is TitleSet -> Tag.TITLE_SET
                is Moderated -> Tag.MODERATED
                is Refused -> Tag.REFUSED
                is WantFriend -> Tag.WANT_FRIEND
                is UnwantFriend -> Tag.UNWANT_FRIEND
                is ReadUpTo -> Tag.READ_UP_TO
                is FriendRequest -> Tag.FRIEND_REQUEST
                is MergeChat -> Tag.MERGE_CHAT
                is RelayBot -> Tag.RELAY_BOT
                is Fact -> Tag.FACT
                is Wish -> Tag.WISH
                is ChatInvite -> Tag.CHAT_INVITE
                is AnswerInvite -> Tag.ANSWER_INVITE
                is InviteJoined -> Tag.INVITE_JOINED
                is SettingContent -> Tag.SETTING_CONTENT
                is ClearSetting -> Tag.CLEAR_SETTING
                is Device -> Tag.DEVICE
                is DeviceGone -> Tag.DEVICE_GONE
                is NewChat -> Tag.NEW_CHAT
                is JoinChat -> Tag.JOIN_CHAT
                is InviteToChat -> Tag.INVITE_TO_CHAT
                is ChatJoined -> Tag.CHAT_JOINED
                is PushEndpoint -> Tag.PUSH_ENDPOINT
                is DeviceInfo -> Tag.DEVICE_INFO
                is Unknown -> unknownTag
            }

    /**
     * Get the event that a mark refers to. Marks say that a message was sent or
     * delivered, or that a file or call ended.
     */
    val refersTo: EventId?
        get() =
            when (this) {
                is Sent -> intent
                is Delivered -> intent
                is FileEnded -> file
                is FileAnswered -> file
                is CallEnded -> call
                is Refused -> event
                else -> null
            }

    /** Encode into `[tag, [fields]]` or `[tag, field]` for single-field content. */
    fun encode(): Bytes {
        val payload =
            when (this) {
                is Received -> {
                    fields(MsgPack.opt(from?.let(::key)), MsgPack.str(sender), MsgPack.bin(message), kindOf(kind))
                }

                is Send -> {
                    fields(MsgPack.str(sender), MsgPack.bin(message), kindOf(kind))
                }

                is Sent -> {
                    eid(intent)
                }

                is Delivered -> {
                    eid(intent)
                }

                is Notice -> {
                    MsgPack.str(text)
                }

                is File -> {
                    fields(
                        MsgPack.str(sender),
                        MsgPack.opt(fileId?.let(MsgPack::bin)),
                        MsgPack.str(name),
                        MsgPack.uint(size),
                        MsgPack.bool(incoming),
                        blob(blob),
                    )
                }

                is FileEnded -> {
                    fields(eid(file), MsgPack.bool(ok), blob(blob))
                }

                is FileAnswered -> {
                    fields(eid(file), MsgPack.bool(accepted))
                }

                is CallStarted -> {
                    fields(MsgPack.str(sender), MsgPack.bool(incoming), MsgPack.bool(video))
                }

                is CallEnded -> {
                    fields(eid(call), MsgPack.opt(duration?.let { MsgPack.uint(it) }), MsgPack.bool(declined))
                }

                is WantFriend -> {
                    fields(
                        key(pk),
                        MsgPack.opt(requestMessage?.let(MsgPack::str)),
                        MsgPack.opt(nospam?.let { MsgPack.uint(it.toULong()) }),
                    )
                }

                is UnwantFriend -> {
                    key(pk)
                }

                is ReadUpTo -> {
                    fields(MsgPack.bin(graph.bytes), eid(event), MsgPack.uint(rank))
                }

                is FriendRequest -> {
                    fields(key(pk), MsgPack.str(message))
                }

                is MergeChat -> {
                    fields(chat.encode(), key(bot), into.encode(), key(intoBot), MsgPack.bool(merged))
                }

                is RelayBot -> {
                    fields(chat.encode(), key(bot), MsgPack.bool(relays))
                }

                is Fact -> {
                    fields(subject.encode(), value.encode())
                }

                is Wish -> {
                    fields(subject.encode(), value.encode())
                }

                is ChatInvite -> {
                    fields(key(from), MsgPack.uint(kind.ordinal.toLong()), MsgPack.str(name), MsgPack.bin(invite))
                }

                is AnswerInvite -> {
                    fields(eid(invite), MsgPack.bool(join), MsgPack.opt(password?.let(MsgPack::str)))
                }

                is InviteJoined -> {
                    fields(eid(invite), MsgPack.opt(chat?.encode()), MsgPack.bool(needsPassword))
                }

                is SettingContent -> {
                    fields(scope.encode(), setting.encode())
                }

                is ClearSetting -> {
                    fields(scope.encode(), MsgPack.uint(settingKind.toULong()))
                }

                is ReceivedPrivately -> {
                    fields(key(from), MsgPack.str(sender), MsgPack.bin(message), kindOf(kind))
                }

                is SendPrivately -> {
                    fields(key(to), MsgPack.str(sender), MsgPack.bin(message), kindOf(kind))
                }

                is PeerJoined -> {
                    fields(key(peer), MsgPack.str(name))
                }

                is PeerLeft -> {
                    fields(key(peer), MsgPack.str(name))
                }

                is PeerRenamed -> {
                    fields(key(peer), MsgPack.str(old), MsgPack.str(name))
                }

                is TopicSet -> {
                    fields(MsgPack.opt(by?.let(::key)), MsgPack.str(name), MsgPack.str(topic))
                }

                is TitleSet -> {
                    fields(MsgPack.opt(by?.let(::key)), MsgPack.str(name), MsgPack.str(title))
                }

                is Moderated -> {
                    fields(
                        MsgPack.opt(by?.let(::key)),
                        MsgPack.str(name),
                        MsgPack.opt(peer?.let(::key)),
                        MsgPack.str(peerName),
                        MsgPack.opt(role?.let(::enum)),
                    )
                }

                is Refused -> {
                    fields(eid(event), MsgPack.str(reason))
                }

                is Device -> {
                    fields(key(pk), MsgPack.str(name))
                }

                is DeviceGone -> {
                    key(pk)
                }

                is NewChat -> {
                    fields(MsgPack.uint(kind.ordinal.toLong()), MsgPack.str(name), MsgPack.uint(privacy.ordinal.toLong()))
                }

                is JoinChat -> {
                    fields(MsgPack.bin(chatId), MsgPack.opt(password?.let(MsgPack::str)))
                }

                is InviteToChat -> {
                    fields(chat.encode(), key(friend))
                }

                is ChatJoined -> {
                    fields(eid(intent), MsgPack.opt(chat?.encode()))
                }

                is PushEndpoint -> {
                    fields(key(device), MsgPack.str(url), MsgPack.bin(key), MsgPack.bin(auth), MsgPack.bool(preview))
                }

                is DeviceInfo -> {
                    fields(key(device), MsgPack.str(app), MsgPack.str(host), MsgPack.str(os), MsgPack.array(accounts.map { it.encode() }))
                }

                is Unknown -> {
                    error("Unknown content is not written")
                }
            }
        return MsgPack.array(MsgPack.uint(tag), payload)
    }

    companion object {
        private fun fields(vararg items: Bytes): Bytes = MsgPack.array(items.asList())

        private fun key(pk: PublicKey): Bytes = MsgPack.bin(pk.bytes)

        private fun eid(i: EventId): Bytes = MsgPack.bin(i.bytes)

        private fun blob(b: BlobId?): Bytes = MsgPack.opt(b?.let { MsgPack.bin(it.bytes) })

        private fun kindOf(kind: MessageKind): Bytes = MsgPack.uint(kind.ordinal.toLong())

        private fun Reader.eventId(): EventId = EventId(key())

        private fun Reader.publicKey(): PublicKey = PublicKey(key())

        private fun Reader.messageKind(): MessageKind = if (uint() == 1uL) MessageKind.ACTION else MessageKind.NORMAL

        private fun Reader.word32(): UInt = uint().let { if (it > UInt.MAX_VALUE) fail("Out of range") else it.toUInt() }

        private fun Fields.blob(): BlobId? = optional { BlobId(key()) }

        /** Read the fields of a structure. These are in the single field after the tag. */
        private fun <T> Fields.struct(read: Fields.() -> T): T = field { fields(read) }

        fun read(r: Reader): Content =
            r.variant({ tag ->
                when (tag) {
                    Tag.RECEIVED -> {
                        struct { Received(optional { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    Tag.SEND -> {
                        struct { Send(field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    Tag.SENT -> {
                        Sent(field { eventId() })
                    }

                    Tag.DELIVERED -> {
                        Delivered(field { eventId() })
                    }

                    Tag.NOTICE -> {
                        Notice(field { str() })
                    }

                    Tag.FILE -> {
                        struct {
                            File(field { str() }, optional { key() }, field { str() }, field { uint() }, field { bool() }, blob())
                        }
                    }

                    Tag.FILE_ENDED -> {
                        struct { FileEnded(field { eventId() }, field { bool() }, blob()) }
                    }

                    Tag.FILE_ANSWERED -> {
                        struct { FileAnswered(field { eventId() }, field { bool() }) }
                    }

                    Tag.CALL_STARTED -> {
                        struct { CallStarted(field { str() }, field { bool() }, field { bool() }) }
                    }

                    Tag.CALL_ENDED -> {
                        struct { CallEnded(field { eventId() }, optional { uint() }, laterFlag()) }
                    }

                    Tag.RECEIVED_PRIVATELY -> {
                        struct { ReceivedPrivately(field { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    Tag.SEND_PRIVATELY -> {
                        struct { SendPrivately(field { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    Tag.PEER_JOINED -> {
                        struct { PeerJoined(field { publicKey() }, field { str() }) }
                    }

                    Tag.PEER_LEFT -> {
                        struct { PeerLeft(field { publicKey() }, field { str() }) }
                    }

                    Tag.PEER_RENAMED -> {
                        struct { PeerRenamed(field { publicKey() }, field { str() }, field { str() }) }
                    }

                    Tag.TOPIC_SET -> {
                        struct { TopicSet(optional { publicKey() }, field { str() }, field { str() }) }
                    }

                    Tag.TITLE_SET -> {
                        struct { TitleSet(optional { publicKey() }, field { str() }, field { str() }) }
                    }

                    // If the role is unknown, the content is unknown.
                    Tag.MODERATED -> {
                        struct {
                            val by = optional { publicKey() }
                            val name = field { str() }
                            val peer = optional { publicKey() }
                            val peerName = field { str() }
                            val role = optional { Known(readEnum(Role.entries)) }
                            if (role != null && role.value == null) null else Moderated(by, name, peer, peerName, role?.value)
                        }
                    }

                    Tag.REFUSED -> {
                        struct { Refused(field { eventId() }, field { str() }) }
                    }

                    Tag.WANT_FRIEND -> {
                        struct { WantFriend(field { publicKey() }, optional { str() }, optional { word32() }) }
                    }

                    Tag.UNWANT_FRIEND -> {
                        UnwantFriend(field { publicKey() })
                    }

                    Tag.READ_UP_TO -> {
                        struct { ReadUpTo(GraphId(field { key() }), field { eventId() }, field { uint() }) }
                    }

                    Tag.FRIEND_REQUEST -> {
                        struct { FriendRequest(field { publicKey() }, field { str() }) }
                    }

                    Tag.MERGE_CHAT -> {
                        struct {
                            MergeChat(
                                field { ChatId.read(this) },
                                field { publicKey() },
                                field { ChatId.read(this) },
                                field { publicKey() },
                                field { bool() },
                            )
                        }
                    }

                    Tag.RELAY_BOT -> {
                        struct { RelayBot(field { ChatId.read(this) }, field { publicKey() }, field { bool() }) }
                    }

                    Tag.FACT -> {
                        struct { Fact(field { Subject.read(this) }, field { Value.read(this) }) }
                    }

                    Tag.WISH -> {
                        struct { Wish(field { Subject.read(this) }, field { Value.read(this) }) }
                    }

                    // If the chat kind is unknown, the content is unknown.
                    Tag.CHAT_INVITE -> {
                        struct {
                            val from = field { publicKey() }
                            val kind = field { uint() }
                            val name = field { str() }
                            val invite = field { bin() }
                            chatKind(kind)?.let { ChatInvite(from, it, name, invite) }
                        }
                    }

                    Tag.ANSWER_INVITE -> {
                        struct { AnswerInvite(field { eventId() }, field { bool() }, optional { str() }) }
                    }

                    Tag.INVITE_JOINED -> {
                        struct { InviteJoined(field { eventId() }, optional { ChatId.read(this) }, laterFlag()) }
                    }

                    Tag.SETTING_CONTENT -> {
                        struct { SettingContent(field { Scope.read(this) }, field { Kept.read(this) }) }
                    }

                    Tag.CLEAR_SETTING -> {
                        struct { ClearSetting(field { Scope.read(this) }, field { word32() }) }
                    }

                    Tag.DEVICE -> {
                        struct { Device(field { publicKey() }, field { str() }) }
                    }

                    Tag.DEVICE_GONE -> {
                        DeviceGone(field { publicKey() })
                    }

                    // If the kind or privacy is unknown, the content is unknown.
                    Tag.NEW_CHAT -> {
                        struct {
                            val kind = chatKind(field { uint() })
                            val name = field { str() }
                            val privacy = field { uint() }.let { if (it < 2uL) Privacy.entries[it.toInt()] else null }
                            if (kind == null || privacy == null) null else NewChat(kind, name, privacy)
                        }
                    }

                    Tag.JOIN_CHAT -> {
                        struct { JoinChat(field { key() }, optional { str() }) }
                    }

                    Tag.INVITE_TO_CHAT -> {
                        struct { InviteToChat(field { ChatId.read(this) }, field { publicKey() }) }
                    }

                    Tag.CHAT_JOINED -> {
                        struct { ChatJoined(field { eventId() }, optional { ChatId.read(this) }) }
                    }

                    Tag.PUSH_ENDPOINT -> {
                        struct { PushEndpoint(field { publicKey() }, field { str() }, field { bin() }, field { bin() }, laterFlag()) }
                    }

                    Tag.DEVICE_INFO -> {
                        struct {
                            DeviceInfo(
                                field { publicKey() },
                                field { str() },
                                field { str() },
                                field { str() },
                                field { list { HeldAccount.read(this) } },
                            )
                        }
                    }

                    else -> {
                        null
                    }
                }
            }, { Unknown(it) })

        private fun chatKind(kind: ULong): ChatKind? =
            when (kind) {
                0uL -> ChatKind.GROUP
                1uL -> ChatKind.CONFERENCE
                else -> null
            }
    }
}

data class Event(
    val graph: GraphId,
    val author: PublicKey,
    val parents: List<EventId>,
    val rank: ULong,
    /** Unix epoch timestamp in milliseconds from the author device clock. */
    val time: Long,
    val content: Content,
) {
    /** Encode as `[version, event]`. The hash of this encoding is the event ID. */
    fun encode(): Bytes =
        MsgPack.array(
            MsgPack.uint(VERSION),
            MsgPack.array(
                MsgPack.bin(graph.bytes),
                MsgPack.bin(author.bytes),
                MsgPack.array(parents.map { MsgPack.bin(it.bytes) }),
                MsgPack.uint(rank),
                MsgPack.sint(time),
                content.encode(),
            ),
        )

    companion object {
        const val VERSION: Long = 3

        /** Decode an event. Nothing may follow, because the ID is the hash of these bytes. */
        fun decode(bytes: Bytes): Result<Event> =
            MsgPack.decodeExact(bytes) {
                tuple {
                    val version = field { uint() }
                    if (version != VERSION.toULong()) fail("Unknown event version")
                    field {
                        fields {
                            val graph = GraphId(field { key() })
                            val author = PublicKey(field { key() })
                            val parents = field { list { EventId(key()) } }
                            val rank = field { uint() }
                            val time = field { sint() }
                            if (time < -Setting.MAX_TIME || time > Setting.MAX_TIME) fail("Time out of range")
                            Event(graph, author, parents, rank, time, field { Content.read(this) })
                        }
                    }
                }
            }
    }
}
