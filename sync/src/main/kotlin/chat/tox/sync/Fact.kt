package chat.tox.sync

import java.util.TreeMap

// What Tox says about the account, friends, chats and their members, as
// values of subjects. A wish is a fact a device wants to be true.

/** In this order: the account, friends, chats, then members of chats. */
sealed class Subject : Comparable<Subject> {
    data object Account : Subject()

    data class Friend(
        val pk: PublicKey,
    ) : Subject()

    data class Chat(
        val chat: ChatId,
    ) : Subject()

    /** Member of a chat. */
    data class Peer(
        val chat: ChatId,
        val pk: PublicKey,
    ) : Subject()

    private val tag: Int
        get() =
            when (this) {
                Account -> 0
                is Friend -> 1
                is Chat -> 2
                is Peer -> 3
            }

    override fun compareTo(other: Subject): Int {
        if (tag != other.tag) return tag.compareTo(other.tag)
        return when (this) {
            Account -> 0
            is Friend -> pk.compareTo((other as Friend).pk)
            is Chat -> chat.compareTo((other as Chat).chat)
            is Peer -> compareValuesBy(this, other as Peer, { it.chat }, { it.pk })
        }
    }

    /** The account is a bare tag, other subjects are `[tag, payload]`. */
    fun encode(): Bytes =
        when (this) {
            Account -> MsgPack.uint(0)
            is Friend -> MsgPack.array(MsgPack.uint(1), MsgPack.bin(pk.bytes))
            is Chat -> MsgPack.array(MsgPack.uint(2), chat.encode())
            is Peer -> MsgPack.array(MsgPack.uint(3), MsgPack.array(chat.encode(), MsgPack.bin(pk.bytes)))
        }

    companion object {
        fun read(r: Reader): Subject =
            r.variant({ tag ->
                when (tag) {
                    1uL -> Friend(PublicKey(field { key() }))
                    2uL -> Chat(field { ChatId.read(this) })
                    3uL -> field { fields { Peer(field { ChatId.read(this) }, PublicKey(field { key() })) } }
                    else -> null
                }
            }, { tag -> if (tag == 0uL) Account else fail("Unknown subject") })
    }
}

// Enums of Tox. Each value is sent as its position in the list.

enum class UserStatus { ONLINE, AWAY, BUSY }

enum class Connection { NONE, TCP, UDP }

enum class Role { FOUNDER, MODERATOR, USER, OBSERVER }

enum class Privacy { PUBLIC, PRIVATE }

enum class VoiceState { EVERYONE, MODERATORS, FOUNDER }

/** A call's state, as the home has it. */
sealed class CallState {
    data object None : CallState()

    /** At the home, for a device to answer, with video or not. */
    data class Ringing(
        val video: Boolean,
    ) : CallState()

    /** Going on through one of the account's devices. */
    data object Answered : CallState()
}

/** A subject has at most 1 value of each [kind] (its tag on the wire). */
sealed class Value {
    data class Name(
        val name: String,
    ) : Value()

    data class StatusMessage(
        val message: String,
    ) : Value()

    data class Status(
        val status: UserStatus,
    ) : Value()

    data class ConnectionValue(
        val connection: Connection,
    ) : Value()

    data class Typing(
        val typing: Boolean,
    ) : Value()

    data class Topic(
        val topic: String,
    ) : Value()

    data class RoleValue(
        val role: Role,
    ) : Value()

    data class PrivacyValue(
        val privacy: Privacy,
    ) : Value()

    data class PeerLimit(
        val limit: UInt,
    ) : Value()

    /** Empty for none. */
    data class Password(
        val password: String,
    ) : Value()

    data class TopicLock(
        val locked: Boolean,
    ) : Value()

    data class VoiceStateValue(
        val state: VoiceState,
    ) : Value()

    data class Joined(
        val joined: Boolean,
    ) : Value()

    /** Our name in a chat, if it has its own. */
    data class SelfName(
        val name: String,
    ) : Value()

    data class Present(
        val present: Boolean,
    ) : Value()

    data class Address(
        val address: Bytes,
    ) : Value()

    data class Call(
        val state: CallState,
    ) : Value()

    /** The home connects devices to the account's calls. */
    data class CallRelay(
        val relays: Boolean,
    ) : Value()

