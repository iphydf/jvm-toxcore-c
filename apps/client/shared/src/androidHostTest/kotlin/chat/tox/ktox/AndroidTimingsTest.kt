package chat.tox.ktox

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.driver.SupportSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// We open `timings.db` with Android SQLite like `chats.db`.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AndroidTimingsTest {
    @Test
    fun timingsAreKept() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val path = File(context.filesDir, "timings.db").path
        val helper =
            FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration
                    .builder(context)
                    .name(path)
                    .callback(
                        object : SupportSQLiteOpenHelper.Callback(1) {
                            override fun onCreate(db: SupportSQLiteDatabase) {}

                            override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA user_version = 0")

                            override fun onUpgrade(
                                db: SupportSQLiteDatabase,
                                oldVersion: Int,
                                newVersion: Int,
                            ) {}
                        },
                    ).build(),
            )
        val timings = StoredTimings(path, AppBuild("0123abcd", debuggable = true)) { SupportSQLiteDriver(helper).open(it) }
        repeat(3) { timings.record(Opening.CHAT.total, 1_000_000L) }
        assertEquals(listOf(3), runBlocking { timings.summaries() }.map { it.count })
    }
}
