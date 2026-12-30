package com.nuvio.tv.livetv.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionSentenceBuilderTest {
    private val builder = CaptionSentenceBuilder()

    /** Types [text] two letters at a time on two scrolling rows, as live captions do. Returns the time it ends. */
    private fun type(text: String, startUs: Long, stepUs: Long = 50_000L): Long {
        val rows = ArrayDeque(listOf(""))
        var now = startUs
        for (word in text.split(' ')) {
            if (rows.last().length + word.length > 30) {
                rows.addLast("")
                if (rows.size > 2) rows.removeFirst()
            }
            val before = rows.removeLast()
            val space = if (before.isEmpty()) "" else " "
            for (end in (2 until word.length step 2) + word.length) {
                builder.onCaption((rows + (before + space + word.take(end))).joinToString("\n"), now)
                now += stepUs
            }
            rows.addLast(before + space + word)
        }
        return now
    }

    private fun takeAll(decodedToUs: Long) = generateSequence { builder.take(decodedToUs) }.toList()

    @Test
    fun scrollingLettersBecomeWholeSentencesWithoutRepeats() {
        val end = type("THE RALLY WASN'T ACROSS THE BOARD. REFINERS DID THE HEAVY LIFTING THIS YEAR. MARATHON", 1_000_000L)
        val sentences = takeAll(end)
        assertEquals(
            listOf("THE RALLY WASN'T ACROSS THE BOARD.", "REFINERS DID THE HEAVY LIFTING THIS YEAR."),
            sentences.map { it.text },
        )
        assertEquals(1_000_000L, sentences[0].startUs)
        assertTrue(sentences.all { it.wordByWord })
        assertTrue(sentences[1].startUs > sentences[0].endUs)
    }

    @Test
    fun abbreviationsDoNotEndASentence() {
        val end = type("WEIGHED DOWN BY AN OVERSUPPLIED U.S. MARKET. THE", 0L)
        assertEquals(listOf("WEIGHED DOWN BY AN OVERSUPPLIED U.S. MARKET."), takeAll(end).map { it.text })
    }

    @Test
    fun aGrowingLastWordIsNotTakenEarly() {
        type("THIS IS THE END OF THE U.", 0L, 10_000L)
        assertNull(builder.take(150_000L))
    }

    @Test
    fun recordedBlocksJoinIntoOneSentence() {
        builder.onCaption("The builders of the pyramid\nmoved every stone", 0L)
        builder.onCaption("", 2_300_000L)
        assertNull(builder.take(2_800_000L))
        builder.onCaption("with ropes and water.", 3_000_000L)
        val sentence = builder.take(3_000_000L)!!
        assertEquals("The builders of the pyramid moved every stone with ropes and water.", sentence.text)
        assertFalse(sentence.wordByWord)
        assertEquals(0L, sentence.startUs)
    }

    @Test
    fun aRepaintOfTheSameCaptionAddsNothing() {
        builder.onCaption("NOTHING NEW HERE", 0L)
        builder.onCaption("", 1_000_000L)
        builder.onCaption("NOTHING NEW HERE", 1_100_000L)
        assertEquals("NOTHING NEW HERE", builder.take(12_000_000L)!!.text)
        assertNull(builder.take(12_000_000L))
    }

    @Test
    fun anotherSpeakerStartsANewSentence() {
        val end = type(">> WHAT DO YOU THINK ABOUT >> WELL, I", 0L)
        assertEquals(listOf("WHAT DO YOU THINK ABOUT"), takeAll(end).map { it.text })
    }

    @Test
    fun aLongSentenceIsSplitNearItsMiddle() {
        val text = "BUT ALSO REMEMBER YOU HAVE TO START THESE TREATMENTS EARLY IN THE COURSE OF THE ILLNESS " +
            "FOR THEM TO BE THE MOST EFFECTIVE. AND"
        val end = type(text, 0L)
        val parts = takeAll(end).map { it.text }
        assertEquals(2, parts.size)
        assertEquals(text.removeSuffix(" AND"), parts.joinToString(" "))
        assertTrue(parts.all { it.length > 40 })
    }

    @Test
    fun anUnfinishedSentenceCanBeTakenInParts() {
        val end = type("MIDDLE EAST BARRELS RETURNING, AND RISING PRODU", 0L)
        assertNull(builder.take(end))
        assertEquals("MIDDLE EAST BARRELS RETURNING,", builder.takePart(end)!!.text)
        assertEquals("AND RISING", builder.takePart(end)!!.text)
        assertNull(builder.takePart(end))
    }

    @Test
    fun aPartIsNotCutInsideANameOrBeforeANumbersMeaning() {
        for ((typed, part) in listOf(
            "HE LOOKS LIKE HE IS READY TO GO FOR NEW JERS" to "HE LOOKS LIKE HE IS READY TO GO",
            "THERE WAS A THOUGHT THAT AFTER THE TRA" to "THERE WAS A THOUGHT",
            "THE MAVERICKS IMPROVE THEIR RECORD TO 8 AN" to "THE MAVERICKS IMPROVE THEIR RECORD",
            "tonight we are joined by Adam Kinz" to "tonight we are joined",
            "we heard it from Cooper Flagg yest" to "we heard it from Cooper Flagg",
        )) {
            builder.reset()
            val end = type(typed, 0L)
            assertEquals(part, builder.takePart(end)!!.text)
        }
    }

    @Test
    fun aPartWithNoGoodBreakWaitsUnlessForced() {
        val end = type("AND FOR THE NEW JERS", 0L)
        assertNull(builder.takePart(end))
        assertEquals("AND FOR THE NEW", builder.takePart(end, force = true)!!.text)
    }

    @Test
    fun aLongSentenceIsNotSplitAfterAHangingWord() {
        val text = "THE PRESIDENT SAID LAST NIGHT PEOPLE ACROSS THE COUNTRY SHOULD EXPECT MUCH LOWER PRICES EVERYWHERE THIS " +
            "COMING SUMMER SEASON"
        val end = type("$text AND MORE", 0L)
        val first = builder.take(end)!!.text
        assertTrue(first, text.startsWith(first) && first.substringAfterLast(' ') !in setOf("THIS", "THE", "SHOULD"))
    }
}
