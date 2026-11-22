package chat.tox.ktox

import java.security.MessageDigest
import kotlin.math.abs

/**
 * Draw key pictures when chats lack avatars. The grid contains [ROWS] rows of two-colour blocks. The pattern mirrors
 * left and right. Every client using this algorithm draws identical pictures for matching keys.
 */
class Identicon(
    /** Store block colour indices in row and column order. */
    val blocks: List<List<Int>>,
    /** The hue of each colour, in degrees. The saturation is [SATURATION], and [lightness] gives the lightness. */
    val hues: List<Float>,
) {
    companion object {
        const val ROWS = 5
        const val SATURATION = 0.5f

        /** The number of columns up to and including the middle one. The others are mirrored. */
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
            // We take the hues from the end of the hash and the blocks from the rest.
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
