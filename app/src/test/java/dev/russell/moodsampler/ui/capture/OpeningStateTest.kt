package dev.russell.moodsampler.ui.capture

import com.google.common.truth.Truth.assertThat
import dev.russell.moodsampler.data.SkipReason
import dev.russell.moodsampler.data.db.PromptStatus
import dev.russell.moodsampler.data.db.ScheduledPromptEntity
import org.junit.Test

class OpeningStateTest {

    private val expiry = 1_200_000L

    private fun state(status: PromptStatus, now: Long, startedAt: Long? = null, skipReason: String? = null) =
        openingState(
            ScheduledPromptEntity(
                id = 1, scheduledAtEpochMs = 0, localDate = "2026-08-15", windowIndex = 0,
                status = status, notifiedAtEpochMs = 0, skipReason = skipReason,
            ),
            expiresAtMs = expiry, startedAtMs = startedAt, nowMs = now,
        )

    @Test
    fun `a live prompt opens until it expires`() {
        assertThat(state(PromptStatus.NOTIFIED, now = 1_000)).isEqualTo(CaptureUiState.Answerable)
        assertThat(state(PromptStatus.NOTIFIED, now = expiry + 1)).isEqualTo(CaptureUiState.Expired)
    }

    @Test
    fun `a missed prompt never opens fresh`() {
        assertThat(state(PromptStatus.MISSED, now = expiry + 1)).isEqualTo(CaptureUiState.Expired)
        assertThat(state(PromptStatus.MISSED, now = 1_000)).isEqualTo(CaptureUiState.Expired)
    }

    @Test
    fun `a form restored after process death comes back within the grace`() {
        val afterExpiry = expiry + 60_000
        assertThat(state(PromptStatus.MISSED, afterExpiry, startedAt = 1_000)).isEqualTo(CaptureUiState.Answerable)
        assertThat(state(PromptStatus.NOTIFIED, afterExpiry, startedAt = 1_000)).isEqualTo(CaptureUiState.Answerable)
        assertThat(state(PromptStatus.MISSED, expiry + 6 * 60_000, startedAt = 1_000)).isEqualTo(CaptureUiState.Expired)
    }

    @Test
    fun `a skipped, cancelled or answered prompt stays closed`() {
        assertThat(state(PromptStatus.MISSED, expiry + 1, startedAt = 1_000, skipReason = SkipReason.NOTIFICATION))
            .isEqualTo(CaptureUiState.Expired)
        assertThat(state(PromptStatus.CANCELLED, 1_000, startedAt = 500)).isEqualTo(CaptureUiState.Expired)
        assertThat(state(PromptStatus.ANSWERED, 1_000, startedAt = 500)).isEqualTo(CaptureUiState.AlreadyAnswered)
    }
}
