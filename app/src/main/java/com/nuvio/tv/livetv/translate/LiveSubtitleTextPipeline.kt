package com.nuvio.tv.livetv.translate

/**
 * Pure Kotlin text normalization, rolling-caption debouncing, caching, and formatting logic
 * for Live TV closed captions.
 */
internal object LiveSubtitleTextPipeline {
    private val multiSpace = Regex("""[ \t]+""")
    private val multiNewline = Regex("""\n{2,}""")
    private val terminalPunctuation = Regex("""[.?!。？！]["'”’)\]]*$""")
    private val soundCueOnly = Regex("""^[\s♪♫♩♬\[\]()\-–—•*:]+$""")

    /** Joins cue texts into a clean, normalized block while keeping intentional line breaks. */
    fun normalizeCueLines(lines: List<CharSequence>): String {
        val cleaned = lines
            .flatMap { it.toString().replace("\r\n", "\n").replace('\r', '\n').split('\n') }
            .map { line -> multiSpace.replace(line.trim(), " ") }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return multiNewline.replace(cleaned, "\n").trim()
    }

    /** True when text already has a substantial share of CJK characters (no translation needed). */
    fun isAlreadyChinese(text: String): Boolean {
        var cjk = 0
        var alphaOrCjk = 0
        for (ch in text) {
            val code = ch.code
            val isCjk = code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF
            if (isCjk) {
                cjk++
                alphaOrCjk++
            } else if (ch.isLetter()) {
                alphaOrCjk++
            }
        }
        return cjk >= 2 && alphaOrCjk > 0 && cjk * 100 / alphaOrCjk >= 30
    }

    /** True when the caption contains no meaningful words to translate (e.g. music note, digits). */
    fun isNonTranslatable(text: String): Boolean {
        if (text.isBlank()) return true
        if (soundCueOnly.matches(text)) return true
        var letters = 0
        for (ch in text) {
            if (ch.isLetter()) letters++
            if (letters >= 2) return false
        }
        return true
    }

