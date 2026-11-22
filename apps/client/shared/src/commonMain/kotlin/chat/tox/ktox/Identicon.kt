package chat.tox.ktox

import java.security.MessageDigest
import kotlin.math.abs

/**
 * The picture of a key where nobody chose one, as qTox draws it: [ROWS] rows of blocks in two colours,
 * the same on the left and right. The same key looks the same in every client that draws it this way.
 */
class Identicon(
    /** The colour index of each block, by row and column. */
    val blocks: List<List<Int>>,
    /** The hue of each colour, in degrees. Their lightness is [lightness]; both have [SATURATION]. */
    val hues: List<Float>,
) {
    companion object {
        const val ROWS = 5
        const val SATURATION = 0.5f

        /** The number of distinct columns: up to the middle, mirrored to the right. */
        private const val HALF = (ROWS + 1) / 2
        private const val COLOURS = 2

        /** The number of hash bytes for one hue. */
        private const val HUE_BYTES = 6
        private const val HUE_MAX = 0xffffffffffffL
        private const val DEGREES = 360f

        /** Dark for the first colour, light for the second. */
        fun lightness(colour: Int): Float = colour.toFloat() / COLOURS + 0.3f

        fun of(key: ByteArray): Identicon {
            var hash = MessageDigest.getInstance("SHA-256").digest(key)
            // The hues come from the end of the hash, away from the bytes the blocks use.
            val hues =
                List(COLOURS) {
                    val part = hash.copyOfRange(hash.size - HUE_BYTES, hash.size)
                    hash = hash.copyOf(hash.size - HUE_BYTES)
                    val value = part.fold(0L) { n, byte -> n shl Byte.SIZE_BITS or (byte.toLong() and 0xff) }
                    (value.toDouble() / HUE_MAX * DEGREES).toFloat()
                }
            val half = List(ROWS) { row -> List(HALF) { col -> (hash[(row * HALF + col) % hash.size].toInt() and 0xff) % COLOURS } }
            val blocks = half.map { row -> List(ROWS) { col -> row[abs(col * 2 - (ROWS - 1)) / 2] } }
            return Identicon(blocks, hues)
        }
    }
}
