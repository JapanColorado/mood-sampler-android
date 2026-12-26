package dev.russell.moodsampler.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.russell.moodsampler.data.MoodScale
import dev.russell.moodsampler.data.PainScale
import dev.russell.moodsampler.data.db.AppDatabase
import dev.russell.moodsampler.data.db.CategoryEntity
import dev.russell.moodsampler.data.db.CategoryType
import dev.russell.moodsampler.data.db.PromptStatus
import dev.russell.moodsampler.data.db.PromptWithSample
import dev.russell.moodsampler.data.db.SampleEntity
import dev.russell.moodsampler.data.db.ScheduledPromptEntity
import dev.russell.moodsampler.data.settings.InsightsReveal
import dev.russell.moodsampler.data.settings.SettingsRepository
import dev.russell.moodsampler.scheduling.DeviceClock
import dev.russell.moodsampler.ui.graphViewModelFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class DashboardRange(val label: String, val days: Long?) {
    TWO_WEEKS("2w", 14),
    SIX_WEEKS("6w", 42),
    ALL("All", null),
}

/**
 * Which per-sample number the breakdown charts show. Diverging measures are bipolar
 * (awful ↔ great), so their bars grow either way from the scale's midpoint.
 */
enum class Measure(val label: String, val min: Double, val max: Double, val diverging: Boolean) {
    VALENCE("Valence", MoodScale.MIN.toDouble(), MoodScale.MAX.toDouble(), diverging = true),
    ENERGY("Energy", MoodScale.MIN.toDouble(), MoodScale.MAX.toDouble(), diverging = true),
    PAIN("Pain", PainScale.MIN.toDouble(), PainScale.MAX.toDouble(), diverging = false);

    val midpoint: Double get() = (min + max) / 2

    /** Null when the sample has no value for this measure (pre-v2 rows have no pain). */
    fun of(sample: SampleEntity): Double? = when (this) {
        VALENCE -> sample.valence.toDouble()
        ENERGY -> sample.arousal.toDouble()
        PAIN -> sample.pain?.toDouble()
    }
}

data class DayMood(val date: LocalDate, val valence: Double, val arousal: Double, val n: Int)
data class DayPain(val date: LocalDate, val pain: Double, val n: Int)
data class HourMood(val hour: Int, val value: Double, val n: Int)
data class CategoryMood(val label: String, val value: Double, val n: Int)
/** How many answers named an emotion, and what fraction of all answers that is. */
data class EmotionShare(val label: String, val n: Int, val share: Double)
/** Mean valence of the samples rated at one pain level. */
data class PainLevelMood(val level: Int, val valence: Double, val n: Int)

data class DashboardData(
    val measure: Measure = Measure.VALENCE,
    val days: List<DayMood> = emptyList(),
    val painDays: List<DayPain> = emptyList(),
    val painByLevel: List<PainLevelMood> = emptyList(),
    /** Emotions by how often they were named, most frequent first. */
    val emotionShares: List<EmotionShare> = emptyList(),
    /** Per-hour / per-category means of [measure]. */
    val hours: List<HourMood> = emptyList(),
    val byActivity: List<CategoryMood> = emptyList(),
    val byLocation: List<CategoryMood> = emptyList(),
    val bySocial: List<CategoryMood> = emptyList(),
    val byEmotion: List<CategoryMood> = emptyList(),
    val answered: Int = 0,
    val missed: Int = 0,
) {
    val responseRate: Int? get() = (answered + missed).takeIf { it > 0 }?.let { answered * 100 / it }
    val isEmpty: Boolean get() = answered == 0 && missed == 0
}

/** Whether Insights may show its charts yet; see [InsightsGate]. */
sealed interface GateState {
    /** Settings not read yet: show neither the lock nor the charts, so nothing flashes past. */
    data object Loading : GateState

    data class Locked(val answers: Int, val days: Int) : GateState

    /** Enough data: guess first, then open. Options are in settings order, so their order gives nothing away. */
    data class Guessing(
        val samples: List<GuessSample>,
        val labels: Map<Long, String>,
        val dayParts: List<DayPart>,
        val activities: List<CategoryEntity>,
        val emotions: List<CategoryEntity>,
        val hasPain: Boolean,
    ) : GateState

