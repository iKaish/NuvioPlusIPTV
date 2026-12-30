package com.nuvio.tv.livetv.translate

import android.content.Context
import android.os.SystemClock
import android.text.Layout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.text.SubtitleDecoderFactory
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.SubtitleDecoder
import androidx.media3.extractor.text.SubtitleInputBuffer
import androidx.media3.extractor.text.SubtitleOutputBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Gives the closed captions inside a live channel's video to [EarlyCaptionDecoder]; the rest is as Media3 does it. */
@OptIn(UnstableApi::class)
internal class EarlyCaptionDecoderFactory(
    context: Context,
    private val channelKey: () -> String?,
) : SubtitleDecoderFactory {
    private val appContext = context.applicationContext

    override fun supportsFormat(format: Format): Boolean = SubtitleDecoderFactory.DEFAULT.supportsFormat(format)

    override fun createDecoder(format: Format): SubtitleDecoder {
        val decoder = SubtitleDecoderFactory.DEFAULT.createDecoder(format)
        return when (format.sampleMimeType) {
            MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708 ->
                EarlyCaptionDecoder(appContext, decoder, channelKey)
            else -> decoder
        }
    }
}

/**
 * Reads closed captions as soon as they are downloaded instead of when the picture gets there, so that
 * whole sentences can be translated in time and shown together with the speech ([EarlyCaptionPlanner]).
 * With translation off, or a lead of 0 on this channel, captions come out at their own time, untouched.
 *
 * TextRenderer calls everything here on the playback thread. It hands over all captions downloaded so far for
 * as long as [dequeueInputBuffer] has room, and shows what [dequeueOutputBuffer] returns.
 */
