package com.nuvio.tv.livetv.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.text.TextOutput
import com.nuvio.tv.livetv.player.LiveCaptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Intercepts Media3 Live TV TextRenderer cues before ExoPlayer delivers them to SubtitleView.
 * When enabled in [LiveSubtitleTranslateSettings], translates English/foreign live captions
 * into Chinese in real time with rolling-caption debouncing and LRU caching, and keeps each line
 * on screen long enough to read ([CaptionPacer]).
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
    private val contextWindow = SlidingTranslationContext()

    private var lastGeneration: Int = LiveCaptions.generation
    private var lastConfigRevision: Int = LiveSubtitleTranslateSettings.revision
    private var lastDropRequest: Int = dropRequests
    private var gate = TranslationRequestGate()
    private val sendWaiting = Runnable { sendWaitingCaption() }

    /** A translated line, or the untouched caption in [cueGroup] when there is no [translated] text. */
    private class Line(val source: String, val translated: String, val cueGroup: CueGroup)

    private val pacer = CaptionPacer<Line>(::display)
    private val paceTick = Runnable {
        checkReset()
        schedulePace(pacer.tick(SystemClock.elapsedRealtime()))
    }
    private var shownLine: Line? = null

    /** The channel's latest caption, null when it was shown untouched. It may be cleared by now. */
    private var currentCueGroup: CueGroup? = null
    private var currentSource = ""
    private var currentIsCleared = true
    private var currentIsTranslated = false
    private var lastOfferedSource = ""
    private var hasTranslated = false

    /** Goes up on a channel, caption track or settings change, so answers to older requests are ignored. */
    private var session = 0

    /** No requests before this time, see [LiveSubtitleApiClient.pauseAfterFailureMs]. */
    private var pausedUntilMs = 0L

    override fun onCues(cueGroup: CueGroup) {
        val settings = LiveSubtitleTranslateSettings.load(appContext)
        checkReset()

        if (!settings.ready || EarlyCaptionDecoder.isFinished(cueGroup)) {
            passThrough(cueGroup)
            return
        }

        val textLines = cueGroup.cues.mapNotNull { it.text?.takeIf { t -> t.isNotBlank() } }
        if (textLines.isEmpty()) {
            // Bitmap-only subtitles (e.g. DVB image captions) stay untouched.
            if (cueGroup.cues.any { it.bitmap != null }) passThrough(cueGroup) else onSourceCleared(cueGroup)
            return
        }

        val normalized = LiveSubtitleTextPipeline.normalizeCueLines(textLines)
        if (LiveSubtitleTextPipeline.isNonTranslatable(normalized) ||
            LiveSubtitleTextPipeline.isAlreadyChinese(normalized)
        ) {
            passThrough(cueGroup)
            return
        }

        // Media3 delivers every caption twice; the second one changes nothing.
        if (normalized == currentSource && !currentIsCleared && currentIsTranslated) return

        currentCueGroup = cueGroup
        currentSource = normalized
        currentIsCleared = false
        currentIsTranslated = false
        pacer.sourceActive()

        val cached = cache.get(cacheKey(settings, normalized))
        if (cached != null) {
            clearWaiting()
            currentIsTranslated = true
            offer(Line(normalized, cached, cueGroup))
            return
        }

        if (isPaused()) {
            passThrough(cueGroup)
            return
        }

        // While waiting for the API, the Chinese line on screen stays. The original only fills an empty screen.
        val bilingual = settings.displayMode == LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL
        val shown = shownLine
        if (!pacer.showing) {
            if (bilingual || !hasTranslated) delegate.onCues(cueGroup)
        } else if (bilingual && shown != null && shown.translated.isNotEmpty() &&
            LiveSubtitleTextPipeline.isRollingContinuation(shown.source, normalized)
        ) {
            display(Line(normalized, shown.translated, cueGroup))
        }

        schedule(gate.offer(normalized, SystemClock.elapsedRealtime()))
    }

    private fun schedule(waitMs: Long?) {
        handler.removeCallbacks(sendWaiting)
        if (waitMs != null) handler.postDelayed(sendWaiting, waitMs)
    }

    /** Wakes up often enough that a held line never outlives a channel change by much. */
    private fun schedulePace(waitMs: Long?) {
        handler.removeCallbacks(paceTick)
        if (waitMs != null) handler.postDelayed(paceTick, waitMs.coerceAtMost(250L))
    }

    private fun sendWaitingCaption() {
        val settings = LiveSubtitleTranslateSettings.load(appContext)
        checkReset()
        if (!settings.ready) return
        val now = SystemClock.elapsedRealtime()
        // A growing caption would only be replaced while the line on screen is still being read, so send
        // it just in time for its turn.
        val spareMs = pacer.busyMs(now) - SEND_AHEAD_MS
        val waiting = gate.waiting ?: return
        if (spareMs > 0 && LiveSubtitleTextPipeline.overlaps(lastOfferedSource, waiting)) {
            schedule(spareMs)
            return
        }
        val source = gate.take(now) ?: return
        val startedIn = session
        val recent = contextWindow.snapshot()
        val subject = CaptionSubject.describe()
        scope.launch {
            val result = LiveSubtitleApiClient.translate(settings, source, recent, subject)
            handler.post {
                checkReset()
                if (startedIn != session) return@post
                when (result) {
                    is LiveSubtitleApiClient.Result.Success -> onTranslated(settings, source, result.text)
                    is LiveSubtitleApiClient.Result.Failure -> {
                        LiveSubtitleTranslateSettings.setLastError(result.reason)
                        pauseAfter(result.httpCode)
                        // Fall back to original captions so the user never loses subtitles on error.
                        val original = currentCueGroup
                        if (original != null && !currentIsCleared && !currentIsTranslated) {
                            offer(Line(currentSource, "", original))
                        }
                    }
                }
                schedule(gate.finished(SystemClock.elapsedRealtime()))
            }
        }
    }

    private fun isPaused() = SystemClock.elapsedRealtime() < pausedUntilMs

    private fun pauseAfter(httpCode: Int) {
        val pauseMs = LiveSubtitleApiClient.pauseAfterFailureMs(httpCode)
        if (pauseMs <= 0L) return
        pausedUntilMs = if (pauseMs == Long.MAX_VALUE) pauseMs else SystemClock.elapsedRealtime() + pauseMs
        clearWaiting()
    }

    private fun onTranslated(settings: LiveSubtitleTranslateSettings.Values, source: String, translated: String) {
        LiveSubtitleTranslateSettings.setLastError(null)
        cache.put(cacheKey(settings, source), translated)
        contextWindow.add(source, translated)
        hasTranslated = true

        // Too late when an untouched caption took over, or a newer caption already has its translation.
        val cueGroup = currentCueGroup ?: return
        if (currentIsTranslated) return
        currentIsTranslated = source == currentSource
        // If speech has moved on to other words, keep this translation with the words it belongs to.
        val original =
            if (LiveSubtitleTextPipeline.isRollingContinuation(source, currentSource)) currentSource else source
        offer(Line(original, translated, cueGroup))
    }

    private fun offer(line: Line) {
        val replacesQueued = LiveSubtitleTextPipeline.overlaps(lastOfferedSource, line.source)
        lastOfferedSource = line.source
        val readMs = LiveSubtitleTextPipeline.computeReadMs(line.translated)
        schedulePace(pacer.offer(line, readMs, replacesQueued, SystemClock.elapsedRealtime()))
    }

    private fun cacheKey(settings: LiveSubtitleTranslateSettings.Values, source: String) =
        "${settings.targetLanguage.id}|$source"

    /** The channel cleared its caption: a translated line stays readable, anything else goes now. */
    private fun onSourceCleared(cueGroup: CueGroup) {
        currentIsCleared = true
        if (!pacer.showing) delegate.onCues(cueGroup)
        schedulePace(pacer.sourceCleared(SystemClock.elapsedRealtime()))
    }

    /** Shows [cueGroup] as it came and forgets the captions that were waiting. */
    private fun passThrough(cueGroup: CueGroup) {
        clearWaiting()
        resetPacer()
        currentCueGroup = null
        currentSource = ""
        delegate.onCues(cueGroup)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Media3 TextOutput")
    override fun onCues(cues: List<Cue>) {
        onCues(CueGroup(cues, 0L))
    }

    private fun display(line: Line?) {
        shownLine = line
        if (line == null) {
            delegate.onCues(CueGroup(emptyList(), 0L))
            return
        }
        if (line.translated.isEmpty()) {
            delegate.onCues(line.cueGroup)
            return
        }
        val displayMode = LiveSubtitleTranslateSettings.load(appContext).displayMode
        val cue = Cue.Builder()
            .setText(LiveSubtitleTextPipeline.formatDisplayText(line.source, line.translated, displayMode, ChineseWords::starts))
            .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMultiRowAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        delegate.onCues(CueGroup(listOf(cue), line.cueGroup.presentationTimeUs))
    }

    private fun checkReset() {
        val gen = LiveCaptions.generation
        val rev = LiveSubtitleTranslateSettings.revision
        val drop = dropRequests
        if (gen != lastGeneration || drop != lastDropRequest) {
            lastGeneration = gen
            lastDropRequest = drop
            startNewSession()
            contextWindow.clear()
            hasTranslated = false
        }
        if (rev != lastConfigRevision) {
            lastConfigRevision = rev
            pausedUntilMs = 0L
            startNewSession()
        }
    }

    private fun clearWaiting() {
        handler.removeCallbacks(sendWaiting)
        gate.clearWaiting()
    }

    private fun resetPacer() {
        handler.removeCallbacks(paceTick)
        pacer.reset()
        shownLine = null
        lastOfferedSource = ""
    }

    private fun startNewSession() {
        session++
        handler.removeCallbacks(sendWaiting)
        gate = TranslationRequestGate()
        if (pacer.showing) display(null)
        resetPacer()
        currentCueGroup = null
        currentSource = ""
        currentIsCleared = true
        currentIsTranslated = false
    }

    companion object {
        /** About how long a translation takes to come back. */
        private const val SEND_AHEAD_MS = 1_000L

        @Volatile private var dropRequests = 0

        /** Captions were turned off or another track was picked: a line still held for reading goes away. */
        fun dropHeldCaption() {
            dropRequests++
        }

        fun wrap(context: Context, output: TextOutput, outputLooper: Looper): TextOutput =
            LiveSubtitleTranslateTextOutput(context.applicationContext, output, outputLooper)
    }
}
