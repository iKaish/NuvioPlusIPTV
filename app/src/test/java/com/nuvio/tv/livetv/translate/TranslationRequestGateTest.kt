package com.nuvio.tv.livetv.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationRequestGateTest {

    @Test
    fun newerCaptionsNeverPushTheSendBack() {
        val gate = TranslationRequestGate()
        assertEquals(180L, gate.offer("THE", 0L))
        assertEquals(80L, gate.offer("THE PRESIDENT", 100L))
        assertNull(gate.take(150L))
        assertEquals("THE PRESIDENT", gate.take(180L))
    }

    @Test
    fun onlyOneRequestRunsAndTheNewestCaptionIsNext() {
        val gate = TranslationRequestGate()
        gate.offer("ONE TWO", 0L)
        assertEquals("ONE TWO", gate.take(180L))
        assertNull(gate.offer("ONE TWO THREE", 300L))
        assertNull(gate.offer("ONE TWO THREE FOUR", 600L))
        assertNull(gate.take(1_300L))
        assertEquals(80L, gate.finished(1_300L))
        assertEquals("ONE TWO THREE FOUR", gate.take(1_380L))
        assertNull(gate.finished(2_000L))
    }

    @Test
    fun repeatedCaptionIsNotSentTwice() {
        val gate = TranslationRequestGate()
        gate.offer("HELLO THERE.", 0L)
        assertEquals("HELLO THERE.", gate.take(150L))
        assertNull(gate.offer("HELLO THERE.", 200L))
        assertNull(gate.finished(700L))
    }

    @Test
    fun newCaptionDoesNotWaitForTheInterval() {
        val gate = TranslationRequestGate()
        gate.offer("HELLO THERE.", 0L)
        gate.take(150L)
        gate.finished(500L)
        assertEquals(180L, gate.offer("Something else entirely", 600L))
    }

    @Test
    fun clearedCaptionIsNotSent() {
        val gate = TranslationRequestGate()
        gate.offer("HELLO THERE.", 0L)
        gate.clearWaiting()
        assertNull(gate.take(500L))
    }

    /** 20 seconds of nonstop talk, a caption update every 300 ms, an API that answers in 800 ms. */
    @Test
    fun nonstopSpeechKeepsGettingTranslatedWithoutARequestPerWord() {
        val gate = TranslationRequestGate()
        var text = "WORD"
        var timerAt: Long? = null
        var answerAt: Long? = null
        var requests = 0
        var answers = 0
        for (now in 0L..20_000L step 10L) {
            if (now % 300L == 0L) {
                text += " WORD"
                timerAt = gate.offer(text, now)?.plus(now)
            }
            if (answerAt == now) {
                answers++
                answerAt = null
                timerAt = gate.finished(now)?.plus(now)
            }
            if (timerAt != null && now >= timerAt) {
                timerAt = null
                if (gate.take(now) != null) {
                    requests++
                    answerAt = now + 800L
                }
            }
        }
        assertTrue("answers=$answers", answers >= 12)
        assertTrue("requests=$requests", requests <= 18)
    }
}
