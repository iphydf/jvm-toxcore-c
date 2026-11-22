package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.sha1
import java.io.ByteArrayOutputStream

/**
 * The info of a file in the SHA1 swarm. The SHA1 of the encoded info is the ID
 * of the file.
 */
data class Info(
    val name: Bytes,
    val size: ULong,
    val chunkSize: UInt,
    /**
     * The SHA1 of each chunk, back to back. An info can be up to
     * [Swarm.MAX_INFO] bytes. We keep the hashes in one [Bytes] rather than
     * millions of small arrays.
     */
    val hashes: Bytes,
) {
    /** SHA1 file ID. */
    val hash: Bytes get() = sha1(encode())

    val chunkCount: Int get() = hashes.size / 20

    /** Encode the info. The name takes 256 bytes, cut or padded with zeros. */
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

    /** Get the length of chunk [n]. The last chunk is what's left. */
    fun chunkLength(n: Int): Int = if (n + 1 == chunkCount) (size - n.toULong() * chunkSize.toULong()).toInt() else chunkSize.toInt()

    fun chunkHash(n: Int): Bytes? = if (n in 0 until chunkCount) hashes.slice(20 * n, 20 * n + 20) else null

    val chunks: List<Bytes> get() = (0 until chunkCount).map { hashes.slice(20 * it, 20 * it + 20) }

    companion object {
        /**
         * Decode an info. Return null unless the chunks cover the size exactly.
         * This way we know the length of every chunk.
         */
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
         * Pick the chunk size for a file. Files up to 512 KiB get 32 KiB chunks,
         * and files from 2 GiB get 4 MiB. In between, we interpolate linearly
         * and round up to a power of two. This matches NGCFT1.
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
