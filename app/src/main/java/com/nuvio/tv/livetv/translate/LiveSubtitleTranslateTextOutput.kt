package com.nuvio.tv.livetv.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Layout
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.text.TextOutput
import com.nuvio.tv.livetv.player.LiveCaptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Intercepts Media3 Live TV TextRenderer cues before ExoPlayer delivers them to SubtitleView.
 * When enabled in [LiveSubtitleTranslateSettings], translates English/foreign live captions
 * into Chinese in real time with rolling-caption debouncing and LRU caching.
 */
@OptIn(UnstableApi::class)
internal class LiveSubtitleTranslateTextOutput private constructor(
    private val appContext: Context,
    private val delegate: TextOutput,
    outputLooper: Looper,
) : TextOutput {

    private val handler = Handler(outputLooper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = TranslationLruCache(256)
    private val contextWindow = SlidingTranslationContext(2)

    private var lastGeneration: Int = LiveCaptions.generation
    private var lastConfigRevision: Int = LiveSubtitleTranslateSettings.revision
    private var lastRawSource: String = ""
    private var lastTranslatedSource: String = ""
    private var lastTranslatedTarget: String = ""
    private var lastTranslateCompletedAtMs: Long = 0L
    private var lastPresentationTimeUs: Long = 0L
    private var activeJob: Job? = null
    private var requestSeq: Long = 0L

    override fun onCues(cueGroup: CueGroup) {
        val settings = LiveSubtitleTranslateSettings.load(appContext)
        checkReset(settings)

        if (!settings.ready) {
            cancelPending()
            delegate.onCues(cueGroup)
            return
        }

        val cues = cueGroup.cues
        if (cues.isEmpty()) {
            cancelPending()
            lastRawSource = ""
            delegate.onCues(cueGroup)
            return
        }

        // Preserve bitmap-only subtitles (e.g. DVB image captions) untouched.
        val textLines = cues.mapNotNull { it.text?.takeIf { t -> t.isNotBlank() } }
        if (textLines.isEmpty()) {
            delegate.onCues(cueGroup)
            return
        }

        val normalized = LiveSubtitleTextPipeline.normalizeCueLines(textLines)
        if (LiveSubtitleTextPipeline.isNonTranslatable(normalized) ||
            LiveSubtitleTextPipeline.isAlreadyChinese(normalized)
        ) {
            delegate.onCues(cueGroup)
            return
        }

        lastPresentationTimeUs = cueGroup.presentationTimeUs
        val cacheKey = "${settings.targetLanguage.id}|$normalized"
        val cached = cache.get(cacheKey)
        if (cached != null) {
            cancelPending()
            lastRawSource = normalized
            lastTranslatedSource = normalized
            lastTranslatedTarget = cached
            deliverTranslated(normalized, cached, settings.displayMode, cueGroup.presentationTimeUs)
            return
        }

        val previousRaw = lastRawSource
        val isRolling = LiveSubtitleTextPipeline.isRollingContinuation(lastTranslatedSource, normalized)
        lastRawSource = normalized

        // Immediate visual feedback while waiting for the API call:
        when (settings.displayMode) {
            LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL -> {
                if (isRolling && lastTranslatedTarget.isNotEmpty()) {
                    deliverTranslated(normalized, lastTranslatedTarget, settings.displayMode, cueGroup.presentationTimeUs)
                } else {
                    delegate.onCues(cueGroup)
                }
            }
            LiveSubtitleTranslateSettings.DisplayMode.TRANSLATED_ONLY -> {
                // Keep previous Chinese text on screen during short rolling updates to prevent flashing English.
                if (isRolling && lastTranslatedTarget.isNotEmpty()) {
                    deliverTranslated(normalized, lastTranslatedTarget, settings.displayMode, cueGroup.presentationTimeUs)
                } else if (lastTranslatedTarget.isEmpty()) {
                    // First line on a newly tuned channel: show original briefly until first translation arrives.
                    delegate.onCues(cueGroup)
                }
            }
        }

        val now = System.currentTimeMillis()
        val elapsed = if (lastTranslateCompletedAtMs == 0L) 10_000L else (now - lastTranslateCompletedAtMs)
        val debounceMs = LiveSubtitleTextPipeline.computeDebounceMs(previousRaw, normalized, elapsed)

        val seq = ++requestSeq
        val genAtStart = lastGeneration
        val revAtStart = lastConfigRevision
        val snapshotContext = contextWindow.snapshot()

        activeJob?.cancel()
        activeJob = scope.launch {
            delay(debounceMs)
            val result = LiveSubtitleApiClient.translate(settings, normalized, snapshotContext)
            handler.post {
                if (seq != requestSeq || genAtStart != LiveCaptions.generation || revAtStart != LiveSubtitleTranslateSettings.revision) {
                    return@post
                }
                when (result) {
                    is LiveSubtitleApiClient.Result.Success -> {
                        LiveSubtitleTranslateSettings.setLastError(null)
                        cache.put(cacheKey, result.text)
                        contextWindow.add(normalized, result.text)
                        lastTranslatedSource = normalized
                        lastTranslatedTarget = result.text
                        lastTranslateCompletedAtMs = System.currentTimeMillis()
                        deliverTranslated(normalized, result.text, settings.displayMode, lastPresentationTimeUs)
                    }
                    is LiveSubtitleApiClient.Result.Failure -> {
                        LiveSubtitleTranslateSettings.setLastError(result.reason)
                        // Fall back to original captions so the user never loses subtitles on error.
                        delegate.onCues(cueGroup)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Media3 TextOutput")
    override fun onCues(cues: List<Cue>) {
        onCues(CueGroup(cues, 0L))
    }

    private fun deliverTranslated(
        original: String,
        translated: String,
        displayMode: LiveSubtitleTranslateSettings.DisplayMode,
        presentationTimeUs: Long,
    ) {
        val display = LiveSubtitleTextPipeline.formatDisplayText(original, translated, displayMode)
        val cue = Cue.Builder()
            .setText(display)
            .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMultiRowAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        delegate.onCues(CueGroup(listOf(cue), presentationTimeUs))
    }

    private fun checkReset(settings: LiveSubtitleTranslateSettings.Values) {
        val gen = LiveCaptions.generation
        val rev = LiveSubtitleTranslateSettings.revision
        if (gen != lastGeneration) {
            lastGeneration = gen
            cancelPending()
            contextWindow.clear()
            lastRawSource = ""
            lastTranslatedSource = ""
            lastTranslatedTarget = ""
            lastTranslateCompletedAtMs = 0L
        }
        if (rev != lastConfigRevision) {
            lastConfigRevision = rev
            cancelPending()
            if (!settings.ready) {
                lastTranslatedTarget = ""
            }
        }
    }

    private fun cancelPending() {
        requestSeq++
        activeJob?.cancel()
        activeJob = null
    }

    companion object {
        fun wrap(context: Context, output: TextOutput, outputLooper: Looper): TextOutput =
            LiveSubtitleTranslateTextOutput(context.applicationContext, output, outputLooper)
    }
}
