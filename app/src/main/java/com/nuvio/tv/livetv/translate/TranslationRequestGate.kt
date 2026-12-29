package com.nuvio.tv.livetv.translate

/**
 * Decides when the next caption goes to the translation API. Pure Kotlin, single-threaded: call it
 * only from the caption thread, with a clock that never goes back.
 *
 * One request runs at a time and is never dropped for a newer caption: a started request is billed
 * anyway, and live captions change faster than the API answers. Captions that arrive meanwhile
 * replace each other, so only the newest one is sent next.
 */
internal class TranslationRequestGate(
    private val minStartIntervalMs: Long = 1_200L,
) {
    /** The newest caption that has not been sent yet. */
    var waiting: String? = null
        private set
    private var inFlight: String? = null
    private var dueAtMs: Long? = null
    private var lastStartMs: Long? = null
    private var lastSent = ""

    /** Queues [text] as the newest caption. Returns how long to wait before [take], or null for no timer. */
    fun offer(text: String, nowMs: Long): Long? {
        if (text == inFlight) {
            clearWaiting()
            return null
        }
        if (text != waiting) {
            val previous = waiting ?: lastSent
            val settledMs = nowMs + LiveSubtitleTextPipeline.computeDebounceMs(previous, text)
            // Only a caption that grows word by word is held to the interval; a new one goes right away.
            val earliestMs = lastStartMs?.plus(minStartIntervalMs)
                ?.takeIf { LiveSubtitleTextPipeline.isRollingContinuation(previous, text) }
            val candidateMs = maxOf(settledMs, earliestMs ?: settledMs)
            // A newer caption may bring the send forward, never push it back: nonstop speech still gets sent.
            dueAtMs = minOf(dueAtMs ?: candidateMs, candidateMs)
            waiting = text
        }
        return waitMs(nowMs)
    }

    /** The caption to send now, or null when nothing is due. The caller must call [finished] afterwards. */
    fun take(nowMs: Long): String? {
        val text = waiting ?: return null
        if (inFlight != null || nowMs < (dueAtMs ?: nowMs)) return null
        clearWaiting()
        inFlight = text
        lastSent = text
        lastStartMs = nowMs
        return text
    }

    /** The running request ended. Returns how long to wait before [take], or null when nothing is queued. */
    fun finished(nowMs: Long): Long? {
        inFlight = null
        return waitMs(nowMs)
    }

    /** Forgets the queued caption; a running request keeps its slot. */
    fun clearWaiting() {
        waiting = null
        dueAtMs = null
    }

    private fun waitMs(nowMs: Long): Long? {
        if (waiting == null || inFlight != null) return null
        return ((dueAtMs ?: nowMs) - nowMs).coerceAtLeast(0L)
    }
}
