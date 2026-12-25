package dev.russell.moodsampler.ui.dashboard

import dev.russell.moodsampler.data.settings.GuessResult
import java.util.Locale

/**
 * Insights stays closed until there is enough data to trust. Early averages are mostly
 * noise, and having seen a pattern can color later answers.
 */
object InsightsGate {
    const val MIN_ANSWERS = 100
    const val MIN_DAYS = 14

    fun isReady(answers: Int, days: Int) = answers >= MIN_ANSWERS && days >= MIN_DAYS
}

enum class DayPart(val label: String) {
    MORNING("Morning (5–12)"),
    AFTERNOON("Afternoon (12–17)"),
    EVENING("Evening (17–22)"),
    NIGHT("Night (22–5)");

    companion object {
        fun of(hour: Int) = when (hour) {
            in 5..11 -> MORNING
            in 12..16 -> AFTERNOON
            in 17..21 -> EVENING
            else -> NIGHT
        }
    }
}

/** The parts of one answer that the guesses are about. Category ids, so equal labels can't be confused. */
data class GuessSample(
    val valence: Int,
    val energy: Int,
    val pain: Int?,
    val hour: Int,
    val activityIds: List<Long>,
    val emotionIds: List<Long>,
)

/** What the user expects to find; null means they left that one blank. */
data class Guesses(
    val valence: Int? = null,
    val energy: Int? = null,
    val pain: Int? = null,
    val bestDayPart: DayPart? = null,
    val bestActivityId: Long? = null,
    val topEmotionId: Long? = null,
) {
    val any: Boolean get() = this != Guesses()
}

/** Groups with fewer answers than this are too noisy to be called the best of anything. */
internal const val MIN_GROUP_ANSWERS = 5

/** Mean valence per group, for groups with at least [MIN_GROUP_ANSWERS] answers. */
private fun <K> meanValence(pairs: List<Pair<K, Int>>): Map<K, Double> =
    pairs.groupBy({ it.first }, { it.second })
        .filterValues { it.size >= MIN_GROUP_ANSWERS }
        .mapValues { it.value.average() }

private fun <K> Map<K, Double>.best(): Set<K> {
    val max = values.maxOrNull() ?: return emptySet()
    return filterValues { it == max }.keys
}

internal fun dayPartValence(samples: List<GuessSample>): Map<DayPart, Double> =
    meanValence(samples.map { DayPart.of(it.hour) to it.valence })

internal fun activityValence(samples: List<GuessSample>): Map<Long, Double> =
    meanValence(samples.flatMap { s -> s.activityIds.distinct().map { it to s.valence } })

internal fun emotionCounts(samples: List<GuessSample>): Map<Long, Int> =
    samples.flatMap { it.emotionIds.distinct() }.groupingBy { it }.eachCount()

/**
 * Pairs each guess the user made with what [samples] say. Questions left blank, or that
 * the data can't answer, are dropped.
 */
internal fun scoreGuesses(guesses: Guesses, samples: List<GuessSample>, labels: Map<Long, String>): List<GuessResult> {
    fun number(value: Double) = String.format(Locale.ROOT, "%.1f", value)
    fun label(id: Long) = labels[id] ?: "Unknown"

    fun mean(question: String, guess: Int?, values: List<Int>) =
        if (guess == null || values.isEmpty()) null else GuessResult(question, "$guess", number(values.average()))

    fun <K> winner(question: String, guess: K?, scores: Map<K, Double>, name: (K) -> String) =
        if (guess == null || scores.isEmpty()) null
        else GuessResult(question, name(guess), scores.best().map(name).sorted().joinToString(" / "))

    return listOfNotNull(
        mean("Average mood", guesses.valence, samples.map { it.valence }),
        mean("Average energy", guesses.energy, samples.map { it.energy }),
        mean("Average pain", guesses.pain, samples.mapNotNull { it.pain }),
        winner("Best time of day", guesses.bestDayPart, dayPartValence(samples)) { it.label.substringBefore(" (") },
        winner("Best activity for mood", guesses.bestActivityId, activityValence(samples), ::label),
        winner("Most common feeling", guesses.topEmotionId, emotionCounts(samples).mapValues { it.value.toDouble() }, ::label),
    )
}
