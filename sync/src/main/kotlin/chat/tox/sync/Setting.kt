package chat.tox.sync

// Account and conversation settings. These are the same on all devices of an account.

/** The scope of a setting. The account sorts first, then conversations, then unknown scopes. */
sealed class Scope : Comparable<Scope> {
    data object Account : Scope()

    data class Conversation(
        val graph: GraphId,
    ) : Scope()

    /** A scope from a newer version. We don't apply it to anything. */
    data class Unknown(
        val tag: ULong,
    ) : Scope()

    private val order: Int
        get() =
            when (this) {
                Account -> 0
                is Conversation -> 1
                is Unknown -> 2
            }

    override fun compareTo(other: Scope): Int {
        if (order != other.order) return order.compareTo(other.order)
        return when (this) {
            Account -> 0
            is Conversation -> graph.compareTo((other as Conversation).graph)
            is Unknown -> tag.compareTo((other as Unknown).tag)
        }
    }

    /** Encode into a bare account tag or `[tag, graph]` for conversations. */
    fun encode(): Bytes =
        when (this) {
            Account -> MsgPack.uint(0)
            is Conversation -> MsgPack.array(MsgPack.uint(1), MsgPack.bin(graph.bytes))
            is Unknown -> error("Unknown scopes are not written")
        }

    companion object {
        fun read(r: Reader): Scope =
            r.variant({ tag -> if (tag == 1uL) Conversation(GraphId(field { key() })) else null }, { tag ->
                if (tag == 0uL) Account else Unknown(tag)
            })
    }
}

enum class PictureEncoding { ORIGINAL, QOI }

sealed class Setting {
    /**
     * No notifications until [until] (ms since the epoch), or forever if null.
     * If [mentions] is set, messages that mention the account still notify.
     */
    data class Mute(
        val until: ULong?,
        val mentions: Boolean,
    ) : Setting()

    data class PictureFormat(
        val format: PictureEncoding,
    ) : Setting()

    /** A setting of an unknown kind, or one that doesn't decode. We pass these on unchanged but don't act on them. */
    data class Unknown(
        val unknownKind: ULong,
    ) : Setting()

    val kind: ULong
        get() =
            when (this) {
                is Mute -> 0u
                is PictureFormat -> 1u
                is Unknown -> unknownKind
            }

    internal fun fields(): Bytes =
        when (this) {
            is Mute -> MsgPack.array(MsgPack.opt(until?.let { MsgPack.uint(it) }), MsgPack.bool(mentions))
            is PictureFormat -> MsgPack.array(MsgPack.uint(format.ordinal.toLong()))
            is Unknown -> error("Unknown settings are not written")
        }

    companion object {
        /** The maximum encoded length of a setting. It's small because every device keeps all settings. */
        const val MAX_SETTING: Int = 1024

        /** The furthest time from the epoch in ms, either way. This is as far as ECMAScript and Dart dates go. */
        const val MAX_TIME: Long = 8640000000000000

        internal fun known(
            f: Fields,
            kind: ULong,
        ): Setting? =
            when (kind) {
                0uL -> {
                    val until = f.optional { uint() }
                    val mentions = f.field { bool() }
                    if (until != null && until > MAX_TIME.toULong()) f.fail("Not a time")
                    Mute(until, mentions)
                }

                // We send pictures as they are if the format is unknown.
                1uL -> {
                    PictureFormat(if (f.field { uint() } == 1uL) PictureEncoding.QOI else PictureEncoding.ORIGINAL)
                }

                else -> {
                    null
                }
            }
    }
}

/**
 * A setting with the [bytes] we read it from. We write the bytes back unchanged,
 * which keeps any fields we don't know. Equality ignores the bytes.
 */
class Kept(
    val value: Setting,
    val bytes: Bytes? = null,
) {
    /**
     * Encode as `[kind, [fields]]`. The fields are an array even if there's only
     * one, so that every kind can gain fields later. If we have the original
     * bytes, we write those.
     */
    fun encode(): Bytes = bytes ?: MsgPack.array(MsgPack.uint(value.kind), value.fields())

    /** Replace the setting. If the kind is the same, we keep the unknown fields at the end. */
    fun with(s: Setting): Kept {
        val fields = s.fields()
        val previous = bytes
        val carried =
            previous
                ?.let { MsgPack.decodeExact(it) { tuple { field { uint() } to field { raw() } } }.getOrNull() }
                ?.takeIf { (kind, _) -> kind == s.kind }
                ?.let { (_, oldFields) -> MsgPack.carry(oldFields, fields).getOrNull() }
                ?: fields
        return Kept(s, MsgPack.array(MsgPack.uint(s.kind), carried))
    }

    override fun equals(other: Any?): Boolean = other is Kept && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "Kept($value)"

    companion object {
        fun read(r: Reader): Kept {
            val bytes = r.raw()
            val value =
                MsgPack
                    .decodeExact(bytes) { lenient({ kind -> Setting.known(this, kind) }, { Setting.Unknown(it) }) }
                    .getOrElse { r.fail(it.message ?: "Not a setting") }
            return Kept(value, bytes)
        }
    }
}
