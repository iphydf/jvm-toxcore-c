package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.MsgPack

/**
 * Group history (HS2, spec_ngc_hs2.md): a peer asks for the messages of a time
 * range with an FT1 REQUEST, and gets them back as a file transfer of a
 * MessagePack chatlog, newest first.
 */
object History {
    /** Seconds since the Unix epoch, the newest first. */
    data class Range(
        val newest: ULong,
        val oldest: ULong,
    ) {
        /** The ID of the REQUEST and of the transfer that answers it. */
        fun encode(): Bytes = Bytes.of(ByteArray(16) { i -> ((if (i < 8) newest else oldest).toLong() ushr (8 * (i % 8))).toByte() })
    }

    data class Entry(
        /** Deciseconds since the Unix epoch. */
        val time: ULong,
        /** The sender's key in the group. */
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

    /** What totato asks each peer for. */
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
                // Keys in the order nlohmann writes them.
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

    /** Entries that don't read are left out, as totato does. */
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
