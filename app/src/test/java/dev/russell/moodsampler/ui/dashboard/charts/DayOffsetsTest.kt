package dev.russell.moodsampler.ui.dashboard.charts

import com.google.common.truth.Truth.assertThat
import java.time.LocalDate
import org.junit.Test

class DayOffsetsTest {

    private val d = LocalDate.of(2026, 3, 1)

    @Test
    fun gapsBetweenAnsweredDaysKeepTheirLength() {
        val dates = listOf(d, d.plusDays(1), d.plusDays(8))
        assertThat(dayOffsets(dates)).containsExactly(0L, 1L, 8L).inOrder()
        assertThat(daySpan(dates)).isEqualTo(9)
    }

    @Test
    fun countsAcrossMonthAndDstChanges() {
        // US DST starts 2026-03-08; days stay whole days.
        val dates = listOf(d, LocalDate.of(2026, 4, 1))
        assertThat(dayOffsets(dates)).containsExactly(0L, 31L).inOrder()
    }

    @Test
    fun emptyRange() {
        assertThat(dayOffsets(emptyList())).isEmpty()
        assertThat(daySpan(emptyList())).isEqualTo(0)
    }
}
