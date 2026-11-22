package chat.tox.ktox

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.driver.SupportSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// The app opens its database through Android's SQLite, which may read on a different connection than it writes on.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AndroidStoreTest {
    @Test
    fun messagesGetIdsOfTheirOwn() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val path = File(context.filesDir, "chats.db").path
        val helper =
            FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration
                    .builder(context)
                    .name(path)
                    .callback(
                        object : SupportSQLiteOpenHelper.Callback(1) {
                            override fun onCreate(db: SupportSQLiteDatabase) {}

                            // The helper sets its own version. Reset it so the store creates its schema, as on a new phone.
                            override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA user_version = 0")

                            override fun onUpgrade(
                                db: SupportSQLiteDatabase,
                                oldVersion: Int,
                                newVersion: Int,
                            ) {}
                        },
                    ).build(),
            )
        Store(path, { SupportSQLiteDriver(helper).open(it) }).use { store ->
            val message = GroupMessage(MessageId(0), GroupId("01".repeat(32)), "", "Me", true, false, false, "hi", 0, true)
            assertNotEquals(store.addGroupMessage(message).id, store.addGroupMessage(message).id)
        }
    }
}
