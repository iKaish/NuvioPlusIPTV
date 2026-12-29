package com.nuvio.tv.livetv.translate

/**
 * Turns what a caption decoder shows, state after state, back into whole sentences with their times.
 * Live captions grow a few letters at a time and scroll; recorded ones appear as finished blocks.
 * Pure Kotlin, single-threaded.
 */
internal class CaptionSentenceBuilder {
    /** [wordByWord]: the text grew on screen, as live captions do, so it runs seconds behind the speech. */
    class Sentence(val text: String, val startUs: Long, val endUs: Long, val wordByWord: Boolean)

    private class Word(
        var text: String,
        val timeUs: Long,
        /** How long the screen had been empty before this word. */
        val pauseBeforeUs: Long,
        val startsBlock: Boolean,
        /** The text grew letter by letter or word by word up to this word. */
        var grown: Boolean,
    ) {
        var changedUs = timeUs
    }

    private val words = ArrayList<Word>()
    private var newest: Word? = null
    private var shownRows: List<List<String>> = emptyList()
    private var clearedUs: Long? = null

    /** When the first word that is not in a sentence yet appeared, null when there is none. */
    val pendingStartUs: Long? get() = words.firstOrNull()?.timeUs

    val pendingWordByWord: Boolean get() = isWordByWord(words)

    /** The whole caption on screen from [timeUs] on, rows separated by line breaks; empty when cleared. */
    fun onCaption(text: String, timeUs: Long) {
        val rows = text.split('\n').map { row -> row.split(' ').filter { it.isNotEmpty() } }.filter { it.isNotEmpty() }
        if (rows.isEmpty()) {
            if (clearedUs == null) clearedUs = timeUs
            return
        }
        val shown = rows.flatten()
        val pauseUs = clearedUs?.let { (timeUs - it).coerceAtLeast(0L) } ?: 0L
        val known = if (clearedUs == null || pauseUs <= REPAINT_US) knownWords(shown) else 0
        clearedUs = null
        shownRows = rows
        if (known > 0) {
            newest?.let { word ->
                val now = shown[known - 1]
                if (word.text != now) {
                    word.text = now
                    word.changedUs = timeUs
                    word.grown = true
                }
                if (shown.size > known) word.grown = true
            }
        }
        for (i in known until shown.size) {
            val word = Word(
                text = shown[i],
                timeUs = timeUs,
                pauseBeforeUs = if (i == known) pauseUs else 0L,
                startsBlock = i == 0,
                grown = known > 0,
            )
            words += word
            newest = word
        }
    }

    /**
     * The next finished sentence, given that captions up to [decodedToUs] are known. One that is too long
     * for the screen comes in parts; with [timeLeft] it is held until its end shows where to split it best.
     */
    fun take(decodedToUs: Long, timeLeft: Boolean = false): Sentence? {
        var length = 0
        for (i in words.indices) {
            val word = words[i]
            val next = words.getOrNull(i + 1)
            if (next == null && !isSettled(word, decodedToUs)) return null
            length += word.text.length + if (i > 0) 1 else 0
            // Up to when nothing followed this word.
            val quietUs = (next?.timeUs ?: decodedToUs) - word.changedUs
            val emptyUs = next?.pauseBeforeUs ?: clearedUs?.let { decodedToUs - it } ?: 0L
            val blockEnds = next == null || next.startsBlock || word.grown
            val ends = when {
                quietUs >= (if (word.grown) SILENCE_US else BLOCK_SILENCE_US) -> true
                emptyUs >= (if (word.grown) EMPTY_SCREEN_US else BLOCK_EMPTY_SCREEN_US) -> true
                next != null && next.text.startsWith(SPEAKER_CHANGE) -> true
                endsSentence(word.text) -> length >= MIN_CHARS || quietUs >= SHORT_PAUSE_US
                endsClause(word.text) -> length >= CLAUSE_CHARS && blockEnds
                else -> false
            }
            if (ends) return cut(i + 1)
            if (length >= MAX_CHARS && next != null) {
                if (timeLeft && length < 2 * MAX_CHARS && !endKnown(decodedToUs)) continue
                return cut(bestBreak(i + 1))
            }
        }
        return null
    }

    /** What is known of the unfinished sentence, for when waiting for its end would take too long. */
    fun takePart(decodedToUs: Long): Sentence? {
        var count = words.size
        if (count > 0 && !isSettled(words.last(), decodedToUs)) count--
        if (count == 0) return null
        var length = 0
        var clause = 0
        for (i in 0 until count) {
            length += words[i].text.length + 1
            if (length >= MIN_CHARS && endsClause(words[i].text)) clause = i + 1
        }
        return cut(if (clause > 0) clause else count)
    }

