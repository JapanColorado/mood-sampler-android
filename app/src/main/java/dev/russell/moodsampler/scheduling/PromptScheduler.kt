package dev.russell.moodsampler.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.russell.moodsampler.data.SkipReason
import dev.russell.moodsampler.data.db.AppDatabase
import dev.russell.moodsampler.data.db.PromptStatus
import dev.russell.moodsampler.data.db.ScheduledPromptEntity
import dev.russell.moodsampler.data.settings.OnboardingGate
import dev.russell.moodsampler.data.settings.SettingsRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * AlarmManager orchestration around the pure [ScheduleGenerator].
 *
 * Only one prompt alarm is armed at a time (the next PENDING prompt), plus one
 * expiry alarm per live notification. Every entry point (app launch, alarm
 * fire, boot, time change, settings change) funnels through the idempotent
 * [ensureScheduled], which keeps the schedule ~2 days deep with no background
 * jobs.
 *
 * Days here are *sampling* days, not calendar days: with an AM end time the
 * span that started yesterday morning is still the current day at 00:30, so
 * generation keys off [SamplingConfig.samplingDayFor].
 *
 * Wall-clock times are always resolved in the phone's current time zone
 * ([clock] should be [DeviceClock]). Prompts are stored as instants, so when
 * the phone changes zone the already-drawn ones would land at the wrong local
 * hours; [ensureScheduled] notices the zone no longer matches the one the
 * schedule was generated in and redraws the future in the new zone.
 */
