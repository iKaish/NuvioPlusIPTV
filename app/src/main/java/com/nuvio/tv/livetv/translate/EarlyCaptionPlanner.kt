package com.nuvio.tv.livetv.translate

/**
 * Plans captions that were read ahead of the picture: builds sentences, says which one to translate next,
 * and shows each one a chosen time before the channel would have shown it. Pure Kotlin, single-threaded;
 * all times are positions in the stream.
 */
internal class EarlyCaptionPlanner(private val display: (Line?) -> Unit) {
    /** [translated] is empty when the sentence could not be translated. */
    class Line(val source: String, val translated: String, val startUs: Long)

    class Item(
        val id: Int,
        val source: String,
        val startUs: Long,
        val endUs: Long,
        val leadUs: Long,
        /** Where the picture was when the whole sentence was known. */
        private val knownAtUs: Long,
    ) {
        val dueUs: Long get() = startUs - leadUs

        /** How long the translation has kept it from being shown. */
        fun waitedUs(positionUs: Long): Long = positionUs - maxOf(dueUs, knownAtUs)

        internal var sent = false
        internal var translated: String? = null
    }

    private val builder = CaptionSentenceBuilder()
    private val pacer = CaptionPacer(display)
    private val items = ArrayDeque<Item>()
    private var nextId = 0
    private var inFlight = 0

    /** When the last shown sentence was over, moved forward by its lead; null once the pacer knows. */
    private var shownUntilUs: Long? = null

    fun onCaption(text: String, timeUs: Long) = builder.onCaption(text, timeUs)

    /**
     * Moves on to [positionUs]. Captions are known up to [decodedToUs]. [leadUs] is how early to show a
     * sentence, given whether it was captioned word by word.
     */
    fun advance(positionUs: Long, decodedToUs: Long, leadUs: (Boolean) -> Long) {
        while (true) {
            val firstUs = builder.pendingStartUs ?: break
            val timeLeftUs = firstUs - leadUs(builder.pendingWordByWord) - positionUs
            add(builder.take(decodedToUs, timeLeftUs > SPLIT_TIME_US) ?: break, positionUs, leadUs)
        }
        val startUs = builder.pendingStartUs
        if (startUs != null && items.isEmpty()) {
            val waitedUs = minOf(decodedToUs - startUs, positionUs - startUs + leadUs(builder.pendingWordByWord))
            if (waitedUs >= MAX_WAIT_US) {
                builder.takePart(decodedToUs, force = waitedUs >= MAX_WAIT_US + EXTRA_WAIT_US)
                    ?.let { add(it, positionUs, leadUs) }
            }
        }

        val nowMs = positionUs / 1_000
        while (true) {
            val item = items.firstOrNull() ?: break
            if (positionUs < item.dueUs) break
            val translated = item.translated ?: if (item.waitedUs(positionUs) > GIVE_UP_US) "" else break
            items.removeFirst()
            if (item.sent && item.translated == null) inFlight--
            val readMs = LiveSubtitleTextPipeline.computeReadMs(translated.ifEmpty { item.source })
            pacer.sourceActive()
            pacer.offer(
                Line(item.source, translated, item.startUs),
                // Behind the speech: a little less reading time catches up without skipping a line.
                if (positionUs - item.dueUs > LATE_US) maxOf(readMs * 3 / 4, SHORTEST_MS) else readMs,
                false,
                nowMs,
            )
            shownUntilUs = item.endUs - item.leadUs
        }
        if (shownUntilUs?.let { positionUs >= it } == true) {
            shownUntilUs = null
            pacer.sourceCleared(nowMs)
        }
        pacer.tick(nowMs)
    }

    /** The next sentence to translate now, or null. The caller must answer with [onTranslated]. */
    fun nextToTranslate(positionUs: Long): Item? {
        val item = items.firstOrNull { !it.sent && it.translated == null } ?: return null
        val untilDueUs = item.dueUs - positionUs
        if (untilDueUs > SEND_AHEAD_US) return null
        // One at a time gives each request the previous translation as context; a second one runs when it is urgent.
        if (inFlight >= if (untilDueUs < URGENT_US) 2 else 1) return null
        item.sent = true
        inFlight++
        return item
    }

    /** [translated] is null when the request failed. */
    fun onTranslated(id: Int, translated: String?) {
        // An item that is gone gave its request slot back when it left.
        val item = items.firstOrNull { it.id == id } ?: return
        if (item.sent && item.translated == null) inFlight--
        item.translated = translated.orEmpty()
    }

    fun reset() {
        builder.reset()
        pacer.reset()
        items.clear()
        inFlight = 0
        shownUntilUs = null
    }

    private fun add(sentence: CaptionSentenceBuilder.Sentence, positionUs: Long, leadUs: (Boolean) -> Long) {
        // Music notes and the like say nothing.
        if (LiveSubtitleTextPipeline.isNonTranslatable(sentence.text)) return
        val item = Item(
            nextId++, sentence.text, sentence.startUs, sentence.endUs, leadUs(sentence.wordByWord), positionUs,
        )
        if (LiveSubtitleTextPipeline.isAlreadyChinese(sentence.text)) item.translated = ""
        items.addLast(item)
    }

    companion object {
        /** How long a sentence may keep the viewer waiting for its end before its first part is shown. */
        private const val MAX_WAIT_US = 3_000_000L

        /** How much longer when it can only be cut in a bad place, such as in the middle of a name. */
        private const val EXTRA_WAIT_US = 1_500_000L
        private const val SEND_AHEAD_US = 6_000_000L
        private const val URGENT_US = 1_500_000L
        private const val LATE_US = 2_000_000L
        private const val SHORTEST_MS = 1_300L

        /** A long sentence is split this long before it is due, even if its end is not known yet. */
        private const val SPLIT_TIME_US = 3_000_000L
        private const val GIVE_UP_US = 8_000_000L
    }
}
