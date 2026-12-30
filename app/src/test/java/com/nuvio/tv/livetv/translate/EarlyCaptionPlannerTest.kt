package com.nuvio.tv.livetv.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EarlyCaptionPlannerTest {
    private var nowUs = 0L
    private val shown = mutableListOf<Pair<Long, String?>>()
    private val planner = EarlyCaptionPlanner { shown += nowUs / 100_000L to it?.translated }

    /** Plays from [fromMs] to [toMs] with [aheadMs] downloaded; answers requests after [latencyMs]. */
    private fun play(
        captions: List<Pair<Long, String>>, toMs: Long, aheadMs: Long, leadMs: Long,
        latencyMs: Long = 800L, answer: (String) -> String? = { "中$it" },
    ): Int {
        val waiting = ArrayDeque(captions)
        val running = mutableListOf<Triple<Long, Int, String?>>()
        var requests = 0
        for (ms in 0L..toMs step 100L) {
            nowUs = ms * 1_000L
            while (waiting.isNotEmpty() && waiting.first().first <= ms + aheadMs) {
                val (at, text) = waiting.removeFirst()
                planner.onCaption(text, at * 1_000L)
            }
            running.filter { it.first <= ms }.forEach { planner.onTranslated(it.second, it.third) }
            running.removeAll { it.first <= ms }
            planner.advance(nowUs, nowUs + aheadMs * 1_000L) { leadMs * 1_000L }
            while (true) {
                val item = planner.nextToTranslate(nowUs) ?: break
                requests++
                running += Triple(ms + latencyMs, item.id, answer(item.source))
            }
        }
        return requests
    }

    private val two = listOf(10_000L to "This is the first sentence.", 13_000L to "And here comes the second.", 16_000L to "")

    @Test
    fun sentencesAreShownTheLeadBeforeTheirCaption() {
        assertEquals(2, play(two, 30_000L, aheadMs = 15_000L, leadMs = 5_000L))
        assertEquals(
            listOf(50L to "中This is the first sentence.", 80L to "中And here comes the second."),
            shown.take(2),
        )
        assertNull(shown.last().second)
    }

    @Test
    fun withLittleDownloadedAheadLinesComeAsSoonAsTheyCan() {
        play(two, 30_000L, aheadMs = 1_000L, leadMs = 5_000L)
        // Known at 9 s, back from the translator 0.8 s later.
        assertEquals(98L to "中This is the first sentence.", shown.first())
        assertEquals(3, shown.size)
    }

    @Test
    fun aFailedTranslationShowsTheOriginalInItsPlace() {
        play(two, 30_000L, aheadMs = 15_000L, leadMs = 5_000L, answer = { null })
        assertEquals(listOf(50L to "", 80L to ""), shown.take(2))
    }

    @Test
    fun anAnswerThatNeverComesDoesNotBlockTheNextSentences() {
        play(two, 60_000L, aheadMs = 15_000L, leadMs = 5_000L, latencyMs = 100_000L)
        assertEquals(listOf<String?>("", "", null), shown.map { it.second })
    }

    @Test
    fun musicNotesAreNotSent() {
        assertEquals(0, play(listOf(5_000L to "♪ ♪", 9_000L to ""), 20_000L, aheadMs = 10_000L, leadMs = 5_000L))
        assertTrue(shown.isEmpty())
    }

    @Test
    fun resetForgetsWhatWasPlanned() {
        planner.onCaption("This is the first sentence.", 10_000_000L)
        planner.advance(0L, 15_000_000L) { 5_000_000L }
        planner.reset()
        assertNull(planner.nextToTranslate(4_900_000L))
        planner.advance(9_000_000L, 24_000_000L) { 5_000_000L }
        assertTrue(shown.isEmpty())
    }

    @Test
    fun aSentenceThatKeepsHangingIsStillShownAfterALittleLonger() {
        // Typed word by word, then nothing but words that need the next one.
        val captions = listOf(5_000L to "AND", 5_300L to "AND FOR", 5_600L to "AND FOR THE", 5_900L to "AND FOR THE NEW")
        play(captions, 12_000L, aheadMs = 0L, leadMs = 0L)
        assertEquals("中AND FOR THE NEW", shown.first().second)
        // 3 s and the extra 1.5 s after it began, plus the translation.
        assertTrue(shown.first().first in 90L..105L)
    }
}
