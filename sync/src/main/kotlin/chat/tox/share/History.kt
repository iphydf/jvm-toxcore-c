package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.MsgPack

/**
 * Group history (HS2, `spec_ngc_hs2.md`). A peer asks for the messages in a
 * time range with an FT1 REQUEST. The answer is a file transfer of a
 * MessagePack chatlog, newest first.
 */
object History {
    /** A time range in seconds since the Unix epoch. */
    data class Range(
        val newest: ULong,
        val oldest: ULong,
    ) {
        /** Encode [Range] as a REQUEST ID. The response transfer uses this ID. */
        fun encode(): Bytes = Bytes.of(ByteArray(16) { i -> ((if (i < 8) newest else oldest).toLong() ushr (8 * (i % 8))).toByte() })
    }

    data class Entry(
        /** Deciseconds since the Unix epoch. */
        val time: ULong,
        /** Sender key in this group. */
        val peer: Bytes,
        val messageId: UInt,
        val body: Body,
    )

    sealed class Body {
        data class Text(
            val action: Boolean,
            val text: String,
        ) : Body()

        /** A file shared with FT1_MESSAGE. */
        data class Shared(
            val kind: FileKind,
            val id: Bytes,
        ) : Body()
    }

    /** Get the last two days. We ask each peer for this range. */
    fun lastTwoDays(now: ULong): Range = Range(now, now - 48u * 60u * 60u)

    fun decodeRange(bytes: Bytes): Range? {
        if (bytes.size != 16) return null

        fun le(from: Int): ULong {
            var n = 0L
            for (i in 7 downTo 0) n = (n shl 8) or (bytes[from + i].toLong() and 0xff)
            return n.toULong()
        }
        return Range(le(0), le(8)).takeIf { it.oldest < it.newest }
    }

    fun encodeLog(entries: List<Entry>): Bytes =
        MsgPack.array(
            entries.map { e ->
                val mid = MsgPack.uint(e.messageId.toULong())
                // Write keys in alphabetical order to match other clients.
                MsgPack.obj(
                    when (val b = e.body) {
                        is Body.Text -> {
                            listOfNotNull(
                                if (b.action) "action" to MsgPack.bool(true) else null,
                                "mid" to mid,
                                "ppk" to MsgPack.bin(e.peer),
                                "text" to MsgPack.str(b.text),
                                "ts" to MsgPack.uint(e.time),
                            )
                        }

                        is Body.Shared -> {
                            listOf(
                                "fid" to MsgPack.bin(b.id),
                                "fkind" to MsgPack.uint(b.kind.kind.toULong()),
                                "mid" to mid,
                                "ppk" to MsgPack.bin(e.peer),
                                "ts" to MsgPack.uint(e.time),
                            )
                        }
                    },
                )
            },
        )

    /** Decode a chatlog, leaving out entries that don't decode. Other clients do the same. */
    fun decodeLog(bytes: Bytes): List<Entry>? =
        MsgPack
            .decodeExact(bytes) { list { raw() } }
            .getOrNull()
            ?.mapNotNull { MsgPack.decodeExact(it) { entry() }.getOrNull() }

    private fun chat.tox.sync.Reader.entry(): Entry {
        val pairs = List(mapLength()) { str() to raw() }

        fun <T> get(
            key: String,
            read: chat.tox.sync.Reader.() -> T,
        ): T {
            val bytes = pairs.firstOrNull { it.first == key }?.second ?: fail("No $key")
            return MsgPack.decodeExact(bytes, read).getOrElse { fail(it.message ?: "Not $key") }
        }

        fun has(key: String) = pairs.any { it.first == key }
        val t = get("ts") { uint() }
        val p = get("ppk") { bin() }
        val m = get("mid") { uint() }
        if (m > UInt.MAX_VALUE) fail("Message ID out of range")
        val body =
            if (has("text")) {
                Body.Text(if (has("action")) get("action") { bool() } else false, get("text") { str() })
            } else {
                Body.Shared(FileKind(get("fkind") { uint() }.toUInt()), get("fid") { bin() })
            }
        return Entry(t, p, m.toUInt(), body)
    }
}
