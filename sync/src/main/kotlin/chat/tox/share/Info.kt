package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.sha1
import java.io.ByteArrayOutputStream

/**
 * What a file shared in the SHA1 swarm is: its name, size and the SHA1 of each
 * chunk, laid out as ft1_sha1_info.cpp does. Its own SHA1 is the file's ID.
 */
data class Info(
    val name: Bytes,
    val size: ULong,
    val chunkSize: UInt,
    /**
     * The chunks' SHA1s back to back, as sent. A peer can send up to
     * [Swarm.MAX_INFO] of them, so they stay in one string.
     */
    val hashes: Bytes,
) {
    /** The file's ID. */
    val hash: Bytes get() = sha1(encode())

    val chunkCount: Int get() = hashes.size / 20

    /** The name takes 256 bytes: cut, or padded with zeros. */
    fun encode(): Bytes {
        val out = ByteArrayOutputStream()
        val padded = ByteArray(256)
        name.toByteArray().copyInto(padded, endIndex = minOf(256, name.size))
        out.write(padded)
        for (i in 0 until 8) out.write((size.toLong() ushr (8 * i)).toInt() and 0xff)
        for (i in 0 until 4) out.write((chunkSize.toLong() ushr (8 * i)).toInt() and 0xff)
        out.write(hashes.toByteArray())
        return Bytes.of(out.toByteArray())
    }

    /** The last chunk is what's left. */
    fun chunkLength(n: Int): Int = if (n + 1 == chunkCount) (size - n.toULong() * chunkSize.toULong()).toInt() else chunkSize.toInt()

    fun chunkHash(n: Int): Bytes? = if (n in 0 until chunkCount) hashes.slice(20 * n, 20 * n + 20) else null

    val chunks: List<Bytes> get() = (0 until chunkCount).map { hashes.slice(20 * it, 20 * it + 20) }

    companion object {
        /** Null unless the chunks cover the size exactly, so that every chunk's length is known. */
        fun decode(bytes: Bytes): Info? {
            if (bytes.size < 268 || (bytes.size - 268) % 20 != 0) return null

            fun le(
                from: Int,
                width: Int,
            ): Long {
                var n = 0L
                for (i in width - 1 downTo 0) n = (n shl 8) or (bytes[from + i].toLong() and 0xff)
                return n
            }
            val rawName = bytes.slice(0, 256)
            val end = (0 until 256).firstOrNull { rawName[it].toInt() == 0 } ?: 256
            val i = Info(rawName.slice(0, end), le(256, 8).toULong(), le(264, 4).toUInt(), bytes.slice(268, bytes.size))
            val chunk = i.chunkSize.toULong()
            if (chunk == 0uL || i.size == 0uL) return null
            if (i.chunkCount.toULong() != (i.size - 1u) / chunk + 1u) return null
            return i
        }

        /**
         * 32 KiB up to 512 KiB, 4 MiB from 2 GiB, and between them the power of
         * two above a straight line, as ngcft1 picks it.
         */
        fun chunkSizeFor(fileSize: ULong): UInt {
            val low = 512uL * 1024u
            val high = 2uL * 1024u * 1024u * 1024u
            if (fileSize <= low) return 32u * 1024u
            if (fileSize >= high) return 4u * 1024u * 1024u
            val t = (fileSize - low).toDouble() / high.toDouble()
            val x = Math.floor((1 - t) * 32 * 1024 + t * 4 * 1024 * 1024).toLong()
            return (1L shl (64 - java.lang.Long.numberOfLeadingZeros(x - 1))).toUInt()
        }
    }
}