    fun reset() {
        words.clear()
        newest = null
        shownRows = emptyList()
        clearedUs = null
    }

    /** How many of the first words in [shown] were on screen before: rows scroll off the top, words are added below. */
    private fun knownWords(shown: List<String>): Int {
        for (row in shownRows.indices) {
            val before = shownRows.subList(row, shownRows.size).flatten()
            if (before.size > shown.size) continue
            val last = before.size - 1
            if ((0 until last).any { before[it] != shown[it] }) continue
            // The last word may still be growing, or have had a letter corrected.
            if (shown[last].startsWith(before[last]) ||
                (last >= 2 && shown[last].take(1) == before[last].take(1))
            ) return before.size
        }
        return 0
    }

    private fun isSettled(word: Word, decodedToUs: Long) =
        clearedUs != null || !word.grown || decodedToUs - word.changedUs >= SETTLE_US

    private fun cut(count: Int): Sentence {
        val part = words.subList(0, count)
        val text = part.map { it.text }.filterNot { word -> word.all { it == '>' } }
            .joinToString(" ") { it.trimStart('>') }.trim()
        val sentence = Sentence(text, part.first().timeUs, part.last().changedUs, isWordByWord(part))
        part.clear()
        return sentence
    }

    private fun endKnown(decodedToUs: Long) =
        words.any { endsSentence(it.text) && (it !== words.last() || isSettled(it, decodedToUs)) }

    private fun isWordByWord(part: List<Word>) = part.count { it.grown } * 2 > part.size

    /**
     * Where to split a sentence that is too long to show at once; [count] words are too many. In the
     * middle when its end is known and two parts will do, else as late as possible.
     */
    private fun bestBreak(count: Int): Int {
        val end = words.indexOfFirst { endsSentence(it.text) }
        val total = if (end < 0) Int.MAX_VALUE else words.subList(0, end + 1).sumOf { it.text.length + 1 }
        val target = if (total < 2 * MAX_CHARS) total / 2 else MAX_CHARS
        var length = 0
        var best = 0
        var bestDistance = Int.MAX_VALUE
        for (i in 0 until count - 1) {
            length += words[i].text.length + 1
            if (length < CLAUSE_CHARS / 2) continue
            val next = words[i + 1]
            if (!next.startsBlock && !endsClause(words[i].text) && next.text.uppercase() !in LINK_WORDS) continue
            val distance = kotlin.math.abs(target - length)
            if (distance <= bestDistance) {
                bestDistance = distance
                best = i + 1
            }
        }
        return if (best > 0) best else count
    }

    companion object {
        /** Prefix broadcasters put where another person starts to speak. */
        private const val SPEAKER_CHANGE = ">>"
        private const val MIN_CHARS = 12
        private const val CLAUSE_CHARS = 50
        private const val MAX_CHARS = 100
        private const val SETTLE_US = 400_000L
        private const val REPAINT_US = 300_000L
        private const val SHORT_PAUSE_US = 800_000L
        private const val EMPTY_SCREEN_US = 1_200_000L
        private const val SILENCE_US = 3_500_000L

        /** A finished block stays up while it is spoken, so the next one can be a while. */
        private const val BLOCK_SILENCE_US = 8_000_000L
        private const val BLOCK_EMPTY_SCREEN_US = 2_500_000L

        private val sentenceEnd = Regex("""[.?!。？！…]["'”’)\]♪]*$""")
        private val clauseEnd = Regex("""([,;:，；：]|--|—)["'”’)\]]*$""")
        private val initials = Regex("""^[^\p{L}\d]*(\p{L}\.)+$""")
        private val TITLES = setOf("MR.", "MRS.", "MS.", "DR.", "ST.", "VS.", "SGT.", "LT.", "GEN.", "SEN.", "REP.", "GOV.", "PROF.")
        private val LINK_WORDS = setOf(
            "AND", "BUT", "OR", "SO", "BECAUSE", "THAT", "WHICH", "WHO", "WHEN", "WHERE", "WHILE", "IF", "AS", "AFTER",
            "BEFORE", "TO", "IN", "ON", "AT", "FOR", "FROM", "WITH", "BY", "OF",
        )

        private fun endsSentence(word: String) =
            sentenceEnd.containsMatchIn(word) && !initials.matches(word) && word.uppercase() !in TITLES

        private fun endsClause(word: String) = clauseEnd.containsMatchIn(word)
    }
}
