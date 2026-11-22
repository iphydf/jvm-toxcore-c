package chat.tox.ktox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TimingsTest {
    private val dir = createTempDirectory("timings").toFile()
    private val path = File(dir, "timings.db").path

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun timings_keepTheLastOfEachOperationAfterARestart() =
        runBlocking {
            val timings = StoredTimings(path, BUILD, ::open)
            repeat(210) { timings.record("Open chat", (it + 1) * NANOS_PER_MILLI) }
            timings.record("Send", 5 * NANOS_PER_MILLI)
            val summaries = timings.summaries()

            // The first 10 are gone: 11 to 210 ms are left.
            val open = summaries.single { it.operation == "Open chat" }
            assertEquals(Triple(200, 111.0, 210.0), Triple(open.count, open.medianMillis, open.slowestMillis))
            assertEquals(1, summaries.single { it.operation == "Send" }.count)
            assertEquals(summaries, StoredTimings(path, BUILD, ::open).summaries())
        }

    @Test
    fun timings_startAgainWithoutTheirKey() =
        runBlocking {
            val phone = TestPhone(dir, "Phone")
            StoredTimings(path, BUILD, phone::openDatabase).run {
                record("Send", NANOS_PER_MILLI)
                assertEquals(1, summaries().size)
            }
            phone.forgetKey()
            assertEquals(emptyList(), StoredTimings(path, BUILD, phone::openDatabase).summaries())
        }

    private fun open(path: String) = BundledSQLiteDriver().open(path)

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        val BUILD = AppBuild("0123abcd", debuggable = true)
    }
}
