package chat.tox.ktox

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import chat.tox.ktox.ui.MessageList
import chat.tox.ktox.ui.MessageUse
import chat.tox.ktox.ui.Messages
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

// On Android, effects run after the list has moved for a change. On the desktop, they run before.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MessageListTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theFirstMessageOfADayShowsAtTheBottom() {
        val yesterday = LocalDate.of(2026, 12, 10).atTime(23, 0)
        val today = LocalDate.of(2026, 12, 11).atTime(0, 0, 47)
        var all by mutableStateOf((0L..39L).map { yesterday.plusSeconds(it) })
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    MessageList(messages(all), hasOlder = false, loadOlder = {}, empty = "") { time, _, _, _ ->
                        Text("message $time", Modifier.height(40.dp))
                    }
                }
            }
        }
        compose.onNodeWithText("message ${all.last()}").assertIsDisplayed()
        // The new day also adds a heading.
        all = all + today
        compose.onNodeWithText("message $today").assertIsDisplayed()
        all = all + today.plusSeconds(1)
        compose.onNodeWithText("message ${today.plusSeconds(1)}").assertIsDisplayed()
    }

    @Test
    fun anArrowLeadsBackToTheNewestMessageAndCountsTheNewOnes() {
        val start = LocalDate.of(2026, 12, 11).atTime(12, 0)
        var all by mutableStateOf((0L..39L).map { start.plusSeconds(it) })
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    MessageList(messages(all), hasOlder = false, loadOlder = {}, empty = "") { time, _, _, _ ->
                        Text("message $time", Modifier.height(40.dp))
                    }
                }
            }
        }
        val arrow = compose.onNodeWithContentDescription("Newest messages")
        arrow.assertDoesNotExist()
        // Following new messages at the bottom shows no arrow.
        all = all + start.plusSeconds(40)
        arrow.assertDoesNotExist()
        compose.onNode(hasScrollAction()).performScrollToIndex(30)
        arrow.assertIsDisplayed()
        all = all + start.plusSeconds(41)
        compose.onNodeWithText("1").assertIsDisplayed()
        arrow.performClick()
        compose.onNodeWithText("message ${all.last()}").assertIsDisplayed()
        arrow.assertDoesNotExist()
    }

    private fun messages(all: List<LocalDateTime>) =
        Messages(
            all,
            key = { "$it" },
            time = { it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() },
            sender = { "us" },
            author = { "us" },
            use = { MessageUse(null, null, null) },
        )
}
