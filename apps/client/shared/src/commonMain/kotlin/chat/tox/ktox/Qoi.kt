package chat.tox.ktox

import java.io.ByteArrayOutputStream

/** The pixels of a picture as `0xAARRGGBB`, row by row. */
class Pixels(
    val width: Int,
    val height: Int,
    val argb: IntArray,
)

/** Lossless QOI image format (qoiformat.org). Any client can easily decode QOI images. */
object Qoi {
    /** Number of bytes of the header, needed by [isQoi]. */
    const val HEADER = 14

    private val MAGIC = "qoif".encodeToByteArray()

    private val END = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1)

    private const val OP_INDEX = 0x00
    private const val OP_DIFF = 0x40
    private const val OP_LUMA = 0x80
    private const val OP_RUN = 0xc0
    private const val OP_RGB = 0xfe
    private const val OP_RGBA = 0xff
    private const val MASK = 0xc0
    private const val MAX_RUN = 62

    /** We don't decode pictures with more pixels than this, because they'd take too much memory. */
    private const val MAX_PIXELS = 64 * 1024 * 1024

    /** Return true if [bytes] start with a QOI header. */
    fun isQoi(bytes: ByteArray): Boolean = bytes.size >= HEADER && bytes.copyOf(MAGIC.size).contentEquals(MAGIC)

    private fun hash(px: Int) = (red(px) * 3 + green(px) * 5 + blue(px) * 7 + alpha(px) * 11) % 64

    private fun alpha(px: Int) = px ushr 24

    private fun red(px: Int) = px shr 16 and 0xff

    private fun green(px: Int) = px shr 8 and 0xff

    private fun blue(px: Int) = px and 0xff

    private fun argb(
        r: Int,
        g: Int,
        b: Int,
        a: Int,
    ) = (a and 0xff shl 24) or (r and 0xff shl 16) or (g and 0xff shl 8) or (b and 0xff)

    /** Get the difference of two channel values, wrapped to a signed byte. */
    private fun diff(
        now: Int,
        before: Int,
    ) = (now - before).toByte().toInt()

    fun encode(pixels: Pixels): ByteArray {
        val out = ByteArrayOutputStream(HEADER + pixels.argb.size + END.size)
        out.write(MAGIC)
        for (n in listOf(pixels.width, pixels.height)) for (shift in listOf(24, 16, 8, 0)) out.write(n ushr shift and 0xff)
        out.write(if (pixels.argb.any { alpha(it) != 0xff }) 4 else 3)
        // sRGB with linear alpha.
        out.write(0)
        val index = IntArray(64)
        var previous = argb(0, 0, 0, 0xff)
        var run = 0
        for ((i, px) in pixels.argb.withIndex()) {
            if (px == previous) {
                run++
                if (run == MAX_RUN || i == pixels.argb.lastIndex) {
                    out.write(OP_RUN or (run - 1))
                    run = 0
                }
                continue
            }
            if (run > 0) {
                out.write(OP_RUN or (run - 1))
                run = 0
            }
            val slot = hash(px)
            if (index[slot] == px) {
                out.write(OP_INDEX or slot)
            } else {
                index[slot] = px
                if (alpha(px) == alpha(previous)) {
                    val dr = diff(red(px), red(previous))
                    val dg = diff(green(px), green(previous))
                    val db = diff(blue(px), blue(previous))
                    val drDg = dr - dg
                    val dbDg = db - dg
                    when {
                        dr in -2..1 && dg in -2..1 && db in -2..1 -> {
                            out.write(OP_DIFF or ((dr + 2) shl 4) or ((dg + 2) shl 2) or (db + 2))
                        }

                        dg in -32..31 && drDg in -8..7 && dbDg in -8..7 -> {
                            out.write(OP_LUMA or (dg + 32))
                            out.write(((drDg + 8) shl 4) or (dbDg + 8))
                        }

                        else -> {
                            out.write(OP_RGB)
                            out.write(red(px))
                            out.write(green(px))
                            out.write(blue(px))
                        }
                    }
                } else {
                    out.write(OP_RGBA)
                    out.write(red(px))
                    out.write(green(px))
                    out.write(blue(px))
                    out.write(alpha(px))
                }
            }
            previous = px
        }
        out.write(END)
        return out.toByteArray()
    }

    /** Decode a QOI file. Return `null` if [bytes] aren't a valid QOI file or the picture is too big. */
    fun decode(bytes: ByteArray): Pixels? {
        if (!isQoi(bytes)) return null

        fun u32(at: Int) = (0 until 4).fold(0L) { n, i -> n shl 8 or (bytes[at + i].toLong() and 0xff) }
        val width = u32(4)
        val height = u32(8)
        if (width == 0L || height == 0L || width * height > MAX_PIXELS) return null
        val argb = IntArray((width * height).toInt())
        val index = IntArray(64)
        var px = argb(0, 0, 0, 0xff)
        var at = HEADER
        var run = 0

        fun next(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xff else throw IndexOutOfBoundsException()
        try {
            for (i in argb.indices) {
                if (run > 0) {
                    run--
                } else {
                    val op = next()
                    when {
                        op == OP_RGB -> {
                            px = argb(next(), next(), next(), alpha(px))
                        }

                        op == OP_RGBA -> {
                            px = argb(next(), next(), next(), next())
                        }

                        op and MASK == OP_INDEX -> {
                            px = index[op]
                        }

                        op and MASK == OP_DIFF -> {
                            px =
                                argb(red(px) + (op shr 4 and 3) - 2, green(px) + (op shr 2 and 3) - 2, blue(px) + (op and 3) - 2, alpha(px))
                        }

                        op and MASK == OP_LUMA -> {
                            val dg = (op and 0x3f) - 32
                            val second = next()
                            px = argb(red(px) + dg + (second shr 4) - 8, green(px) + dg, blue(px) + dg + (second and 0xf) - 8, alpha(px))
                        }

                        else -> {
                            run = op and 0x3f
                        }
                    }
                    index[hash(px)] = px
                }
                argb[i] = px
            }
        } catch (_: IndexOutOfBoundsException) {
            return null
        }
        return Pixels(width.toInt(), height.toInt(), argb)
    }
}
