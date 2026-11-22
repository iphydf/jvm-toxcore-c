package chat.tox.sync

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * MessagePack encoding and decoding.
 *
 * Integers use the shortest encoding. A structure is an array of its fields.
 * An option is `[]` or `[value]`. An enum is a bare tag or `[tag, payload]`.
 *
 * Reading is strict about types and lengths. We check every length against the
 * bytes left before allocating anything.
 */
object MsgPack {
    // Writing

    private fun build(write: ByteArrayOutputStream.() -> Unit): Bytes = Bytes.wrap(ByteArrayOutputStream().apply(write).toByteArray())

    private fun ByteArrayOutputStream.big(
        n: Long,
        width: Int,
    ) {
        for (i in width - 1 downTo 0) write((n ushr (8 * i)).toInt() and 0xff)
    }

    fun uint(n: ULong): Bytes =
        build {
            when {
                n < 0x80u -> {
                    write(n.toInt())
                }

                n < 0x100u -> {
                    write(0xcc)
                    big(n.toLong(), 1)
                }

                n < 0x10000u -> {
                    write(0xcd)
                    big(n.toLong(), 2)
                }

                n < 0x100000000u -> {
                    write(0xce)
                    big(n.toLong(), 4)
                }

                else -> {
                    write(0xcf)
                    big(n.toLong(), 8)
                }
            }
        }

    fun uint(n: Long): Bytes = uint(n.toULong())

    /** Encode non-negative values the same way as [uint]. */
    fun sint(n: Long): Bytes =
        when {
            n >= 0 -> {
                uint(n.toULong())
            }

            n >= -32 -> {
                build { write(n.toInt() and 0xff) }
            }

            n >= -128 -> {
                build {
                    write(0xd0)
                    big(n, 1)
                }
            }

            n >= -32768 -> {
                build {
                    write(0xd1)
                    big(n, 2)
                }
            }

            n >= -2147483648 -> {
                build {
                    write(0xd2)
                    big(n, 4)
                }
            }

            else -> {
                build {
                    write(0xd3)
                    big(n, 8)
                }
            }
        }

    fun bool(b: Boolean): Bytes = Bytes.of(if (b) 0xc3 else 0xc2)

    fun str(t: String): Bytes {
        val bytes = t.toByteArray(Charsets.UTF_8)
        val n = bytes.size
        return build {
            when {
                n < 32 -> {
                    write(0xa0 or n)
                }

                n < 0x100 -> {
                    write(0xd9)
                    big(n.toLong(), 1)
                }

                n < 0x10000 -> {
                    write(0xda)
                    big(n.toLong(), 2)
                }

                else -> {
                    write(0xdb)
                    big(n.toLong(), 4)
                }
            }
            write(bytes)
        }
    }

    fun bin(bytes: Bytes): Bytes {
        val n = bytes.size
        return build {
            when {
                n < 0x100 -> {
                    write(0xc4)
                    big(n.toLong(), 1)
                }

                n < 0x10000 -> {
                    write(0xc5)
                    big(n.toLong(), 2)
                }

                else -> {
                    write(0xc6)
                    big(n.toLong(), 4)
                }
            }
            bytes.writeTo(this)
        }
    }

    private fun ByteArrayOutputStream.arrayHeader(n: Int) {
        when {
            n < 16 -> {
                write(0x90 or n)
            }

            n < 0x10000 -> {
                write(0xdc)
                big(n.toLong(), 2)
            }

            else -> {
                write(0xdd)
                big(n.toLong(), 4)
            }
        }
    }

    fun array(items: List<Bytes>): Bytes =
        build {
            arrayHeader(items.size)
            items.forEach { it.writeTo(this) }
        }

    fun array(vararg items: Bytes): Bytes = array(items.asList())

    /** Encode a map with string keys. Only HS2 uses these. */
    fun obj(entries: List<Pair<String, Bytes>>): Bytes =
        build {
            val n = entries.size
            when {
                n < 16 -> {
                    write(0x80 or n)
                }

                n < 0x10000 -> {
                    write(0xde)
                    big(n.toLong(), 2)
                }

                else -> {
                    write(0xdf)
                    big(n.toLong(), 4)
                }
            }
            entries.forEach { (k, v) ->
                str(k).writeTo(this)
                v.writeTo(this)
            }
        }

    /** Encode `[]` or `[value]`. */
    fun opt(value: Bytes?): Bytes = if (value == null) array() else array(value)

    // Reading

    /** Decode a single value. Trailing bytes are an error. */
    fun <T> decodeExact(
        bytes: Bytes,
        read: Reader.() -> T,
    ): Result<T> =
        try {
            val reader = Reader(bytes.array(), 0)
            val value = reader.read()
            if (reader.position != bytes.size) throw DecodeError("Trailing bytes after value")
            Result.success(value)
        } catch (e: DecodeError) {
            Result.failure(e)
        }