    /** Our key in a group (each group has its own). */
    data class SelfKey(
        val pk: PublicKey,
    ) : Value()

    data class Avatar(
        val blob: BlobId?,
    ) : Value()

    /** From a newer version, or with an unknown Tox value. */
    data class Unknown(
        val unknownKind: ULong,
    ) : Value()

    val kind: ULong
        get() =
            when (this) {
                is Name -> 0u
                is StatusMessage -> 1u
                is Status -> 2u
                is ConnectionValue -> 3u
                is Typing -> 4u
                is Topic -> 5u
                is RoleValue -> 6u
                is PrivacyValue -> 7u
                is PeerLimit -> 8u
                is Password -> 9u
                is TopicLock -> 10u
                is VoiceStateValue -> 11u
                is Joined -> 12u
                is SelfName -> 13u
                is Present -> 14u
                is Address -> 15u
                is Call -> 16u
                is CallRelay -> 17u
                is SelfKey -> 18u
                is Avatar -> 19u
                is Unknown -> unknownKind
            }

    /**
     * `[kind, value]`. We never write unknown values (stores keep the bytes
     * they received).
     */
    fun encode(): Bytes {
        val payload =
            when (this) {
                is Name -> {
                    MsgPack.str(name)
                }

                is StatusMessage -> {
                    MsgPack.str(message)
                }

                is Status -> {
                    enum(status)
                }

                is ConnectionValue -> {
                    enum(connection)
                }

                is Typing -> {
                    MsgPack.bool(typing)
                }

                is Topic -> {
                    MsgPack.str(topic)
                }

                is RoleValue -> {
                    enum(role)
                }

                is PrivacyValue -> {
                    enum(privacy)
                }

                is PeerLimit -> {
                    MsgPack.uint(limit.toULong())
                }

                is Password -> {
                    MsgPack.str(password)
                }

                is TopicLock -> {
                    MsgPack.bool(locked)
                }

                is VoiceStateValue -> {
                    enum(state)
                }

                is Joined -> {
                    MsgPack.bool(joined)
                }

                is SelfName -> {
                    MsgPack.str(name)
                }

                is Present -> {
                    MsgPack.bool(present)
                }

                is Address -> {
                    MsgPack.bin(address)
                }

                is Call -> {
                    when (state) {
                        CallState.None -> MsgPack.uint(0)
                        is CallState.Ringing -> MsgPack.array(MsgPack.uint(1), MsgPack.bool(state.video))
                        CallState.Answered -> MsgPack.uint(2)
                    }
                }

                is CallRelay -> {
                    MsgPack.bool(relays)
                }

                is SelfKey -> {
                    MsgPack.bin(pk.bytes)
                }

                is Avatar -> {
                    MsgPack.opt(blob?.let { MsgPack.bin(it.bytes) })
                }

                is Unknown -> {
                    error("Unknown values are not written")
                }
            }
        return MsgPack.array(MsgPack.uint(kind), payload)
    }

    companion object {
        fun read(r: Reader): Value =
            r.variant({ kind ->
                when (kind) {
                    0uL -> {
                        Name(field { str() })
                    }

                    1uL -> {
                        StatusMessage(field { str() })
                    }

                    2uL -> {
                        toxValue(UserStatus.entries)?.let(::Status) ?: Unknown(kind)
                    }

                    3uL -> {
                        toxValue(Connection.entries)?.let(::ConnectionValue) ?: Unknown(kind)
                    }

                    4uL -> {
                        Typing(field { bool() })
                    }

                    5uL -> {
                        Topic(field { str() })
                    }

                    6uL -> {
                        toxValue(Role.entries)?.let(::RoleValue) ?: Unknown(kind)
                    }

                    7uL -> {
                        toxValue(Privacy.entries)?.let(::PrivacyValue) ?: Unknown(kind)
                    }

                    8uL -> {
                        field { uint() }.let {
                            if (it > UInt.MAX_VALUE) fail("Peer limit out of range") else PeerLimit(it.toUInt())
                        }
                    }

                    9uL -> {
                        Password(field { str() })
                    }

                    10uL -> {
                        TopicLock(field { bool() })
                    }

                    11uL -> {
                        toxValue(VoiceState.entries)?.let(::VoiceStateValue) ?: Unknown(kind)
                    }

                    12uL -> {
                        Joined(field { bool() })
                    }

                    13uL -> {
                        SelfName(field { str() })
                    }

                    14uL -> {
                        Present(field { bool() })
                    }

                    15uL -> {
                        Address(field { bin() })
                    }

                    16uL -> {
                        field { readCall() }?.let(::Call) ?: Unknown(kind)
                    }

                    17uL -> {
                        CallRelay(field { bool() })
                    }

                    18uL -> {
                        SelfKey(PublicKey(field { key() }))
                    }

                    19uL -> {
                        Avatar(optional { BlobId(key()) })
                    }

                    else -> {
                        null
                    }
                }
            }, { Unknown(it) })

        private fun <E : Enum<E>> Fields.toxValue(values: List<E>): E? = field { readEnum(values) }

        private fun Reader.readCall(): CallState? =
            variant({ tag ->
                if (tag == 1uL) Known(CallState.Ringing(field { bool() })) else null
            }, { tag ->
                Known(
                    when (tag) {
                        0uL -> CallState.None
                        2uL -> CallState.Answered
                        else -> null
                    },
                )
            }).value
    }
}

