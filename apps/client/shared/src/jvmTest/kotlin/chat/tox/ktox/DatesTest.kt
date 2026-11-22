package chat.tox.ktox

import chat.tox.ktox.ui.shortDate
import java.time.LocalDate
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class DatesTest {
    private val today = LocalDate.of(2026, 12, 12)

    private fun short(
        date: LocalDate,
        locale: Locale,
    ) = shortDate(date, today, locale)

    @Test
    fun datesAreAsShortAsInMessengers() {
        assertEquals("Mon", short(LocalDate.of(2026, 12, 7), Locale.US))
        assertEquals("Nov 29", short(LocalDate.of(2026, 11, 29), Locale.US))
        assertEquals("29 Nov", short(LocalDate.of(2026, 11, 29), Locale.UK))
        assertEquals("11/29", short(LocalDate.of(2026, 11, 29), Locale.JAPAN))
        assertEquals("11月29日", short(LocalDate.of(2026, 11, 29), Locale.CHINA))
        assertEquals("29/11/2025", short(LocalDate.of(2025, 11, 29), Locale.UK))
    }
}