    /**
     * If [old] has more fields than [new] (e.g. because a newer version wrote
     * it), append the extra fields to [new]. Both must be arrays.
     */
    fun carry(
        old: Bytes,
        new: Bytes,
    ): Result<Bytes> =
        try {
            val oldReader = Reader(old.array(), 0)
            val had = oldReader.arrayLength()
            val newReader = Reader(new.array(), 0)
            val has = newReader.arrayLength()
            if (had <= has) {
                Result.success(new)
            } else {
                repeat(has) { oldReader.skip() }
                Result.success(
                    build {
                        arrayHeader(had)
                        write(new.array(), newReader.position, new.size - newReader.position)
                        write(old.array(), oldReader.position, old.size - oldReader.position)
                    },
                )
            }
        } catch (e: DecodeError) {
            Result.failure(e)
        }
}

class DecodeError(
    message: String,
) : Exception(message)

/** MessagePack reader for [bytes] from offset [position]. */
class Reader internal constructor(
    private val bytes: ByteArray,
    internal var position: Int,
) {
    fun fail(message: String): Nothing = throw DecodeError(message)

    private fun peek(): Int = if (position < bytes.size) bytes[position].toInt() and 0xff else fail("Cut short")

    private fun byte(): Int = peek().also { position++ }

    /** Take the next [n] bytes. We check that they are there before allocating. */
    private fun take(n: Long): Bytes {
        if (n > bytes.size - position) fail("Cut short")
        val taken = Bytes.wrap(bytes.copyOfRange(position, position + n.toInt()))
        position += n.toInt()
        return taken
    }

    private fun skipBytes(n: Long) {
        if (n > bytes.size - position) fail("Cut short")
        position += n.toInt()
    }

    /** Read [n] bytes (at most 8) as a big-endian word. */
    private fun word(n: Int): Long {
        if (n > bytes.size - position) fail("Cut short")
        var w = 0L
        repeat(n) { w = (w shl 8) or (byte().toLong()) }
        return w
    }

    private fun signed(n: Int): Long {
        val w = word(n)
        val shift = 64 - 8 * n
        return (w shl shift) shr shift
    }

    /** Read a signed or unsigned integer. The flag is true for a uint64 above `Long.MAX_VALUE`. */
    private fun integer(): Pair<Long, Boolean> {
        val b = byte()
        return when {
            b <= 0x7f -> b.toLong() to false
            b >= 0xe0 -> (b - 256).toLong() to false
            b == 0xcc -> word(1) to false
            b == 0xcd -> word(2) to false
            b == 0xce -> word(4) to false
            b == 0xcf -> word(8).let { it to (it < 0) }
            b == 0xd0 -> signed(1) to false
            b == 0xd1 -> signed(2) to false
            b == 0xd2 -> signed(4) to false
            b == 0xd3 -> signed(8) to false
            else -> fail("Not an integer")
        }
    }

    fun uint(): ULong {
        val (n, big) = integer()
        if (big) return n.toULong()
        if (n < 0) fail("Not an unsigned integer")
        return n.toULong()
    }

    fun sint(): Long {
        val (n, big) = integer()
        if (big) fail("Integer out of range")
        return n
    }

    fun bool(): Boolean =
        when (byte()) {
            0xc2 -> false
            0xc3 -> true
            else -> fail("Not a boolean")
        }

    fun str(): String {
        val b = byte()
        val n =
            when {
                b and 0xe0 == 0xa0 -> (b and 0x1f).toLong()
                b == 0xd9 -> word(1)
                b == 0xda -> word(2)
                b == 0xdb -> word(4)
                else -> fail("Not a string")
            }
        val raw = take(n)
        return try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw.array()))
                .toString()
        } catch (e: CharacterCodingException) {
            fail("Not UTF-8")
        }
    }

    fun bin(): Bytes {
        val n =
            when (byte()) {
                0xc4 -> word(1)
                0xc5 -> word(2)
                0xc6 -> word(4)
                else -> fail("Not binary")
            }
        return take(n)
    }

    /** Read a key, hash or ID. These are always 32 bytes. */
    fun key(): Bytes = bin().also { if (it.size != 32) fail("Not 32 bytes") }

    fun isArray(): Boolean = peek().let { it and 0xf0 == 0x90 || it == 0xdc || it == 0xdd }

    fun arrayLength(): Int {
        val b = byte()
        val n =
            when {
                b and 0xf0 == 0x90 -> (b and 0x0f).toLong()
                b == 0xdc -> word(2)
                b == 0xdd -> word(4)
                else -> fail("Not an array")
            }
        return length(n)
    }

    /** Read how many key and value pairs follow. */
    fun mapLength(): Int {
        val b = byte()
        val n =
            when {
                b and 0xf0 == 0x80 -> (b and 0x0f).toLong()
                b == 0xde -> word(2)
                b == 0xdf -> word(4)
                else -> fail("Not a map")
            }
        return length(n)
    }

    /** Each item takes at least a byte. A length longer than the bytes left can't be right. */
    private fun length(n: Long): Int = if (n > bytes.size - position) fail("Cut short") else n.toInt()

    /** Skip a value and everything nested in it. This doesn't recurse or build the value. */
    fun skip() {
        var n = 1L
        while (n > 0) {
            val b = byte()
            n--
            when {
                b <= 0x7f || b >= 0xe0 || b == 0xc0 || b == 0xc2 || b == 0xc3 -> {}

                b and 0xf0 == 0x90 -> {
                    n += b and 0x0f
                }

                b and 0xf0 == 0x80 -> {
                    n += 2 * (b and 0x0f)
                }

                b and 0xe0 == 0xa0 -> {
                    skipBytes((b and 0x1f).toLong())
                }

                b == 0xdc -> {
                    n += word(2)
                }

                b == 0xdd -> {
                    n += word(4)
                }

                b == 0xde -> {
                    n += 2 * word(2)
                }

                b == 0xdf -> {
                    n += 2 * word(4)
                }

                b == 0xc4 || b == 0xd9 -> {
                    skipBytes(word(1))
                }

                b == 0xc5 || b == 0xda -> {
                    skipBytes(word(2))
                }

                b == 0xc6 || b == 0xdb -> {
                    skipBytes(word(4))
                }

                b == 0xca || b == 0xce || b == 0xd2 -> {
                    skipBytes(4)
                }

                b == 0xcb || b == 0xcf || b == 0xd3 || b == 0xd7 -> {
                    skipBytes(if (b == 0xd7) 9 else 8)
                }

                b == 0xcc || b == 0xd0 -> {
                    skipBytes(1)
                }

                b == 0xcd || b == 0xd1 || b == 0xd4 -> {
                    skipBytes(2)
                }

                b == 0xd5 -> {
                    skipBytes(3)
                }

                b == 0xd6 -> {
                    skipBytes(5)
                }

                b == 0xd8 -> {
                    skipBytes(17)
                }

                // Extension length, then type and data.
                b == 0xc7 -> {
                    skipBytes(word(1) + 1)
                }

                b == 0xc8 -> {
                    skipBytes(word(2) + 1)
                }

                b == 0xc9 -> {
                    skipBytes(word(4) + 1)
                }

                else -> {
                    fail("Not a value")
                }
            }
        }
    }

    /** Get the encoded bytes of the next value. */
    fun raw(): Bytes {
        val start = position
        skip()
        return Bytes.wrap(bytes.copyOfRange(start, position))
    }

    fun <T> list(item: Reader.() -> T): List<T> = List(arrayLength()) { item() }

    /** Read the fields of an array and skip any extra fields at the end. */
    fun <T> fields(read: Fields.() -> T): T {
        val f = Fields(this, arrayLength())
        val value = f.read()
        f.skipRest()
        return value
    }

    /** Read the fields of an array. Extra fields are an error. */
    fun <T> tuple(read: Fields.() -> T): T {
        val f = Fields(this, arrayLength())
        val value = f.read()
        if (f.left != 0) fail("Unexpected fields")
        return value
    }

    /**
     * Read a bare tag or `[tag, payload]`. We call [unknown] for a bare tag, or
     * if [known] returns null (after skipping the payload).
     */
    fun <T> variant(
        known: Fields.(ULong) -> T?,
        unknown: Reader.(ULong) -> T,
    ): T {
        if (!isArray()) return unknown(uint())
        val f = Fields(this, arrayLength())
        val tag = f.field { uint() }
        val value = f.known(tag)
        if (value != null) {
            if (f.left != 0) fail("Unexpected fields")
            return value
        }
        f.skipRest()
        return unknown(tag)
    }

    /**
     * Read a lenient enum, `[kind, [fields]]`. If the fields don't decode, we
     * treat the kind as unknown.
     */
    fun <T> lenient(
        known: Fields.(ULong) -> T?,
        unknown: Reader.(ULong) -> T,
    ): T =
        variant({ kind ->
            if (left == 1) {
                val bytes = field { raw() }
                MsgPack.decodeExact(bytes) { fields { known(kind) } }.getOrNull()
            } else {
                null
            }
        }, unknown)
}

/** The fields of an array. [left] is the number not read yet. */
class Fields internal constructor(
    val reader: Reader,
    left: Int,
) {
    var left: Int = left
        private set

    fun fail(message: String): Nothing = reader.fail(message)

    fun <T> field(read: Reader.() -> T): T {
        if (left == 0) fail("Missing field")
        left--
        return reader.read()
    }

    /** Read `[]` as null and `[x]` as x. A missing field (from an older encoding) is also null. */
    fun <T> optional(read: Reader.() -> T): T? {
        if (left == 0) return null
        return field {
            if (!isArray()) fail("Not an option")
            when (arrayLength()) {
                0 -> null
                1 -> read()
                else -> fail("Not an option")
            }
        }
    }

    /** Read a flag that was added later. It's false if missing, as in older encodings. */
    fun laterFlag(): Boolean = if (left == 0) false else field { bool() }

    fun skipRest() {
        while (left > 0) field { skip() }
    }
}
