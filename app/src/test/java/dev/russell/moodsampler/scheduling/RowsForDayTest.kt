package dev.russell.moodsampler.scheduling

import com.google.common.truth.Truth.assertThat
import dev.russell.moodsampler.data.db.PromptStatus
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RowsForDayTest {

    private val day = LocalDate.of(2026, 11, 30)
    private val generated = listOf(10L, 20L, 30L).mapIndexed { i, s ->
        GeneratedPrompt(windowIndex = i, fireAt = Instant.ofEpochSecond(s), localDate = day)
    }

    @Test
    fun keepsOnlyThePromptsStillAhead() = runTest {
        val rows = rowsForDay(generated, onlyAfter = Instant.ofEpochSecond(15), dayHasRows = { error("not needed") })
        assertThat(rows.map { it.windowIndex }).containsExactly(1, 2).inOrder()
        assertThat(rows.map { it.status }).containsExactly(PromptStatus.PENDING, PromptStatus.PENDING)
        assertThat(rows.map { it.localDate }).containsExactly("2026-11-30", "2026-11-30")
    }

    @Test
    fun aWholeFutureDayIsAllPending() = runTest {
        val rows = rowsForDay(generated, onlyAfter = null, dayHasRows = { error("not needed") })
        assertThat(rows).hasSize(3)
        assertThat(rows.all { it.status == PromptStatus.PENDING }).isTrue()
    }

    @Test
    fun aDayWhoseWindowsAllPassedIsStillMarkedAsGenerated() = runTest {
        // Otherwise every later ensureScheduled would redraw the day until a draw lands
        // in the future, biasing prompts toward the end of the span.
        val rows = rowsForDay(generated, onlyAfter = Instant.ofEpochSecond(99), dayHasRows = { false })
        assertThat(rows).hasSize(3)
        assertThat(rows.all { it.status == PromptStatus.CANCELLED }).isTrue()
    }

    @Test
    fun noMarkerRowsWhenTheDayAlreadyHasRows() = runTest {
        val rows = rowsForDay(generated, onlyAfter = Instant.ofEpochSecond(99), dayHasRows = { true })
        assertThat(rows).isEmpty()
    }
}
