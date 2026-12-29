package com.nuvio.tv.livetv.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionPacerTest {
    private val screen = mutableListOf<String?>()
    private val pacer = CaptionPacer<String> { screen += it }

    @Test
    fun lineStaysAfterTheChannelClearsItUntilTheNextOneIsReady() {
        pacer.offer("一", 1_500L, false, 0L)
        assertEquals(4_000L, pacer.sourceCleared(1_600L))
        pacer.sourceActive()
        assertNull(pacer.tick(2_000L))
        pacer.offer("二", 1_500L, false, 2_300L)
        assertEquals(listOf("一", "二"), screen.toList())
    }

    @Test
    fun nextLineWaitsForTheReadingTime() {
        pacer.offer("一", 2_000L, false, 0L)
        assertEquals(1_500L, pacer.offer("二", 1_500L, false, 500L))
        assertEquals(listOf("一"), screen.toList())
        pacer.tick(2_000L)
        assertEquals(listOf("一", "二"), screen.toList())
    }

    @Test
    fun lineGoesAwayWhenNothingFollows() {
        pacer.offer("一", 1_500L, false, 0L)
        pacer.sourceCleared(1_000L)
        pacer.tick(4_900L)
        assertTrue(pacer.showing)
        pacer.tick(5_000L)
        assertEquals(listOf("一", null), screen.toList())
    }

    @Test
    fun oldestWaitingLineIsSkippedWhenSpeechOutrunsReading() {
        pacer.offer("一", 4_000L, false, 0L)
        for (line in listOf("二", "三", "四")) pacer.offer(line, 1_500L, false, 100L)
        for (now in 4_000L..8_000L step 500L) pacer.tick(now)
        assertEquals(listOf("一", "三", "四"), screen.toList())
    }

    @Test
    fun growingCaptionReplacesItsOwnQueuedVersion() {
        pacer.offer("一", 2_000L, false, 0L)
        pacer.offer("二", 2_000L, false, 500L)
        pacer.offer("二三", 2_000L, true, 900L)
        pacer.tick(2_000L)
        assertEquals(listOf("一", "二三"), screen.toList())
    }

    @Test
    fun busyTimeCountsTheLineOnScreenAndTheQueue() {
        assertEquals(0L, pacer.busyMs(0L))
        pacer.offer("一", 2_000L, false, 0L)
        assertEquals(1_500L, pacer.busyMs(500L))
        pacer.offer("二", 1_500L, false, 500L)
        assertEquals(3_000L, pacer.busyMs(500L))
    }

    @Test
    fun readingTimeFollowsTheLength() {
        assertEquals(1_500L, LiveSubtitleTextPipeline.computeReadMs("船上载着军队。"))
        assertEquals(14 * 166L, LiveSubtitleTextPipeline.computeReadMs("字".repeat(14)))
        assertEquals(4_000L, LiveSubtitleTextPipeline.computeReadMs("字".repeat(40)))
    }
}
