package chat.tox.sync

// Immutable, content-addressed records. All account state is derived from
// them.

enum class MessageKind { NORMAL, ACTION }

enum class ChatKind { GROUP, CONFERENCE }

/**
 * Conversation kinds (in a conversation's graph) have tags from 0, account
 * kinds from 64. Message bytes are as Tox carries them: only clients that show
 * them decode them.
 */
sealed class Content {
    /** Sender in a group or conference, their name at the time, and the message. */
    data class Received(
        val from: PublicKey?,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** Any device's "please send this", with our name at the time. */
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

    /**
     * Sender's name, Tox file ID, file name, size, whether it's incoming, and
     * (from a device) the blob it asks the home to send.
     */
    data class File(
        val sender: String,
        val fileId: Bytes?,
        val name: String,
        val size: ULong,
        val incoming: Boolean,
        val blob: BlobId?,
    ) : Content()

    /** Whether it went OK, and the home's blob. */
    data class FileEnded(
        val file: EventId,
        val ok: Boolean,
        val blob: BlobId?,
    ) : Content()

    /** A device accepts or declines. */
    data class FileAnswered(
        val file: EventId,
        val accepted: Boolean,
    ) : Content()

    /** Sender's name, incoming, video. */
    data class CallStarted(
        val sender: String,
        val incoming: Boolean,
        val video: Boolean,
    ) : Content()

    /**
     * Connected time in ms, if it connected, and whether it rang here and was
     * declined.
     */
    data class CallEnded(
        val call: EventId,
        val duration: ULong?,
        val declined: Boolean,
    ) : Content()

    /** Private group message: sender, their name at the time, and the message. */
    data class ReceivedPrivately(
        val from: PublicKey,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** "Please send this privately", with our name at the time. */
    data class SendPrivately(
        val to: PublicKey,
        val sender: String,
        val message: Bytes,
        val kind: MessageKind,
    ) : Content()

    /** Who joined the chat, and as what name. */
    data class PeerJoined(
        val peer: PublicKey,
        val name: String,
    ) : Content()

    /** Who left, and what they were last called. */
    data class PeerLeft(
        val peer: PublicKey,
        val name: String,
    ) : Content()

    /** Their old name and new one. */
    data class PeerRenamed(
        val peer: PublicKey,
        val old: String,
        val name: String,
    ) : Content()

    /**
     * Who set a group's topic (by key where the home knows it, and name), and
     * the topic.
     */
    data class TopicSet(
        val by: PublicKey?,
        val name: String,
        val topic: String,
    ) : Content()

    /** The same for the chat's name: a conference's title or a group's name. */
    data class TitleSet(
        val by: PublicKey?,
        val name: String,
        val title: String,
    ) : Content()

    /** Who gave whom (each as in [TopicSet]) a role, or kicked them where there's none. */
    data class Moderated(
        val by: PublicKey?,
        val name: String,
        val peer: PublicKey?,
        val peerName: String,
        val role: Role?,
    ) : Content()

    /** An event from a device that the home took but can't carry out. The text says why. */
    data class Refused(
        val event: EventId,
        val reason: String,
    ) : Content()

    /** With the friend request message and nospam. */
    data class WantFriend(
        val pk: PublicKey,
        val requestMessage: String?,
        val nospam: UInt?,
    ) : Content()

    data class UnwantFriend(
        val pk: PublicKey,
    ) : Content()

    /** With the event's rank. */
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

    /**
     * Friend, chat kind, name (empty for conferences), and the data Tox joins
     * it with.
     */
    data class ChatInvite(
        val from: PublicKey,
        val kind: ChatKind,
        val name: String,
        val invite: Bytes,
    ) : Content()

    /** Join or decline, with the group's password. */
    data class AnswerInvite(
        val invite: EventId,
        val join: Boolean,
        val password: String?,
    ) : Content()

    /**
     * The chat joined, or null if Tox refused, and whether it was a missing or
     * wrong password.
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

    /** With its name. */
    data class Device(
        val pk: PublicKey,
        val name: String,
    ) : Content()

    data class DeviceGone(
        val pk: PublicKey,
    ) : Content()

    /** Asks the home to found a group (with its privacy) or conference. */
    data class NewChat(
        val kind: ChatKind,
        val name: String,
        val privacy: Privacy,
    ) : Content()

    /** Asks the home to join a public group by chat ID and password. */
    data class JoinChat(
        val chatId: Bytes,
        val password: String?,
    ) : Content()

    data class InviteToChat(
        val chat: ChatId,
        val friend: PublicKey,
    ) : Content()

    /** Result of a [NewChat] or [JoinChat]: the chat, or null if Tox refused. */
    data class ChatJoined(
        val intent: EventId,
        val chat: ChatId?,
    ) : Content()

    /** From a newer version: stored and passed on, not understood. */
    data class Unknown(
        val unknownTag: ULong,
    ) : Content()

    val tag: ULong
        get() =
            when (this) {
                is Received -> 0u
                is Send -> 1u
                is Sent -> 2u
                is Delivered -> 3u
                is Notice -> 4u
                is File -> 5u
                is FileEnded -> 6u
                is FileAnswered -> 7u
                is CallStarted -> 8u
                is CallEnded -> 9u
                is ReceivedPrivately -> 10u
                is SendPrivately -> 11u
                is PeerJoined -> 12u
                is PeerLeft -> 13u
                is PeerRenamed -> 14u
                is TopicSet -> 15u
                is TitleSet -> 16u
                is Moderated -> 17u
                is Refused -> 18u
                is WantFriend -> 64u
                is UnwantFriend -> 65u
                is ReadUpTo -> 66u
                is FriendRequest -> 67u
                is MergeChat -> 68u
                is RelayBot -> 69u
                is Fact -> 70u
                is Wish -> 71u
                is ChatInvite -> 72u
                is AnswerInvite -> 73u
                is InviteJoined -> 74u
                is SettingContent -> 75u
                is ClearSetting -> 76u
                is Device -> 77u
                is DeviceGone -> 78u
                is NewChat -> 79u
                is JoinChat -> 80u
                is InviteToChat -> 81u
                is ChatJoined -> 82u
                is Unknown -> unknownTag
            }

    /**
     * Get the event a mark is about. Marks say that a message was sent or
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

    /** `[tag, [fields]]`, or `[tag, field]` for one with a single field. */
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

        /** The fields of a structure, in the one field after the tag. */
        private fun <T> Fields.struct(read: Fields.() -> T): T = field { fields(read) }

        fun read(r: Reader): Content =
            r.variant({ tag ->
                when (tag) {
                    0uL -> {
                        struct { Received(optional { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    1uL -> {
                        struct { Send(field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    2uL -> {
                        Sent(field { eventId() })
                    }

                    3uL -> {
                        Delivered(field { eventId() })
                    }

                    4uL -> {
                        Notice(field { str() })
                    }

                    5uL -> {
                        struct {
                            File(field { str() }, optional { key() }, field { str() }, field { uint() }, field { bool() }, blob())
                        }
                    }

                    6uL -> {
                        struct { FileEnded(field { eventId() }, field { bool() }, blob()) }
                    }

                    7uL -> {
                        struct { FileAnswered(field { eventId() }, field { bool() }) }
                    }

                    8uL -> {
                        struct { CallStarted(field { str() }, field { bool() }, field { bool() }) }
                    }

                    9uL -> {
                        struct { CallEnded(field { eventId() }, optional { uint() }, laterFlag()) }
                    }

                    10uL -> {
                        struct { ReceivedPrivately(field { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    11uL -> {
                        struct { SendPrivately(field { publicKey() }, field { str() }, field { bin() }, field { messageKind() }) }
                    }

                    12uL -> {
                        struct { PeerJoined(field { publicKey() }, field { str() }) }
                    }

                    13uL -> {
                        struct { PeerLeft(field { publicKey() }, field { str() }) }
                    }

                    14uL -> {
                        struct { PeerRenamed(field { publicKey() }, field { str() }, field { str() }) }
                    }

                    15uL -> {
                        struct { TopicSet(optional { publicKey() }, field { str() }, field { str() }) }
                    }

                    16uL -> {
                        struct { TitleSet(optional { publicKey() }, field { str() }, field { str() }) }
                    }

                    // An unknown role makes it unknown content.
                    17uL -> {
                        struct {
                            val by = optional { publicKey() }
                            val name = field { str() }
                            val peer = optional { publicKey() }
                            val peerName = field { str() }
                            val role = optional { Known(readEnum(Role.entries)) }
                            if (role != null && role.value == null) null else Moderated(by, name, peer, peerName, role?.value)
                        }
                    }

                    18uL -> {
                        struct { Refused(field { eventId() }, field { str() }) }
                    }

                    64uL -> {
                        struct { WantFriend(field { publicKey() }, optional { str() }, optional { word32() }) }
                    }

                    65uL -> {
                        UnwantFriend(field { publicKey() })
                    }

                    66uL -> {
                        struct { ReadUpTo(GraphId(field { key() }), field { eventId() }, field { uint() }) }
                    }

                    67uL -> {
                        struct { FriendRequest(field { publicKey() }, field { str() }) }
                    }

                    68uL -> {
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

                    69uL -> {
                        struct { RelayBot(field { ChatId.read(this) }, field { publicKey() }, field { bool() }) }
                    }

                    70uL -> {
                        struct { Fact(field { Subject.read(this) }, field { Value.read(this) }) }
                    }

                    71uL -> {
                        struct { Wish(field { Subject.read(this) }, field { Value.read(this) }) }
                    }

                    // So does an unknown chat kind.
                    72uL -> {
                        struct {
                            val from = field { publicKey() }
                            val kind = field { uint() }
                            val name = field { str() }
                            val invite = field { bin() }
                            chatKind(kind)?.let { ChatInvite(from, it, name, invite) }
                        }
                    }

                    73uL -> {
                        struct { AnswerInvite(field { eventId() }, field { bool() }, optional { str() }) }
                    }

                    74uL -> {
                        struct { InviteJoined(field { eventId() }, optional { ChatId.read(this) }, laterFlag()) }
                    }

                    75uL -> {
                        struct { SettingContent(field { Scope.read(this) }, field { Kept.read(this) }) }
                    }

                    76uL -> {
                        struct { ClearSetting(field { Scope.read(this) }, field { word32() }) }
                    }

                    77uL -> {
                        struct { Device(field { publicKey() }, field { str() }) }
                    }

                    78uL -> {
                        DeviceGone(field { publicKey() })
                    }

                    // So does an unknown kind or privacy.
                    79uL -> {
                        struct {
                            val kind = chatKind(field { uint() })
                            val name = field { str() }
                            val privacy = field { uint() }.let { if (it < 2uL) Privacy.entries[it.toInt()] else null }
                            if (kind == null || privacy == null) null else NewChat(kind, name, privacy)
                        }
                    }

                    80uL -> {
                        struct { JoinChat(field { key() }, optional { str() }) }
                    }

                    81uL -> {
                        struct { InviteToChat(field { ChatId.read(this) }, field { publicKey() }) }
                    }

                    82uL -> {
                        struct { ChatJoined(field { eventId() }, optional { ChatId.read(this) }) }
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
    /** Milliseconds since the Unix epoch, on the author's clock. */
    val time: Long,
    val content: Content,
) {
    /** `[version, event]`. Its hash is the event's ID. */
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

        /** Nothing may follow: the ID is the hash of these bytes. */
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
