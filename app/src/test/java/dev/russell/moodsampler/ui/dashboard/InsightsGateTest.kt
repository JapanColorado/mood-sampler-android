package dev.russell.moodsampler.ui.dashboard

import dev.russell.moodsampler.data.settings.GuessResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InsightsGateTest {

    private fun sample(
        valence: Int,
        hour: Int = 9,
        pain: Int? = 0,
        activities: List<Long> = emptyList(),
        emotions: List<Long> = emptyList(),
    ) = GuessSample(valence, energy = 5, pain, hour, activities, emotions)

    private val labels = mapOf(1L to "Work", 2L to "Walk", 3L to "Calm", 4L to "Tired")

    @Test
    fun `needs both enough answers and enough days`() {
        assertFalse(InsightsGate.isReady(answers = 99, days = 30))
        assertFalse(InsightsGate.isReady(answers = 500, days = 13))
        assertTrue(InsightsGate.isReady(answers = 100, days = 14))
    }

    @Test
    fun `day parts cover the clock without overlap`() {
        assertEquals(DayPart.NIGHT, DayPart.of(4))
        assertEquals(DayPart.MORNING, DayPart.of(5))
        assertEquals(DayPart.AFTERNOON, DayPart.of(12))
        assertEquals(DayPart.EVENING, DayPart.of(17))
        assertEquals(DayPart.NIGHT, DayPart.of(22))
    }

    @Test
    fun `scores each guess against the answers`() {
        val samples = List(5) { sample(4, hour = 9, pain = 2, activities = listOf(1), emotions = listOf(4)) } +
            List(6) { sample(8, hour = 18, pain = null, activities = listOf(2), emotions = listOf(3)) }
        val guesses = Guesses(7, 3, 1, DayPart.MORNING, bestActivityId = 2, topEmotionId = 4)
        assertEquals(
            listOf(
                GuessResult("Average mood", "7", "6.2"),
                GuessResult("Average energy", "3", "5.0"),
                GuessResult("Average pain", "1", "2.0"),
                GuessResult("Best time of day", "Morning", "Evening"),
                GuessResult("Best activity for mood", "Walk", "Walk"),
                GuessResult("Most common feeling", "Tired", "Calm"),
            ),
            scoreGuesses(guesses, samples, labels),
        )
    }

    @Test
    fun `blank guesses and unanswerable questions are left out`() {
        assertEquals(emptyList<GuessResult>(), scoreGuesses(Guesses(), List(5) { sample(5) }, labels))
        assertEquals(emptyList<GuessResult>(), scoreGuesses(Guesses(pain = 3), List(5) { sample(5, pain = null) }, labels))
    }

    @Test
    fun `an activity seen only a few times can't be the best`() {
        val samples = List(5) { sample(5, activities = listOf(1)) } + List(4) { sample(10, activities = listOf(2)) }
        assertEquals("Work", scoreGuesses(Guesses(bestActivityId = 1), samples, labels).single().actual)
    }

    @Test
    fun `ties name every winner`() {
        val samples = List(5) { sample(5, emotions = listOf(3, 4)) }
        assertEquals("Calm / Tired", scoreGuesses(Guesses(topEmotionId = 3), samples, labels).single().actual)
    }
}
