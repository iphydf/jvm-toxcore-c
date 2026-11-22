package chat.tox.ktox

import android.app.Application
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// Use a plain `Application`, as `KTox` would start Tox. It has the same manifest and files.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FilesTest {
    @Test
    fun otherAppsOpenTheFilesOfEveryProfile() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        for (path in listOf("profiles/1/files/0a1b2c3d/cat.png", "profiles/2/blobs/0707")) {
            val file = File(context.filesDir, path).apply { parentFile!!.mkdirs() }
            file.writeText("cat")
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
    }
}
