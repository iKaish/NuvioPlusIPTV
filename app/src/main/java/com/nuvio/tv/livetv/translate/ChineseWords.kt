package com.nuvio.tv.livetv.translate

import android.icu.text.BreakIterator
import android.icu.util.ULocale

/** Finds where words begin with Android's own Chinese dictionary, so rows don't break inside one. */
internal object ChineseWords {
    fun starts(text: String): Set<Int> = runCatching {
        val words = BreakIterator.getWordInstance(ULocale.CHINESE)
        words.setText(text)
        val starts = HashSet<Int>()
        var at = words.first()
        while (at != BreakIterator.DONE) {
            starts += at
            at = words.next()
        }
        starts
    }.getOrDefault(emptySet())
}
