package dev.russell.moodsampler.scheduling

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AnswerWindowTest {

    private val expiry = 1_000_000L
    private val graceEnd = expiry + AnswerWindow.GRACE_MS

    @Test
    fun `an untouched form closes at the expiry`() {
        assertThat(AnswerWindow.isOpen(expiry, expiry, startedAtMs = null)).isTrue()
        assertThat(AnswerWindow.isOpen(expiry + 1, expiry, startedAtMs = null)).isFalse()
    }

    @Test
    fun `an answer started in time may be saved until the grace ends`() {
        assertThat(AnswerWindow.isOpen(expiry + 1, expiry, startedAtMs = expiry - 60_000)).isTrue()
        assertThat(AnswerWindow.isOpen(graceEnd, expiry, startedAtMs = expiry)).isTrue()
        assertThat(AnswerWindow.isOpen(graceEnd + 1, expiry, startedAtMs = expiry - 60_000)).isFalse()
    }

    @Test
    fun `an answer started after the expiry gets no grace`() {
        assertThat(AnswerWindow.isOpen(expiry + 2, expiry, startedAtMs = expiry + 1)).isFalse()
    }
}
