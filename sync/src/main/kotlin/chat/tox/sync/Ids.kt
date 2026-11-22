package chat.tox.sync

// All IDs here are 32 bytes.

/** The key of an account, friend, device or peer. */
@JvmInline
value class PublicKey(
    val bytes: Bytes,
) : Comparable<PublicKey> {
    override fun compareTo(other: PublicKey): Int = bytes.compareTo(other.bytes)

    override fun toString(): String = bytes.hex()
}

/** SHA-256 hash of exact event bytes. */
@JvmInline
value class EventId(
    val bytes: Bytes,
) : Comparable<EventId> {
    override fun compareTo(other: EventId): Int = bytes.compareTo(other.bytes)

    override fun toString(): String = bytes.hex()

    companion object {
        fun of(event: Bytes): EventId = EventId(sha256(event))
    }
}

@JvmInline
value class GraphId(
    val bytes: Bytes,
) : Comparable<GraphId> {
    override fun compareTo(other: GraphId): Int = bytes.compareTo(other.bytes)

    override fun toString(): String = bytes.hex()

    companion object {
        private fun of(vararg parts: Bytes): GraphId = GraphId(sha256(Bytes.concat(parts.asList())))

        fun account(account: PublicKey): GraphId = of(Bytes.ofUtf8("account"), account.bytes)

        fun friend(
            account: PublicKey,
            friend: PublicKey,
        ): GraphId = of(Bytes.ofUtf8("friend"), account.bytes, friend.bytes)

        fun chat(chat: ChatId): GraphId =
            when (chat) {
                is ChatId.Group -> of(Bytes.ofUtf8("group"), chat.id)
                is ChatId.Conference -> of(Bytes.ofUtf8("conference"), chat.id)
            }
    }
}

/** SHA-256 hash of file bytes. */
@JvmInline
value class BlobId(
    val bytes: Bytes,
) : Comparable<BlobId> {
    override fun compareTo(other: BlobId): Int = bytes.compareTo(other.bytes)

    override fun toString(): String = bytes.hex()

    companion object {
        fun of(file: Bytes): BlobId = BlobId(sha256(file))
    }
}

/**
 * Order groups before conferences. Compare matching chat kinds using ID bytes.
 */
sealed class ChatId : Comparable<ChatId> {
    abstract val id: Bytes

    data class Group(
        override val id: Bytes,
    ) : ChatId()

    data class Conference(
        override val id: Bytes,
    ) : ChatId()

    private val kind: Int get() = if (this is Group) 0 else 1

    override fun compareTo(other: ChatId): Int = compareValuesBy(this, other, { it.kind }, { it.id })

    /** Encode as `[kind, id]`: 0 for groups, 1 for conferences. */
    fun encode(): Bytes = MsgPack.array(MsgPack.uint(kind.toLong()), MsgPack.bin(id))

    companion object {
        fun read(r: Reader): ChatId =
            r.variant({ tag ->
                when (tag) {
                    0uL -> Group(field { key() })
                    1uL -> Conference(field { key() })
                    else -> null
                }
            }, { fail("Unknown chat kind") })
    }
}
