package chat.tox.ktox

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QoiTest {
    /** Two red pixels encode per spec via a diff from black and a 1-pixel run. */
    @Test
    fun encode_asTheFormatSays() {
        val red = 0xffff0000.toInt()
        val expected =
            "qoif".encodeToByteArray() +
                byteArrayOf(0, 0, 0, 2, 0, 0, 0, 1, 3, 0) +
                byteArrayOf(0x5a, 0xc0.toByte()) +
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1)
        assertContentEquals(expected, Qoi.encode(Pixels(2, 1, intArrayOf(red, red))))
    }

    @Test
    fun decode_givesBackWhatWasEncoded() {
        val random = Random(1)
        // Test runs, repeats, small/large diffs and transparent pixels.
        val colours = IntArray(16) { random.nextInt() }
        val argb =
            IntArray(64 * 48) { i ->
                if (i % 7 <
                    3
                ) {
                    colours[i / 50 % colours.size]
                } else {
                    colours[random.nextInt(colours.size)] + i % 3
                }
            }
        val pixels = Pixels(64, 48, argb)
        val decoded = Qoi.decode(Qoi.encode(pixels))!!
        assertEquals(64, decoded.width)
        assertEquals(48, decoded.height)
        assertContentEquals(argb, decoded.argb)
    }

    @Test
    fun decode_refusesWhatIsntQoi() {
        assertNull(Qoi.decode("not a picture".encodeToByteArray()))
        val cut = Qoi.encode(Pixels(4, 4, IntArray(16) { it * 0x01020304 }))
        assertNull(Qoi.decode(cut.copyOf(cut.size - 20)))
    }
}
