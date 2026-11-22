package chat.tox.ktox

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// A plain `Application` doesn't start Tox, which pictures don't need.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PicturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun qoiPicturesAreDecoded() {
        val pixels = Pixels(2, 1, intArrayOf(0xffff0000.toInt(), 0xff00ff00.toInt()))
        val file = folder.newFile("picture.qoi").apply { writeBytes(Qoi.encode(pixels)) }
        val decoded = KTox().pixels(file)!!
        assertEquals(2 to 1, decoded.width to decoded.height)
        assertArrayEquals(pixels.argb, decoded.argb)
    }
}
