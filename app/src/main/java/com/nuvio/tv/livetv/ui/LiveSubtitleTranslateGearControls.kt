package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.tv.R
import com.nuvio.tv.livetv.translate.ChannelCaptionLead
import com.nuvio.tv.livetv.translate.LiveSubtitleTranslateSettings

/** Quick AI Chinese subtitle translation controls inside the Live TV player Subtitles menu. */
@Composable
internal fun LiveSubtitleTranslateGearControls(
    rowSp: TextUnit,
    modern: Boolean,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { LiveSubtitleTranslateSettings.load(context) }
    val s by LiveSubtitleTranslateSettings.values.collectAsState()
    val lastError by LiveSubtitleTranslateSettings.lastError.collectAsState()
    val leads by ChannelCaptionLead.values.collectAsState()
    val leadStatus by ChannelCaptionLead.status.collectAsState()

    if (modern) {
        LiveText(
            stringResource(R.string.iptv_ai_translate_gear_section),
            size = 11.sp,
            weight = FontWeight.SemiBold,
            color = Color.White.copy(alpha = 0.55f),
            modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 2.dp)
        )
    }

    GearRow(
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            if (s.hasApiKey) {
                LiveSubtitleTranslateSettings.save(context) { it.copy(enabled = !it.enabled) }
            }
        }
    ) { focused ->
        LiveText(
            stringResource(R.string.iptv_ai_translate_gear_toggle),
            size = rowSp,
            weight = if (focused || s.ready) FontWeight.Bold else FontWeight.Medium,
            color = gearText(focused),
            modifier = Modifier.weight(1f)
        )
        LiveText(
            if (s.ready) "✓" else if (!s.hasApiKey) stringResource(R.string.iptv_ai_translate_key_none) else stringResource(R.string.playback_afr_off),
            size = rowSp,
            color = gearText(focused, dim = true)
        )
    }

    if (!s.hasApiKey) {
        LiveText(
            stringResource(R.string.iptv_ai_translate_gear_no_key),
            size = 11.sp,
            color = Color.White.copy(alpha = 0.65f),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
        )
    } else if (s.enabled) {
        GearRow(
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                LiveSubtitleTranslateSettings.save(context) { it.copy(displayMode = it.displayMode.next()) }
            }
        ) { focused ->
            LiveText(
                stringResource(R.string.iptv_ai_translate_display_mode),
                size = rowSp,
                weight = if (focused) FontWeight.Bold else FontWeight.Medium,
                color = gearText(focused),
                modifier = Modifier.weight(1f)
            )
            LiveText(
                stringResource(
                    if (s.displayMode == LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL) {
                        R.string.iptv_ai_translate_mode_bilingual
                    } else {
                        R.string.iptv_ai_translate_mode_only
                    }
                ),
                size = 12.sp,
                color = gearText(focused, dim = true)
            )
        }
        GearRow(
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                LiveSubtitleTranslateSettings.save(context) { it.copy(targetLanguage = it.targetLanguage.next()) }
            }
        ) { focused ->
            LiveText(
                stringResource(R.string.iptv_ai_translate_language),
                size = rowSp,
                weight = if (focused) FontWeight.Bold else FontWeight.Medium,
                color = gearText(focused),
                modifier = Modifier.weight(1f)
            )
            LiveText(
                s.targetLanguage.label,
                size = 12.sp,
                color = gearText(focused, dim = true)
            )
        }
        // Live captions run seconds behind the speech: how early to show this channel's, kept for this channel.
        val status = leadStatus
        val channelKey = status?.channelKey
        if (channelKey != null) {
            val lead = leads[channelKey] ?: ChannelCaptionLead.AUTO
            SubtitleAdjustmentRow(
                label = stringResource(R.string.iptv_ai_translate_lead),
                valueLabel = when (lead) {
                    ChannelCaptionLead.AUTO -> stringResource(R.string.iptv_ai_translate_lead_auto)
                    ChannelCaptionLead.OFF -> stringResource(R.string.playback_afr_off)
                    else -> stringResource(R.string.iptv_ai_translate_lead_seconds, lead)
                },
                value = lead,
                range = ChannelCaptionLead.AUTO..ChannelCaptionLead.MAX_SECONDS,
                step = 1,
                onChange = { ChannelCaptionLead.set(channelKey, it) },
            )
            val ahead = status.aheadSeconds
            val early = status.earlySeconds
            if (ahead != null && early != null) {
                LiveText(
                    stringResource(R.string.iptv_ai_translate_lead_status, ahead, early.coerceAtLeast(0)),
                    size = 11.sp,
                    color = Color.White.copy(alpha = 0.65f),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
        }
        lastError?.let { err ->
            LiveText(
                err,
                size = 11.sp,
                color = Color(0xFFFFB4A9),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
            )
        }
    }
}
