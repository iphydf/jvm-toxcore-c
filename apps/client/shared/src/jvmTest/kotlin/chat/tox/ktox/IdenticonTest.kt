package chat.tox.ktox

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.test.Test
import kotlin.test.assertEquals

class IdenticonTest {
    /** Other clients draw this key the same way. */
    @Test
    fun agreesWithQTox() {
        val identicon = Identicon.of("7A114177E3934588EED87E6FE8B18AF7DC581C1FBB67F973EE5BF07B6EFABB72".unhexOrNull()!!)
        assertEquals(
            listOf(
                listOf(0, 0, 0, 0, 0),
                listOf(1, 1, 0, 1, 1),
                listOf(0, 0, 0, 0, 0),
                listOf(0, 1, 1, 1, 0),
                listOf(1, 0, 0, 0, 1),
            ),
            identicon.blocks,
        )
        val colours =
            identicon.hues.mapIndexed { i, hue ->
                "%06x".format(Color.hsl(hue, Identicon.SATURATION, Identicon.lightness(i)).toArgb() and 0xffffff)
            }
        assertEquals(listOf("732650", "e6b3b9"), colours)
    }
}
