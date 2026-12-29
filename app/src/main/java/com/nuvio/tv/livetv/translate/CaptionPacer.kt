package com.nuvio.tv.livetv.translate

/**
 * Keeps translated captions on screen long enough to read. Pure Kotlin, single-threaded: call it only
 * from the caption thread, with a clock that never goes back.
 *
 * A translation shows up later than the caption it belongs to, so it can't disappear with that caption.
 * Each line stays for its reading time and then until the next line is ready, or [LINGER_MS] after the
 * channel cleared its caption. Calls return how long to wait before [tick], or null for no timer.
 */
internal class CaptionPacer<T : Any>(private val display: (T?) -> Unit) {
    private class Entry<T>(val line: T, val readMs: Long)

    private val queue = ArrayDeque<Entry<T>>()
    private var holdUntilMs = 0L
    private var clearedAtMs: Long? = null

    /** True while one of the lines given to [offer] is on screen. */
    var showing = false
        private set

    /** Shows [line] as soon as the one on screen has been readable for its time. */
    fun offer(line: T, readMs: Long, replacesQueued: Boolean, nowMs: Long): Long? {
        if (replacesQueued) queue.clear()
        // Speech is outrunning the reader: skip the oldest line instead of falling further behind.
        while (queue.size >= MAX_QUEUED) queue.removeFirst()
        queue.addLast(Entry(line, readMs))
        return tick(nowMs)
    }

    fun sourceActive() {
        clearedAtMs = null
    }

    fun sourceCleared(nowMs: Long): Long? {
        if (clearedAtMs == null) clearedAtMs = nowMs
        return tick(nowMs)
    }

    fun tick(nowMs: Long): Long? {
        if (queue.isNotEmpty() && (!showing || nowMs >= holdUntilMs)) {
            val next = queue.removeFirst()
            showing = true
            holdUntilMs = nowMs + next.readMs
            display(next.line)
        }
        if (!showing) return null
        if (queue.isNotEmpty()) return holdUntilMs - nowMs
        val hideAtMs = maxOf(holdUntilMs, (clearedAtMs ?: return null) + LINGER_MS)
        if (nowMs < hideAtMs) return hideAtMs - nowMs
        showing = false
        display(null)
        return null
    }

    /** How long until a line offered now would be shown. */
    fun busyMs(nowMs: Long): Long =
        if (!showing) 0L else (holdUntilMs - nowMs).coerceAtLeast(0L) + queue.sumOf { it.readMs }

    /** Forgets everything without touching the screen. */
    fun reset() {
        queue.clear()
        showing = false
        holdUntilMs = 0L
        clearedAtMs = null
    }

    companion object {
        const val LINGER_MS = 4_000L
        const val MAX_QUEUED = 2
    }
}