    data class Open(val reveal: InsightsReveal) : GateState
}

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(
    db: AppDatabase,
    private val settings: SettingsRepository,
    private val clock: Clock = DeviceClock,
) : ViewModel() {

    val range = MutableStateFlow(DashboardRange.TWO_WEEKS)
    val measure = MutableStateFlow(Measure.VALENCE)

    val gate: StateFlow<GateState> = settings.settings
        .map { it.insightsReveal }
        .distinctUntilChanged()
        .flatMapLatest { reveal ->
            if (reveal != null) {
                flowOf(GateState.Open(reveal))
            } else {
                combine(
                    db.scheduledPromptDao().concludedPromptsSinceFlow(0L),
                    db.categoryDao().allFlow(),
                    ::closedGate,
                )
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GateState.Loading)

    /** Records [guesses] against the answers so far and opens Insights for good. */
    fun reveal(guesses: Guesses) {
        val state = gate.value as? GateState.Guessing ?: return
        viewModelScope.launch {
            settings.setInsightsReveal(
                InsightsReveal(clock.millis(), state.samples.size, scoreGuesses(guesses, state.samples, state.labels)),
            )
        }
    }

    private fun closedGate(prompts: List<PromptWithSample>, categories: List<CategoryEntity>): GateState {
        val zone = clock.zone
        val answered = prompts.filter { it.prompt.status == PromptStatus.ANSWERED && it.sample != null }
        val days = answered.map { samplingDate(it.prompt, zone) }.distinct().size
        if (!InsightsGate.isReady(answered.size, days)) return GateState.Locked(answered.size, days)

        val samples = answered.map { row ->
            val sample = row.sample!!
            GuessSample(
                valence = sample.sample.valence,
                energy = sample.sample.arousal,
                pain = sample.sample.pain,
                hour = Instant.ofEpochMilli(row.prompt.scheduledAtEpochMs).atZone(zone).hour,
                activityIds = sample.activityIds,
                emotionIds = sample.emotionIds,
            )
        }
        val activityIds = activityValence(samples).keys
        val emotionIds = emotionCounts(samples).keys
        val ordered = categories.sortedWith(compareBy({ it.sortOrder }, { it.id }))
        return GateState.Guessing(
            samples = samples,
            labels = categories.associate { it.id to it.label },
            dayParts = dayPartValence(samples).keys.sorted(),
            activities = ordered.filter { it.type == CategoryType.ACTIVITY && it.id in activityIds },
            emotions = ordered.filter { it.type == CategoryType.EMOTION && it.id in emotionIds },
            hasPain = samples.any { it.pain != null },
        )
    }

    val data: StateFlow<DashboardData> = combine(range, measure) { r, m -> r to m }
        .flatMapLatest { (r, m) ->
            val sinceMs = r.days?.let { clock.millis() - it * 24 * 60 * 60 * 1000 } ?: 0L
            combine(
                db.scheduledPromptDao().concludedPromptsSinceFlow(sinceMs),
                db.categoryDao().allFlow(),
            ) { prompts, categories ->
                aggregate(prompts, categories.associate { it.id to it.label }, m)
            }
        }
        // Aggregating the whole range ("All" is every answer ever) is too much for the main thread.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardData())

    private fun aggregate(
        prompts: List<PromptWithSample>,
        labels: Map<Long, String>,
        measure: Measure,
    ): DashboardData {
        val zone = clock.zone
        val answered = prompts.filter { it.prompt.status == PromptStatus.ANSWERED && it.sample != null }
        val samples = answered.map { it.prompt to it.sample!!.sample }

        val days = samples
            .groupBy { samplingDate(it.first, zone) }
            .map { (date, rows) ->
                DayMood(
                    date = date,
                    valence = rows.map { it.second.valence.toDouble() }.average(),
                    arousal = rows.map { it.second.arousal.toDouble() }.average(),
                    n = rows.size,
                )
            }
            .sortedBy { it.date }

        val withPain = samples.filter { it.second.pain != null }
        val painDays = withPain
            .groupBy { samplingDate(it.first, zone) }
            .map { (date, rows) -> DayPain(date, rows.map { it.second.pain!!.toDouble() }.average(), rows.size) }
            .sortedBy { it.date }
        val painByLevel = withPain
            .groupBy { it.second.pain!! }
            .map { (level, rows) -> PainLevelMood(level, rows.map { it.second.valence.toDouble() }.average(), rows.size) }
            .sortedBy { it.level }

        // Breakdowns of the selected measure; samples lacking it are left out.
        val measured = samples.mapNotNull { (p, s) -> measure.of(s)?.let { Triple(p, s, it) } }

        val hours = measured
            .groupBy { ZonedDateTime.ofInstant(Instant.ofEpochMilli(it.first.scheduledAtEpochMs), zone).hour }
            .map { (hour, rows) -> HourMood(hour, rows.map { it.third }.average(), rows.size) }
            .sortedBy { it.hour }

        fun byCategory(pairs: List<Pair<Long, Double>>) =
            pairs
                .groupBy({ it.first }, { it.second })
                .mapNotNull { (id, values) ->
                    labels[id]?.let { label -> CategoryMood(label, values.average(), values.size) }
                }
                .sortedByDescending { it.value }

        val activityPairs = answered.flatMap { row ->
            val value = measure.of(row.sample!!.sample) ?: return@flatMap emptyList()
            row.sample.activityIds.map { it to value }
        }

        val emotionPairs = answered.flatMap { row ->
            val value = measure.of(row.sample!!.sample) ?: return@flatMap emptyList()
            row.sample.emotionIds.map { it to value }
        }
        val emotionShares = answered
            .flatMap { it.sample!!.emotionIds.distinct() }
            .groupingBy { it }.eachCount()
            .mapNotNull { (id, n) -> labels[id]?.let { EmotionShare(it, n, n.toDouble() / answered.size) } }
            .sortedWith(compareByDescending<EmotionShare> { it.n }.thenBy { it.label })

        return DashboardData(
            measure = measure,
            days = days,
            painDays = painDays,
            painByLevel = painByLevel,
            emotionShares = emotionShares,
            hours = hours,
            byActivity = byCategory(activityPairs),
            byLocation = byCategory(measured.mapNotNull { (_, s, v) -> s.locationId?.let { it to v } }),
            bySocial = byCategory(measured.mapNotNull { (_, s, v) -> s.socialId?.let { it to v } }),
            byEmotion = byCategory(emotionPairs),
            answered = answered.size,
            missed = prompts.count { it.prompt.status == PromptStatus.MISSED },
        )
    }

    /**
     * The sampling day a prompt belongs to. Uses the stored day rather than the
     * calendar date so that with an AM end time a 00:30 sample charts under the
     * day it started, not the next one.
     */
    private fun samplingDate(prompt: ScheduledPromptEntity, zone: ZoneId): LocalDate =
        runCatching { LocalDate.parse(prompt.localDate) }.getOrElse {
            ZonedDateTime.ofInstant(Instant.ofEpochMilli(prompt.scheduledAtEpochMs), zone)
                .toLocalDate()
        }

    companion object {
        val Factory = graphViewModelFactory { graph -> DashboardViewModel(graph.database, graph.settingsRepository) }
    }
}
