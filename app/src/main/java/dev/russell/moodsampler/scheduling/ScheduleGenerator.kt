package dev.russell.moodsampler.scheduling

import dev.russell.moodsampler.scheduling.SamplingConfig.Companion.MINUTES_PER_DAY
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.random.Random

data class GeneratedPrompt(
    val windowIndex: Int,
    val fireAt: Instant,
    /** Sampling day the prompt belongs to — a past-midnight prompt keeps the day that started it. */
    val localDate: LocalDate,
)

/**
 * Stratified-random prompt time generation — pure JVM code, no Android imports.
 *
 * The waking span [dayStart, dayStart + spanMinutes) is split into
 * `windowsPerDay` equal windows and one instant is drawn uniformly within each
 * window. The span may run past midnight (an AM `dayEnd` such as 09:00–01:00);
 * its tail then fires on the next calendar date while still belonging to this
 * sampling day.
 *
 * The whole day is rejection-sampled until all adjacent gaps are >= minGapMinutes,
 * and until every prompt that will actually be scheduled (after `onlyAfter`) is at
 * least that far from the prompts already on the schedule (`keepClearOf`). The
 * rejection makes moments within minGapMinutes of a window boundary slightly less
 * likely than the rest of the window (at most about minGap / window length less),
 * a deliberate trade for never firing two prompts back to back. After
 * [MAX_ATTEMPTS] the constraints are relaxed rather than looping forever on
 * degenerate configs: the adjacent gap is dropped, and prompts that would land
 * too close to an existing one are left out.
 */
class ScheduleGenerator(private val random: Random = Random.Default) {

    /**
     * @param keepClearOf instants of prompts already on the schedule (fired or pending);
     *   new prompts after [onlyAfter] keep at least minGapMinutes from each of them.
     * @param onlyAfter prompts at or before this instant are dropped by the caller, so
     *   they needn't keep clear of anything.
     */
    fun generateDay(
        date: LocalDate,
        zone: ZoneId,
        config: SamplingConfig,
        keepClearOf: List<Instant> = emptyList(),
        onlyAfter: Instant? = null,
    ): List<GeneratedPrompt> {
        require(config.windowsPerDay >= 1) { "windowsPerDay must be >= 1" }
        val startMin = config.dayStart.toSecondOfDay() / 60
        val spanMinutes = config.spanMinutes
        // Never ask for more windows than there are minutes to draw from.
        val windows = config.windowsPerDay.coerceAtMost(spanMinutes)

        // Wall-clock materialization keeps DST days correct: the local time
        // is resolved to a real instant on the date it actually falls on,
        // which for a past-midnight offset is the day after [date].
        fun fireAt(offset: Int): Instant {
            val absoluteMinute = startMin + offset
            return date
                .plusDays((absoluteMinute / MINUTES_PER_DAY).toLong())
                .atTime(LocalTime.ofSecondOfDay((absoluteMinute % MINUTES_PER_DAY) * 60L))
                .atZone(zone)
                .toInstant()
        }
        val gap = Duration.ofMinutes(config.minGapMinutes.toLong())
        fun clearOfExisting(offset: Int): Boolean {
            val at = fireAt(offset)
            if (onlyAfter != null && !at.isAfter(onlyAfter)) return true
            return keepClearOf.none { Duration.between(it, at).abs() < gap }
        }

        val accepted = generateMinuteOffsets(spanMinutes, windows, config.minGapMinutes) { offsets ->
            keepClearOf.isEmpty() || offsets.all(::clearOfExisting)
        }
        val prompts = (accepted ?: drawOffsets(spanMinutes, windows)).mapIndexed { windowIndex, offset ->
            GeneratedPrompt(windowIndex = windowIndex, fireAt = fireAt(offset), localDate = date)
        }
        if (accepted != null || keepClearOf.isEmpty()) return prompts
        return prompts.filter { p ->
            (onlyAfter != null && !p.fireAt.isAfter(onlyAfter)) || keepClearOf.none { Duration.between(it, p.fireAt).abs() < gap }
        }
    }

    /** One uniform minute offset per equal window, gaps >= minGap and [accept]ed; null when no draw satisfied both. */
    private fun generateMinuteOffsets(
        spanMinutes: Int,
        windows: Int,
        minGap: Int,
        accept: (List<Int>) -> Boolean,
    ): List<Int>? {
        repeat(MAX_ATTEMPTS) {
            val candidate = drawOffsets(spanMinutes, windows)
            if (candidate.zipWithNext().all { (a, b) -> b - a >= minGap } && accept(candidate)) return candidate
        }
        return null
    }

    private fun drawOffsets(spanMinutes: Int, windows: Int): List<Int> =
        List(windows) { w ->
            val windowStart = spanMinutes.toLong() * w / windows
            val windowEnd = spanMinutes.toLong() * (w + 1) / windows
            (windowStart + random.nextLong(windowEnd - windowStart)).toInt()
        }

    companion object {
        private const val MAX_ATTEMPTS = 50

        /** Expiry instant for a prompt fired at [fireAt]. */
        fun expiryAt(fireAt: Instant, config: SamplingConfig): Instant =
            fireAt.plus(Duration.ofMinutes(config.expiryMinutes.toLong()))
    }
}
