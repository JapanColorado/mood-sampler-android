package dev.russell.moodsampler.scheduling

/**
 * Until when a prompt takes an answer. Expired prompts can't be answered late, but an answer
 * already under way when the prompt expires gets [GRACE_MS] to be finished and saved.
 */
object AnswerWindow {
    const val GRACE_MS = 5 * 60_000L

    /** @param startedAtMs when something was first entered on the form; null while it is untouched. */
    fun closesAt(expiresAtMs: Long, startedAtMs: Long?): Long =
        if (startedAtMs != null && startedAtMs <= expiresAtMs) expiresAtMs + GRACE_MS else expiresAtMs

    fun isOpen(nowMs: Long, expiresAtMs: Long, startedAtMs: Long?): Boolean =
        nowMs <= closesAt(expiresAtMs, startedAtMs)
}
