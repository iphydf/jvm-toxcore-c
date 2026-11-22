package chat.tox.ktox

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.core.view.WindowCompat
import chat.tox.ktox.ui.Page
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/** There is no keystore in these tests. kTox can't open its data, and doesn't start Tox. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityTest {
    private val app = RuntimeEnvironment.getApplication() as KTox
    private val activity = Robolectric.buildActivity(MainActivity::class.java).setup()

    @Test
    fun withoutAKey_theProfileIsLocked() {
        val client = app.profiles.shown.value
        while (!client.state.value.locked) Thread.sleep(10)
        assertTrue(client.state.value.locked)
    }

    @Test
    fun savedFile_survivesUntilTheUserChoseAPlace() {
        app.saveFile("ktox.backup", byteArrayOf(1, 2, 3)) {}
        val dialog = shadowOf(activity.get()).nextStartedActivityForResult
        // Rotate the phone, and simulate that Android killed the app.
        app.onSaved = null
        activity.recreate()
        val written = ByteArrayOutputStream()
        val uri = Uri.parse("content://downloads/ktox.backup")
        shadowOf(app.contentResolver).registerOutputStream(uri, written)
        shadowOf(activity.get()).receiveResult(dialog.intent, Activity.RESULT_OK, Intent().setData(uri))
        assertArrayEquals(byteArrayOf(1, 2, 3), written.toByteArray())
        assertFalse(File(app.cacheDir, "saving").exists())
    }

    @Test
    fun callPage_hasLightIconsInTheSystemBars() {
        val window = activity.get().window
        val bars = WindowCompat.getInsetsController(window, window.decorView)

        fun darkIcons(): Pair<Boolean, Boolean> {
            shadowOf(Looper.getMainLooper()).idle()
            return bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
        }
        assertEquals(true to true, darkIcons())
        app.navigator.push(Page.Call)
        assertEquals(false to false, darkIcons())
        app.navigator.back()
        assertEquals(true to true, darkIcons())
    }
}