    /** Strips accidental quotes or code fences an LLM might wrap around a subtitle line. */
    fun cleanModelOutput(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```") && text.endsWith("```")) {
            text = text.removePrefix("```").removeSuffix("```").trim()
            val firstNewline = text.indexOf('\n')
            if (firstNewline in 1..12 && text.substring(0, firstNewline).all { it.isLetterOrDigit() || it == '-' }) {
                text = text.substring(firstNewline + 1).trim()
            }
        }
        if (text.length >= 2) {
            val first = text.first()
            val last = text.last()
            if ((first == '"' && last == '"') || (first == '“' && last == '”')) {
                text = text.substring(1, text.length - 1).trim()
            }
        }
        return multiNewline.replace(text, "\n").trim()
    }

    /** Formats final on-screen subtitle text based on user display mode. */
    fun formatDisplayText(
        original: String,
        translated: String,
        displayMode: LiveSubtitleTranslateSettings.DisplayMode,
        wordStarts: (String) -> Set<Int> = ::noWordStarts,
    ): String {
        val cleanTranslated = wrapInTwoRows(translated.trim(), wordStarts)
        if (cleanTranslated.isEmpty()) return original
        return when (displayMode) {
            LiveSubtitleTranslateSettings.DisplayMode.TRANSLATED_ONLY -> cleanTranslated
            LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL -> {
                val singleLineOriginal = original.replace('\n', ' ').trim()
                "$singleLineOriginal\n$cleanTranslated"
            }
        }
    }

    /**
     * A long translation on two rows of about the same width, short ones on one. It breaks at
     * punctuation near the middle when there is some, and never inside a name or a number, nor inside
     * a Chinese word when [wordStarts] knows where words begin.
     */
    fun wrapInTwoRows(text: String, wordStarts: (String) -> Set<Int> = ::noWordStarts): String {
        val rows = text.split('\n')
        if (rows.size <= 2 && rows.all { rowWidth(it) <= MAX_ROW_WIDTH }) return text
        val flat = rows.map { it.trim() }.reduce { a, b ->
            if (a.isNotEmpty() && b.isNotEmpty() && isNarrow(a.last()) && isNarrow(b.first())) "$a $b" else a + b
        }
        val total = rowWidth(flat)
        if (total <= MAX_ROW_WIDTH) return flat
        val starts = wordStarts(flat)
        val best = bestRowBreak(flat, total, starts).takeIf { it >= 0 } ?: bestRowBreak(flat, total, emptySet())
        return if (best < 0) flat else flat.substring(0, best).trim() + "\n" + flat.substring(best).trim()
    }

    /** Where the second row starts, or -1. Empty [starts] means it is not known where words begin. */
    private fun bestRowBreak(flat: String, total: Int, starts: Set<Int>): Int {
        var best = -1
        var bestCost = Int.MAX_VALUE
        var width = 0
        for (i in 1 until flat.length) {
            val before = flat[i - 1]
            val after = flat[i]
            width += charWidth(before)
            if (after in NO_ROW_START || before in NO_ROW_END) continue
            if (isNarrow(before) && isNarrow(after) && before != ' ' && after != ' ') continue
            if (starts.isNotEmpty()) {
                if (i !in starts) continue
                // Particles belong to the word before them.
                if (after in PARTICLES && (i + 1 == flat.length || i + 1 in starts)) continue
            }
            val cost = kotlin.math.abs(total - 2 * width) - if (before in ROW_BREAKS) total / 3 else 0
            if (cost < bestCost) {
                bestCost = cost
                best = i
            }
        }
        return best
    }

    private fun noWordStarts(@Suppress("UNUSED_PARAMETER") text: String): Set<Int> = emptySet()

    private fun isNarrow(ch: Char) = ch.code < 0x2E80

    private fun charWidth(ch: Char) = if (isNarrow(ch)) 1 else 2

    private fun rowWidth(text: String) = text.sumOf { charWidth(it) }

    /** Sixteen Chinese characters. */
    private const val MAX_ROW_WIDTH = 32
    private const val ROW_BREAKS = "，。！？；：、,.!?;:"
    private const val NO_ROW_START = "，。！？；：、,.!?;:%）)」』”’》…·"
    private const val PARTICLES = "的了吗呢吧着地得嗎著"
    private const val NO_ROW_END = "（(「『“‘《·"

    /**
     * Heuristic for whether [current] is an incremental roll-up continuation of [previous]
     * (typical of CEA-608/708 broadcast live captions that append words every 150-300 ms).
     */
    fun isRollingContinuation(previous: String, current: String): Boolean {
        if (previous.isEmpty() || current.isEmpty()) return false
        val prevFlat = previous.replace('\n', ' ').lowercase()
        val currFlat = current.replace('\n', ' ').lowercase()
        if (currFlat == prevFlat) return true
        if (currFlat.startsWith(prevFlat)) return true
        // When line 1 scrolls off and line 2 moves to line 1 while new words appear on line 2:
        val prevLines = previous.split('\n')
        val currLines = current.split('\n')
        if (prevLines.size >= 2 && currLines.isNotEmpty()) {
            val lastPrev = prevLines.last().lowercase()
            val firstCurr = currLines.first().lowercase()
            if (lastPrev.length >= 6 && (firstCurr == lastPrev || firstCurr.startsWith(lastPrev))) {
                return true
            }
        }
        return false
    }

    /**
     * How long a new caption may settle before it is translated: complete sentences and new blocks
     * go fast, mid-sentence roll-up captions wait a little for more words.
     * [TranslationRequestGate] makes sure this wait can't be restarted forever.
     */
    fun computeDebounceMs(
        previousCue: String,
        currentCue: String,
    ): Long {
        if (terminalPunctuation.containsMatchIn(currentCue)) return 150L
        return if (isRollingContinuation(previousCue, currentCue)) 450L else 180L
    }

    /** True when [current] still has words of [previous] in it, so showing both would repeat them. */
    fun overlaps(previous: String, current: String): Boolean {
        if (isRollingContinuation(previous, current)) return true
        val currentLines = current.lowercase().split('\n')
        return previous.lowercase().split('\n').any { line ->
            line.length >= 6 && currentLines.any { it.startsWith(line) }
        }
    }

    /** How long a translated line needs on screen: about six characters a second, 1.5 to 4 seconds. */
    fun computeReadMs(translated: String): Long {
        var halfChars = 0
        for (ch in translated) {
            if (ch.isLetterOrDigit()) halfChars += if (ch.code >= 0x2E80) 2 else 1
        }
        return (halfChars * 83L).coerceIn(1_500L, 4_000L)
    }

    /**
     * The rules never change and what is on ([subject]) comes last, so the provider's prefix caching keeps hitting.
     */
    fun systemPrompt(targetLanguage: LiveSubtitleTranslateSettings.TargetLanguage, subject: String? = null): String =
        SYSTEM_RULES.replace("{language}", targetLanguage.promptName) +
            if (subject == null) "" else "\nOn TV now (background only, never translate or mention it): $subject"

    private val SYSTEM_RULES = """
        You translate live TV captions into {language} subtitles for a viewer who also hears the English. One glance must be enough.
        Rules:
        - Output ONLY the translation of the last caption. No notes, no quotes, no choices.
        - Say what it means in short, everyday spoken words. Never translate word by word.
        - Keep these in English, with normal capitals even when the caption is ALL CAPS: names of people, players, teams, brands, companies, products, charities, shows and laws. Never spell them out in Chinese characters and never translate their meaning (Nature Made stays Nature Made).
        - Countries, big cities and well-known institutions use their usual Chinese names.
        - Put jargon and idioms into plain words anyone understands.
        - Use the same word for the same thing as in your earlier translations.
        - Captions are typed live: they may have typos or start or stop in the middle of a sentence. Use the earlier captions to understand them, but do not repeat those or invent what is missing.
        - When the last caption is only part of a sentence, translate just that part so it reads on into the next one: no "……" for what is missing and no "。" at the end.
        - Numbers, amounts and scores must stay exact.
    """.trimIndent()
}

/** Simple thread-safe LRU cache to avoid re-translating identical or repeated caption blocks. */
internal class TranslationLruCache(private val maxEntries: Int = 256) {
    private val map = object : LinkedHashMap<String, String>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String): String? = map[key]

    @Synchronized
    fun put(key: String, value: String) {
        map[key] = value
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}

/** Keeps the last [maxPairs] translated lines for brief conversational context. */
internal class SlidingTranslationContext(private val maxPairs: Int = 6) {
    data class PairEntry(val source: String, val target: String)

    private val entries = ArrayDeque<PairEntry>(maxPairs + 1)

    @Synchronized
    fun add(source: String, target: String) {
        if (entries.lastOrNull()?.source == source) return
        if (entries.size >= maxPairs) entries.removeFirst()
        entries.addLast(PairEntry(source, target))
    }

    @Synchronized
    fun snapshot(): List<PairEntry> = entries.toList()

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
