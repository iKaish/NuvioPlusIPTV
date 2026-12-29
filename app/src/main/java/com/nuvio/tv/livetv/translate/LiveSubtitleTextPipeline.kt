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
    ): String {
        val cleanTranslated = translated.trim()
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
     * Computes optimal debounce delay in milliseconds before calling the translation API.
     * - Complete sentences / non-rolling blocks translate fast (180 ms).
     * - Mid-sentence roll-up captions wait 450 ms to avoid firing per-word requests,
     *   but flush immediately if [elapsedSinceLastTranslateMs] >= 1400 ms so live speech never stalls.
     */
    fun computeDebounceMs(
        previousCue: String,
        currentCue: String,
        elapsedSinceLastTranslateMs: Long,
    ): Long {
        if (elapsedSinceLastTranslateMs >= 1_400L) return 80L
        if (terminalPunctuation.containsMatchIn(currentCue)) return 150L
        return if (isRollingContinuation(previousCue, currentCue)) 450L else 180L
    }

    /** Builds a short, fixed system prompt so DeepSeek prefix caching hits automatically. */
    fun systemPrompt(targetLanguage: LiveSubtitleTranslateSettings.TargetLanguage): String =
        "You are a live TV subtitle translator. Translate the TV caption into concise, natural " +
            "${targetLanguage.promptName}. Preserve line breaks only when natural. " +
            "Output ONLY the translation with no quotes, notes, or explanations."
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
internal class SlidingTranslationContext(private val maxPairs: Int = 2) {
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
