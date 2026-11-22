package chat.tox.sync

import java.security.MessageDigest

/**
 * An immutable byte array that can be a map or set key. Equality is by value,
 * and ordering is by unsigned bytes.
 */
class Bytes private constructor(
    private val bytes: ByteArray,
) : Comparable<Bytes> {
    val size: Int get() = bytes.size

    operator fun get(i: Int): Byte = bytes[i]

    /** Get a copy. */
    fun toByteArray(): ByteArray = bytes.copyOf()

    fun slice(
        from: Int,
        to: Int,
    ): Bytes = Bytes(bytes.copyOfRange(from, to))

    operator fun plus(other: Bytes): Bytes = Bytes(bytes + other.bytes)

    fun hex(): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun writeTo(out: java.io.ByteArrayOutputStream) = out.write(bytes)

    /** Get the array without copying. The caller must not change it. */
    internal fun array(): ByteArray = bytes

    override fun equals(other: Any?): Boolean = other is Bytes && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun compareTo(other: Bytes): Int = java.util.Arrays.compareUnsigned(bytes, other.bytes)

    override fun toString(): String = hex()

    companion object {
        val EMPTY = Bytes(ByteArray(0))

        /** Copy [bytes]. */
        fun of(bytes: ByteArray): Bytes = Bytes(bytes.copyOf())

        fun of(vararg bytes: Int): Bytes = Bytes(ByteArray(bytes.size) { bytes[it].toByte() })

        fun repeat(
            byte: Int,
            count: Int,
        ): Bytes = Bytes(ByteArray(count) { byte.toByte() })

        /** Wrap [bytes] without copying. The caller must not change the array afterwards. */
        internal fun wrap(bytes: ByteArray): Bytes = Bytes(bytes)

        fun ofUtf8(text: String): Bytes = Bytes(text.toByteArray(Charsets.UTF_8))

        /** Parse hex in either case. Return null if it isn't hex. */
        fun fromHex(hex: String): Bytes? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val high = Character.digit(hex[2 * i], 16)
                val low = Character.digit(hex[2 * i + 1], 16)
                if (high < 0 || low < 0) return null
                out[i] = (high shl 4 or low).toByte()
            }
            return Bytes(out)
        }

        fun concat(parts: List<Bytes>): Bytes {
            val out = java.io.ByteArrayOutputStream()
            parts.forEach { it.writeTo(out) }
            return Bytes(out.toByteArray())
        }
    }
}

fun sha256(bytes: Bytes): Bytes = Bytes.wrap(MessageDigest.getInstance("SHA-256").digest(bytes.array()))

fun sha1(bytes: Bytes): Bytes = Bytes.wrap(MessageDigest.getInstance("SHA-1").digest(bytes.array()))