@OptIn(UnstableApi::class)
internal class EarlyCaptionDecoder(
    private val appContext: Context,
    private val decoder: SubtitleDecoder,
    private val channelKey: () -> String?,
) : SubtitleDecoder {
    private class Shown(val timeUs: Long, val cues: List<Cue>)
    private class Answer(val session: Int, val id: Int, val translated: String?, val httpCode: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val answers = ConcurrentLinkedQueue<Answer>()
    private val contextWindow = SlidingTranslationContext()
    private val planner = EarlyCaptionPlanner(::display)

    private val freeInputs = ArrayDeque<SubtitleInputBuffer>()
    /** What the channel shows, from the picture's position on. */
    private val captions = ArrayDeque<Shown>()
    private var output: List<Cue>? = null
    private var positionUs = 0L
    private var lastInputUs = C.TIME_UNSET
    private var ended = false

    private var session = 0
    private var early = false
    private var settingsRevision = LiveSubtitleTranslateSettings.revision
    private var pausedUntilMs = 0L
    private var lastEarlySeconds: Int? = null
    private var reported: ChannelCaptionLead.Status? = null

    init {
        LiveSubtitleTranslateSettings.load(appContext)
        ChannelCaptionLead.init(appContext)
    }

    override fun getName(): String = "Early" + decoder.name

    override fun setOutputStartTimeUs(outputStartTimeUs: Long) = decoder.setOutputStartTimeUs(outputStartTimeUs)

    override fun setPositionUs(positionUs: Long) {
        this.positionUs = positionUs
    }

    override fun dequeueInputBuffer(): SubtitleInputBuffer? {
        val aheadUs = if (early) READ_AHEAD_US else UNTOUCHED_READ_AHEAD_US
        if (ended || (lastInputUs != C.TIME_UNSET && lastInputUs > positionUs + aheadUs)) return null
        return freeInputs.removeFirstOrNull() ?: SubtitleInputBuffer()
    }

    override fun queueInputBuffer(inputBuffer: SubtitleInputBuffer) {
        if (inputBuffer.isEndOfStream) {
            ended = true
        } else {
            decode(inputBuffer)
        }
        inputBuffer.clear()
        freeInputs.addLast(inputBuffer)
    }

    private fun decode(input: SubtitleInputBuffer) {
        val data = input.data ?: return
        val timeUs = input.timeUs
        if (lastInputUs != C.TIME_UNSET && timeUs < lastInputUs - TIME_JUMP_US) {
            captions.clear()
            startOver()
        }
        lastInputUs = timeUs
        // The decoder holds data back until the position it was given, so it gets the data's own time.
        decoder.setPositionUs(timeUs)
        val target = decoder.dequeueInputBuffer() ?: return
        target.ensureSpaceForWrite(data.remaining())
        checkNotNull(target.data).put(data)
        target.timeUs = timeUs
        target.subsampleOffsetUs = input.subsampleOffsetUs
        target.flip()
        decoder.queueInputBuffer(target)
        for (i in 0 until MAX_OUTPUTS_PER_INPUT) {
            val decoded = decoder.dequeueOutputBuffer() ?: break
            val cues = decoded.getCues(decoded.timeUs)
            decoded.release()
            captions.addLast(Shown(timeUs, cues))
            if (early) planner.onCaption(LiveSubtitleTextPipeline.normalizeCueLines(cues.mapNotNull { it.text }), timeUs)
        }
    }

    override fun dequeueOutputBuffer(): SubtitleOutputBuffer? {
        val settings = LiveSubtitleTranslateSettings.values.value
        val leadSeconds = ChannelCaptionLead.seconds(channelKey())
        if (settingsRevision != LiveSubtitleTranslateSettings.revision) {
            settingsRevision = LiveSubtitleTranslateSettings.revision
            pausedUntilMs = 0L
        }
        val wanted = settings.ready && leadSeconds != ChannelCaptionLead.OFF
        if (wanted != early) switchTo(wanted)

        val due = dueCaption()
        if (early) {
            showEarly(settings, leadSeconds)
        } else {
            if (due != null) output = due.cues
            report(if (settings.ready) ChannelCaptionLead.Status(channelKey(), null, null) else null)
        }

        output?.let { cues ->
            output = null
            return Output().apply { setContent(positionUs, Cues(cues), 0L) }
        }
        if (ended && captions.isEmpty()) return Output().apply { addFlag(C.BUFFER_FLAG_END_OF_STREAM) }
        return null
    }

    /** The channel's own caption that became current since the last call, if any. */
    private fun dueCaption(): Shown? {
        var due: Shown? = null
        while (captions.isNotEmpty() && captions.first().timeUs <= positionUs) due = captions.removeFirst()
        return due
    }

    private fun switchTo(early: Boolean) {
        startOver()
        this.early = early
        output = emptyList()
        if (early) {
            // Read ahead of the picture before the switch.
            for (caption in captions) {
                planner.onCaption(LiveSubtitleTextPipeline.normalizeCueLines(caption.cues.mapNotNull { it.text }), caption.timeUs)
            }
        }
    }

    private fun report(status: ChannelCaptionLead.Status?) {
        if (status == reported) return
        reported = status
        ChannelCaptionLead.report(status)
    }

    private fun showEarly(settings: LiveSubtitleTranslateSettings.Values, leadSeconds: Int) {
        while (true) {
            val answer = answers.poll() ?: break
            if (answer.session != session) continue
            planner.onTranslated(answer.id, answer.translated)
            val pauseMs = LiveSubtitleApiClient.pauseAfterFailureMs(answer.httpCode)
            if (pauseMs > 0L) {
                pausedUntilMs = if (pauseMs == Long.MAX_VALUE) pauseMs else SystemClock.elapsedRealtime() + pauseMs
            }
        }
        val knownToUs = maxOf(positionUs, if (lastInputUs == C.TIME_UNSET) positionUs else lastInputUs)
        planner.advance(positionUs, knownToUs) { ChannelCaptionLead.leadUs(leadSeconds, it) }
        while (true) translate(settings, planner.nextToTranslate(positionUs) ?: break)
        report(ChannelCaptionLead.Status(channelKey(), ((knownToUs - positionUs) / 1_000_000L).toInt(), lastEarlySeconds))
    }

    private fun translate(settings: LiveSubtitleTranslateSettings.Values, item: EarlyCaptionPlanner.Item) {
        val key = "${settings.targetLanguage.id}|${item.source}"
        val known = cache.get(key)
        if (known != null || SystemClock.elapsedRealtime() < pausedUntilMs) {
            planner.onTranslated(item.id, known)
            return
        }
        val startedIn = session
        val recent = contextWindow.snapshot()
        val subject = CaptionSubject.describe()
        scope.launch {
            when (val result = LiveSubtitleApiClient.translate(settings, item.source, recent, subject)) {
                is LiveSubtitleApiClient.Result.Success -> {
                    LiveSubtitleTranslateSettings.setLastError(null)
                    cache.put(key, result.text)
                    if (startedIn == session) contextWindow.add(item.source, result.text)
                    answers.add(Answer(startedIn, item.id, result.text, 0))
                }
                is LiveSubtitleApiClient.Result.Failure -> {
                    LiveSubtitleTranslateSettings.setLastError(result.reason)
                    answers.add(Answer(startedIn, item.id, null, result.httpCode))
                }
            }
        }
    }

    private fun display(line: EarlyCaptionPlanner.Line?) {
        if (line == null) {
            output = emptyList()
            return
        }
        lastEarlySeconds = Math.round((line.startUs - positionUs) / 1_000_000f)
        val mode = LiveSubtitleTranslateSettings.values.value.displayMode
        output = listOf(
            Cue.Builder()
                .setText(LiveSubtitleTextPipeline.formatDisplayText(line.source, line.translated, mode, ChineseWords::starts))
                .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMultiRowAlignment(Layout.Alignment.ALIGN_CENTER)
                .setZIndex(FINISHED_Z_INDEX)
                .build()
        )
    }

    /** Forgets everything planned so far; answers still on their way are ignored. */
    private fun startOver() {
        session++
        planner.reset()
        contextWindow.clear()
        lastEarlySeconds = null
    }

    override fun flush() {
        startOver()
        decoder.flush()
        captions.clear()
        output = null
        positionUs = 0L
        lastInputUs = C.TIME_UNSET
        ended = false
    }

    override fun release() {
        startOver()
        scope.cancel()
        decoder.release()
        report(null)
    }

    private class Output : SubtitleOutputBuffer() {
        override fun release() = clear()
    }

    /** One set of cues from its start on. */
    private class Cues(private val cues: List<Cue>) : Subtitle {
        override fun getNextEventTimeIndex(timeUs: Long): Int = C.INDEX_UNSET
        override fun getEventTimeCount(): Int = 1
        override fun getEventTime(index: Int): Long = 0L
        override fun getCues(timeUs: Long): List<Cue> = cues
    }

    companion object {
        /** Marks a cue that is ready to show, so [LiveSubtitleTranslateTextOutput] leaves it alone. */
        private const val FINISHED_Z_INDEX = 608_001

        fun isFinished(cueGroup: CueGroup): Boolean = cueGroup.cues.any { it.zIndex == FINISHED_Z_INDEX }

        /** Shared, so a source that starts over after a reconnect does not pay for the same sentences again. */
        private val cache = TranslationLruCache(256)

        /** The longest lead, a whole sentence and the time to translate it. */
        private const val READ_AHEAD_US = 20_000_000L
        private const val UNTOUCHED_READ_AHEAD_US = 500_000L
        private const val TIME_JUMP_US = 1_000_000L
        private const val MAX_OUTPUTS_PER_INPUT = 4
    }
}