class PromptScheduler(
    private val context: Context,
    private val db: AppDatabase,
    private val settings: SettingsRepository,
    private val generator: ScheduleGenerator,
    private val notifier: PromptNotifier,
    private val clock: Clock,
    /** Null (tests) means "always ready". */
    private val onboardingGate: OnboardingGate? = null,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val dao get() = db.scheduledPromptDao()
    private val mutex = Mutex()

    suspend fun ensureScheduled(): Unit = mutex.withLock {
        // A fresh install draws no prompts until onboarding has asked for
        // permissions — otherwise it would rack up MISSED rows nobody could answer.
        if (onboardingGate?.isDone() == false) return@withLock
        sweepOverdueLocked()
        val config = settings.current().toSamplingConfig()
        val now = clock.instant()
        if (zoneChanged()) {
            regenerateFutureLocked(config, now)
            return@withLock
        }
        val today = currentSamplingDay(config)
        if (!dao.hasDate(today.toString())) generateInto(today, config, onlyAfter = now)
        val tomorrow = today.plusDays(1)
        if (!dao.hasDate(tomorrow.toString())) generateInto(tomorrow, config, onlyAfter = null)
        armNextLocked(now)
    }

    /**
     * Alarm fired for [promptId]: notify if it is still PENDING, then roll the chain.
     * A prompt that can't be shown (notifications off) is recorded as undelivered —
     * CANCELLED, so it doesn't count as missed — instead of waiting out its expiry.
     */
    suspend fun onPromptAlarmFired(promptId: Long) {
        val config = settings.current().toSamplingConfig()
        val now = clock.instant()
        val deliverable = notifier.canPost()
        // Both updates only touch a PENDING row: a stale alarm for a cancelled or answered prompt does nothing.
        val updated = mutex.withLock {
            if (deliverable) dao.markNotified(promptId, now.toEpochMilli()) else dao.markUndelivered(promptId, SkipReason.UNDELIVERED)
        }
        if (deliverable && updated == 1) {
            val expiresAt = now.plusSeconds(config.expiryMinutes * 60L)
            if (postNotification(promptId, now, expiresAt)) {
                armExpiryAlarm(promptId, expiresAt)
            } else {
                mutex.withLock { dao.markUndelivered(promptId, SkipReason.UNDELIVERED) }
            }
        }
        ensureScheduled()
    }

    /** Expiry alarm fired: if still unanswered, record the miss honestly. */
    suspend fun onExpiryAlarmFired(promptId: Long) {
        val missed = mutex.withLock { dao.markMissedIfNotified(promptId) }
        if (missed == 1) clearPrompt(promptId)
    }

    /** Capture saved: clear the notification and its expiry alarm. */
    fun onPromptAnswered(promptId: Long) {
        alarmManager.cancel(expiryPendingIntent(promptId))
        clearPrompt(promptId)
    }

    /**
     * "Remind me in 5 min": hide the notification and re-post it later. The
     * prompt stays NOTIFIED and its expiry alarm is untouched — snoozing never
     * buys extra time, it only quiets the phone.
     */
    suspend fun onSnoozeRequested(promptId: Long) {
        val prompt = dao.getById(promptId)?.takeIf { it.status == PromptStatus.NOTIFIED }
        if (prompt == null) {
            notifier.cancel(promptId)
            return
        }
        val now = clock.instant()
        val expiresAt = expiryOf(prompt)
        if (!SnoozePolicy.canSnooze(now.toEpochMilli(), expiresAt.toEpochMilli())) {
            // Offered while there was time, but tapped too late for a reminder to land before
            // the expiry. Hiding the prompt now would lose it, so keep it up, quietly and
            // without the action.
            postNotification(promptId, now, expiresAt, quiet = true)
            return
        }
        notifier.cancel(promptId)
        setExactOrWindow(now.plusMillis(SnoozePolicy.SNOOZE_MS), reshowPendingIntent(promptId))
    }

    /** Snooze elapsed: re-post the notification if the prompt is still answerable. */
    suspend fun onSnoozeElapsed(promptId: Long) {
        val prompt = dao.getById(promptId) ?: return
        if (prompt.status != PromptStatus.NOTIFIED) return
        val expiresAt = expiryOf(prompt)
        val now = clock.instant()
        if (now.isBefore(expiresAt)) postNotification(promptId, now, expiresAt)
    }

    private suspend fun expiryOf(prompt: ScheduledPromptEntity): Instant =
        Instant.ofEpochMilli(prompt.notifiedAtEpochMs ?: prompt.scheduledAtEpochMs)
            .plusSeconds(settings.current().expiryMinutes * 60L)

    /** @return false when the notification could not be shown. */
    private fun postNotification(promptId: Long, now: Instant, expiresAt: Instant, quiet: Boolean = false): Boolean {
        val snooze = if (SnoozePolicy.canSnooze(now.toEpochMilli(), expiresAt.toEpochMilli())) {
            actionPendingIntent(promptId, AlarmReceiver.ACTION_SNOOZE, KIND_ACTION_SNOOZE)
        } else {
            null
        }
        return notifier.showPrompt(
            promptId = promptId,
            nowMs = now.toEpochMilli(),
            expiresAtMs = expiresAt.toEpochMilli(),
            snoozeIntent = snooze,
            skipIntent = actionPendingIntent(promptId, AlarmReceiver.ACTION_SKIP, KIND_ACTION_SKIP),
            quiet = quiet,
        )
    }

    /** Notification gone plus any pending re-show; the expiry alarm is the caller's business. */
    private fun clearPrompt(promptId: Long) {
        alarmManager.cancel(reshowPendingIntent(promptId))
        notifier.cancel(promptId)
    }

    /**
     * User declined the prompt on purpose. Recorded as MISSED (so response rates
     * stay honest) with [reason] attached; the expiry alarm and notification go away.
     */
    suspend fun onPromptSkipped(promptId: Long, reason: String) {
        val skipped = mutex.withLock { dao.markSkipped(promptId, reason) }
        if (skipped == 1) {
            alarmManager.cancel(expiryPendingIntent(promptId))
            clearPrompt(promptId)
        }
    }

    /** Sampling settings changed: drop the stale future schedule and regenerate. */
    suspend fun onConfigChanged(): Unit = mutex.withLock {
        sweepOverdueLocked()
        regenerateFutureLocked(settings.current().toSamplingConfig(), clock.instant())
    }

    /**
     * The database was replaced wholesale (backup restore). Alarms and
     * notifications on this phone refer to prompts that may no longer exist, so
     * clear everything live and redraw the future under the current settings.
     */
    suspend fun onDataReplaced(): Unit = mutex.withLock {
        alarmManager.cancel(promptPendingIntent(0))
        notifier.cancelAll()
        // Imported NOTIFIED rows can't be answered here: their notification is gone.
        // One whose expiry had already passed was missed where it was shown; one still
        // inside its expiry was cut short by the restore, so it isn't counted as missed.
        val nowMs = clock.instant().toEpochMilli()
        val expiryMs = settings.current().expiryMinutes * 60_000L
        val live = dao.allNotified()
        live.forEach {
            alarmManager.cancel(expiryPendingIntent(it.id))
            alarmManager.cancel(reshowPendingIntent(it.id))
        }
        val (expired, cutShort) = live.partition { (it.notifiedAtEpochMs ?: it.scheduledAtEpochMs) + expiryMs <= nowMs }
        if (expired.isNotEmpty()) dao.markMissed(expired.map { it.id })
        cutShort.forEach { dao.markUndelivered(it.id, SkipReason.UNDELIVERED) }
        // Imported PENDING rows already due were never shown on this phone (and may have
        // been answered on the old one after the backup): not delivered rather than missed.
        dao.markPastPendingUndelivered(nowMs, SkipReason.UNDELIVERED)
        sweepOverdueLocked()
        regenerateFutureLocked(settings.current().toSamplingConfig(), clock.instant())
    }

    /**
     * Drop every not-yet-fired prompt and redraw today's remainder plus
     * tomorrow in the phone's current zone. Live (NOTIFIED) prompts keep
     * running out their expiry untouched.
     */
    private suspend fun regenerateFutureLocked(config: SamplingConfig, now: Instant) {
        dao.cancelFuturePending(now.toEpochMilli())
        val today = currentSamplingDay(config)
        generateInto(today, config, onlyAfter = now)
        generateInto(today.plusDays(1), config, onlyAfter = null)
        settings.setScheduleZoneId(clock.zone.id)
        armNextLocked(now)
    }

    /**
     * True when the phone's zone differs from the one the schedule was last
     * generated in. A first run (nothing recorded yet) just adopts the phone's
     * zone without redrawing.
     */
    private suspend fun zoneChanged(): Boolean {
        val current = clock.zone.id
        val previous = settings.scheduleZoneId() ?: run {
            settings.setScheduleZoneId(current)
            return false
        }
        return previous != current
    }

    /** Debug-only: schedule a real prompt shortly from now to exercise the full pipeline. */
    suspend fun debugFireIn(seconds: Long) {
        val config = settings.current().toSamplingConfig()
        val now = clock.instant()
        val id = mutex.withLock {
            dao.insert(
                ScheduledPromptEntity(
                    scheduledAtEpochMs = now.plusSeconds(seconds).toEpochMilli(),
                    localDate = currentSamplingDay(config).toString(),
                    windowIndex = DEBUG_WINDOW_INDEX,
                    status = PromptStatus.PENDING,
                )
            )
        }
        ensureScheduled()
        // ensureScheduled arms the earliest pending prompt, which is this one.
        check(id > 0)
    }

    /** The sampling day now falls in — the previous date while inside an AM tail. */
    private fun currentSamplingDay(config: SamplingConfig): LocalDate =
        config.samplingDayFor(LocalDateTime.now(clock))

    /** Mark overdue rows MISSED so stats stay honest even if alarms never fired. */
    private suspend fun sweepOverdueLocked() {
        val nowMs = clock.instant().toEpochMilli()
        val config = settings.current().toSamplingConfig()

        // PENDING prompts whose fire time passed without the alarm running
        // (device off, alarm revoked). Grace period avoids racing an in-flight alarm.
        val stalePending = dao.overduePending(nowMs - fireGraceMs())
        if (stalePending.isNotEmpty()) dao.markMissed(stalePending.map { it.id })

        // NOTIFIED prompts whose expiry alarm was delayed/lost.
        val expiryMs = config.expiryMinutes * 60_000L
        val staleNotified = dao.overdueNotified(nowMs - expiryMs)
        if (staleNotified.isNotEmpty()) {
            dao.markMissed(staleNotified.map { it.id })
            staleNotified.forEach { notifier.cancel(it.id) }
        }
    }

    private suspend fun generateInto(date: LocalDate, config: SamplingConfig, onlyAfter: Instant?) {
        // Keep clear of prompts already fired or still due around this day: after a mid-day
        // redraw, a new prompt must not land within the minimum gap of one shown earlier.
        val dayStart = date.atStartOfDay(clock.zone).toInstant()
        val keepClearOf = dao.standingPromptTimes(
            dayStart.minus(Duration.ofDays(1)).toEpochMilli(),
            dayStart.plus(Duration.ofDays(3)).toEpochMilli(),
        ).map(Instant::ofEpochMilli)
        val generated = generator.generateDay(date, clock.zone, config, keepClearOf, onlyAfter)
        val prompts = rowsForDay(generated, onlyAfter, dayHasRows = { dao.hasDate(date.toString()) })
        if (prompts.isNotEmpty()) dao.insertAll(prompts)
    }

    private suspend fun armNextLocked(now: Instant) {
        // From the sweep's cutoff, not from now: a prompt that came due a moment ago
        // and whose alarm hasn't been delivered yet must keep its alarm (re-armed in
        // the past it fires at once). Arming the following prompt instead would
        // replace the single alarm slot and silently turn this one into a miss.
        val next = dao.nextPending(now.toEpochMilli() - fireGraceMs()) ?: run {
            alarmManager.cancel(promptPendingIntent(0))
            return
        }
        setExactOrWindow(Instant.ofEpochMilli(next.scheduledAtEpochMs), promptPendingIntent(next.id))
    }

    /**
     * How long past its fire time a PENDING prompt still counts as in flight. Without
     * exact-alarm access (API 31–32) the alarm may arrive up to [INEXACT_WINDOW_MS]
     * late, so the sweep must not call it missed before that.
     */
    private fun fireGraceMs(): Long =
        if (alarmManager.canScheduleExactAlarms()) FIRE_GRACE_MS else INEXACT_WINDOW_MS + FIRE_GRACE_MS

    private fun setExactOrWindow(at: Instant, pi: PendingIntent) {
        if (alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), pi)
        } else {
            // Exact-alarm access revoked (possible on API 31–32): degrade to a
            // ±10 min window — still random, still valid ESM.
            alarmManager.setWindow(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), INEXACT_WINDOW_MS, pi)
        }
    }

    private fun armExpiryAlarm(promptId: Long, at: Instant) {
        // Expiry needn't be exact; Doze delays are corrected by sweepOverdue.
        alarmManager.set(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), expiryPendingIntent(promptId))
    }

    /** Single slot: arming the next prompt replaces the previous alarm. */
    private fun promptPendingIntent(promptId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            RC_PROMPT,
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmReceiver.ACTION_PROMPT)
                .putExtra(AlarmReceiver.EXTRA_PROMPT_ID, promptId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Per-prompt request code: overlapping live notifications keep distinct expiry alarms. */
    private fun expiryPendingIntent(promptId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            promptId.toInt(),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmReceiver.ACTION_EXPIRE)
                .putExtra(AlarmReceiver.EXTRA_PROMPT_ID, promptId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Snooze re-show alarm; one per prompt, in its own request-code range. */
    private fun reshowPendingIntent(promptId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode(KIND_RESHOW, promptId),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmReceiver.ACTION_RESHOW)
                .putExtra(AlarmReceiver.EXTRA_PROMPT_ID, promptId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Notification action buttons (snooze / skip) broadcast back into [AlarmReceiver]. */
    private fun actionPendingIntent(promptId: Long, action: String, kind: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode(kind, promptId),
            Intent(context, AlarmReceiver::class.java)
                .setAction(action)
                .putExtra(AlarmReceiver.EXTRA_PROMPT_ID, promptId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Request codes: the prompt alarm uses [RC_PROMPT] and expiry alarms use the
     * bare prompt id (both predate v2 and must stay cancellable on upgraded
     * phones); everything newer lives in disjoint ranges so `dumpsys alarm`
     * stays readable and nothing can ever collide.
     */
    private fun requestCode(kind: Int, promptId: Long): Int = kind * KIND_STRIDE + (promptId % KIND_STRIDE).toInt()

    companion object {
        private const val RC_PROMPT = 1
        private const val KIND_STRIDE = 10_000_000
        private const val KIND_RESHOW = 1
        private const val KIND_ACTION_SNOOZE = 2
        private const val KIND_ACTION_SKIP = 3
        private const val FIRE_GRACE_MS = 90_000L
        private const val INEXACT_WINDOW_MS = 10 * 60_000L
        const val DEBUG_WINDOW_INDEX = 99
    }
}

/**
 * The rows to insert for one freshly drawn sampling day. With [onlyAfter], only the
 * prompts still ahead become PENDING.
 *
 * If none are ahead and the day has no rows yet (onboarding finished, or the phone
 * came back, after the day's last window), the drawn prompts are stored as CANCELLED
 * so the day counts as generated. Otherwise every later [PromptScheduler.ensureScheduled]
 * would see the day as missing and redraw it, and redrawing until a draw happens to
 * land in the future biases prompts toward the end of the day.
 */
internal suspend fun rowsForDay(
    generated: List<GeneratedPrompt>,
    onlyAfter: Instant?,
    dayHasRows: suspend () -> Boolean,
): List<ScheduledPromptEntity> {
    fun row(p: GeneratedPrompt, status: PromptStatus) = ScheduledPromptEntity(
        scheduledAtEpochMs = p.fireAt.toEpochMilli(),
        localDate = p.localDate.toString(),
        windowIndex = p.windowIndex,
        status = status,
    )
    val ahead = generated.filter { onlyAfter == null || it.fireAt.isAfter(onlyAfter) }
    if (ahead.isNotEmpty()) return ahead.map { row(it, PromptStatus.PENDING) }
    if (generated.isEmpty() || dayHasRows()) return emptyList()
    return generated.map { row(it, PromptStatus.CANCELLED) }
}