/** Wraps a value that may itself be null, where null means "not known". */
internal data class Known<T>(
    val value: T,
)

/** One of Tox's enums. */
fun enum(e: Enum<*>): Bytes = MsgPack.uint(e.ordinal.toLong())

/** Null for values we don't know (like one a newer version gave a payload). */
fun <E : Enum<E>> Reader.readEnum(values: List<E>): E? =
    variant({
        skipRest()
        Known(null)
    }, { n -> Known(if (n < values.size.toULong()) values[n.toInt()] else null) }).value

/** Each subject's value of each kind. */
class Facts private constructor(
    private val facts: TreeMap<Subject, TreeMap<ULong, Value>>,
) {
    constructor() : this(TreeMap())

    fun copy(): Facts = Facts(TreeMap(facts.mapValues { TreeMap(it.value) }))

    fun of(subject: Subject): List<Value> = facts[subject]?.values?.toList() ?: emptyList()

    fun all(): List<Pair<Subject, Value>> = facts.flatMap { (s, vs) -> vs.values.map { s to it } }

    fun set(
        subject: Subject,
        value: Value,
    ) {
        facts.getOrPut(subject) { TreeMap() }[value.kind] = value
    }

    /** Takes in live facts: `Present(false)` drops a subject. */
    fun update(updates: List<Pair<Subject, Value>>) {
        for ((s, v) in updates) {
            if (v == Value.Present(false)) facts.remove(s) else set(s, v)
        }
    }

    fun clear() = facts.clear()

    override fun equals(other: Any?): Boolean = other is Facts && facts == other.facts

    override fun hashCode(): Int = facts.hashCode()

    override fun toString(): String = all().toString()
}

/**
 * Facts that change rarely enough to be history are kept as events. The rest
 * are live, only sent within a session.
 */
fun isKept(
    s: Subject,
    v: Value,
): Boolean =
    when {
        s is Subject.Peer -> false
        v is Value.ConnectionValue || v is Value.Typing || v is Value.Present -> false
        v is Value.Call || v is Value.CallRelay -> false
        s is Subject.Friend && v is Value.Status -> false
        else -> true
    }

/** Whether a device may wish for it (the home can make Tox match it). */
fun isWishable(
    s: Subject,
    v: Value,
): Boolean =
    when (s) {
        Subject.Account -> {
            v is Value.Name || v is Value.StatusMessage || v is Value.Status || v is Value.Avatar
        }

        is Subject.Chat -> {
            when (s.chat) {
                is ChatId.Conference -> {
                    v is Value.Name || v == Value.Joined(false)
                }

                is ChatId.Group -> {
                    v is Value.Topic || v is Value.PrivacyValue || v is Value.PeerLimit || v is Value.Password ||
                        v is Value.TopicLock || v is Value.VoiceStateValue || v == Value.Joined(false) ||
                        v is Value.SelfName
                }
            }
        }

        is Subject.Peer -> {
            s.chat is ChatId.Group && (v is Value.RoleValue || v == Value.Present(false))
        }

        is Subject.Friend -> {
            false
        }
    }
