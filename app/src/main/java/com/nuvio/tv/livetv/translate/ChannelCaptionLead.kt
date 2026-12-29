package com.nuvio.tv.livetv.translate

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How many seconds early translated captions are shown, per channel. Live captions are typed while people
 * speak and run seconds behind them; the player has already downloaded that part, so they can be moved forward.
 * Remembered per channel on this TV (channel key -> seconds, [OFF] = as the channel sends them), not synced.
 * Channels with none set use [autoUs].
 */
object ChannelCaptionLead {
    const val AUTO = -1
    const val OFF = 0
    const val MAX_SECONDS = 10

    /** Captions typed live, word by word: measured about 4.5 s behind the speech on CNBC. */
    private const val AUTO_LIVE_US = 5_000_000L

    /** Finished blocks belong to a recorded show and are on time; this covers the translation. */
    private const val AUTO_RECORDED_US = 1_000_000L

    private const val PREFS = "livetv_caption_lead"
    private var prefs: android.content.SharedPreferences? = null
    private val _values = MutableStateFlow<Map<String, Int>>(emptyMap())
    val values: StateFlow<Map<String, Int>> = _values.asStateFlow()

    /** The channel whose captions are on, how much is known ahead of the picture and how early the last line came. */
    data class Status(val channelKey: String?, val aheadSeconds: Int?, val earlySeconds: Int?)

    private val _status = MutableStateFlow<Status?>(null)
    val status: StateFlow<Status?> = _status.asStateFlow()

    internal fun report(status: Status?) {
        _status.value = status
    }

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _values.value = runCatching {
            p.all.mapNotNull { (k, v) -> (v as? Int)?.takeIf { it in OFF..MAX_SECONDS }?.let { k to it } }.toMap()
        }.getOrDefault(emptyMap())
    }

    /** The seconds set for this channel, or [AUTO]. */
    fun seconds(channelKey: String?): Int = channelKey?.let { _values.value[it] } ?: AUTO

    fun set(channelKey: String, seconds: Int) {
        val auto = seconds !in OFF..MAX_SECONDS
        _values.value = if (auto) _values.value - channelKey else _values.value + (channelKey to seconds)
        runCatching {
            prefs?.edit()?.apply { if (auto) remove(channelKey) else putInt(channelKey, seconds) }?.apply()
        }
    }

    internal fun leadUs(seconds: Int, wordByWord: Boolean): Long = when {
        seconds != AUTO -> seconds * 1_000_000L
        wordByWord -> AUTO_LIVE_US
        else -> AUTO_RECORDED_US
    }
}
