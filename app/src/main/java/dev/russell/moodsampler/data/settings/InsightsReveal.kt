package dev.russell.moodsampler.data.settings

import kotlinx.serialization.Serializable

/** One thing the user guessed before Insights opened, next to what the answers said at that moment. */
@Serializable
data class GuessResult(val question: String, val guess: String, val actual: String)

/**
 * Recorded once, when the user opens Insights for the first time. Its presence is what
 * unlocks the page; [guesses] is empty if they opened it without guessing.
 */
@Serializable
data class InsightsReveal(val revealedAtEpochMs: Long, val answers: Int, val guesses: List<GuessResult> = emptyList())
