package com.nuvio.tv.ui.screens.settings

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nuvio.tv.R
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.livetv.translate.LiveSubtitleApiClient
import com.nuvio.tv.livetv.translate.LiveSubtitleKeyServer
import com.nuvio.tv.livetv.translate.LiveSubtitleTranslateSettings
import com.nuvio.tv.livetv.ui.LiveDialog
import com.nuvio.tv.livetv.ui.LiveFocusRow
import com.nuvio.tv.livetv.ui.LiveText
import com.nuvio.tv.livetv.ui.LiveTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings > Live TV > Playback > Picture, Sound & Clock: AI live subtitle translation rows. */
@Composable
internal fun LiveSubtitleTranslateSettingsRows() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { LiveSubtitleTranslateSettings.load(context) }
    val s by LiveSubtitleTranslateSettings.values.collectAsState()
    val lastError by LiveSubtitleTranslateSettings.lastError.collectAsState()
    var editing by remember { mutableStateOf(false) }

    SettingsToggleRow(
        title = stringResource(R.string.iptv_ai_translate_title),
        subtitle = stringResource(R.string.iptv_ai_translate_subtitle),
        checked = s.enabled,
        onToggle = {
            val next = !s.enabled
            LiveSubtitleTranslateSettings.save(context) { it.copy(enabled = next) }
            if (next && !s.hasApiKey) editing = true
        }
    )
    SettingsActionRow(
        title = stringResource(R.string.iptv_ai_translate_setup),
        subtitle = stringResource(R.string.iptv_ai_translate_setup_desc),
        value = if (s.hasApiKey) {
            stringResource(R.string.iptv_ai_translate_key_set, s.provider.displayName)
        } else {
            stringResource(R.string.iptv_ai_translate_key_none)
        },
        leadingIcon = Icons.Default.VpnKey,
        onClick = { editing = true }
    )
    SettingsActionRow(
        title = stringResource(R.string.iptv_ai_translate_language),
        subtitle = s.effectiveModel,
        value = s.targetLanguage.label,
        leadingIcon = Icons.Default.Translate,
        onClick = {
            LiveSubtitleTranslateSettings.save(context) { it.copy(targetLanguage = it.targetLanguage.next()) }
        }
    )
    SettingsActionRow(
        title = stringResource(R.string.iptv_ai_translate_display_mode),
        subtitle = s.provider.displayName,
        value = stringResource(
            if (s.displayMode == LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL) {
                R.string.iptv_ai_translate_mode_bilingual
            } else {
                R.string.iptv_ai_translate_mode_only
            }
        ),
        onClick = {
            LiveSubtitleTranslateSettings.save(context) { it.copy(displayMode = it.displayMode.next()) }
        }
    )
    lastError?.let { err ->
        SettingsNote(err, tone = SettingsNoteTone.Warning)
    }
    if (editing) {
        LiveSubtitleTranslateKeyDialog(current = s, onDone = { editing = false })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveSubtitleTranslateKeyDialog(
    current: LiveSubtitleTranslateSettings.Values,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf(current.provider) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf<LiveSubtitleKeyServer?>(null) }
    var address by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { server?.stop() } }

    val field = remember { FocusRequester() }
    val phoneBtn = remember { FocusRequester() }

    fun saveDirect() {
        val trimmed = input.trim()
        if (trimmed.isEmpty() && !current.hasApiKey) {
            statusText = context.getString(R.string.iptv_ai_translate_key_invalid)
            return
        }
        LiveSubtitleTranslateSettings.save(context) {
            it.copy(
                enabled = true,
                provider = provider,
                apiKey = trimmed.ifEmpty { it.apiKey },
            )
        }
        onDone()
    }

    fun startPhoneServer() {
        val ip = DeviceIpAddress.get(context)
        if (ip == null) {
            statusText = context.getString(R.string.error_network_required)
            return
        }
        val main = Handler(Looper.getMainLooper())
        val running = server ?: LiveSubtitleKeyServer.start(current.copy(provider = provider)) { updated ->
            main.postDelayed({
                LiveSubtitleTranslateSettings.save(context) { updated }
                onDone()
            }, 900L)
        }
        if (running == null) {
            statusText = context.getString(R.string.error_server_ports_unavailable)
            return
        }
        server = running
        address = "http://$ip:${running.listeningPort}${running.path}"
        statusText = null
    }

    fun runTest() {
        if (testing) return
        val testValues = current.copy(
            enabled = true,
            provider = provider,
            apiKey = input.trim().ifEmpty { current.apiKey },
        )
        if (!testValues.hasApiKey) {
            statusText = context.getString(R.string.iptv_ai_translate_key_invalid)
            return
        }
        testing = true
        statusText = context.getString(R.string.iptv_ai_translate_testing)
        scope.launch {
            val result = withContext(Dispatchers.IO) { LiveSubtitleApiClient.testConnection(testValues) }
            testing = false
            statusText = when (result) {
                is LiveSubtitleApiClient.Result.Success ->
                    context.getString(R.string.iptv_ai_translate_test_ok, result.text)
                is LiveSubtitleApiClient.Result.Failure -> result.reason
            }
        }
    }

    // Automatically open the phone QR code server right away so TV users don't need to type keys.
    LaunchedEffect(Unit) {
        startPhoneServer()
        delay(80)
        runCatching { phoneBtn.requestFocus() }
    }

    LiveDialog(onDismiss = onDone) {
        LiveText(stringResource(R.string.iptv_ai_translate_setup))
        Spacer(Modifier.height(10.dp))
        LiveText(
            "${stringResource(R.string.iptv_ai_translate_provider)}: ${provider.displayName} (${provider.defaultModel})",
            maxLines = 2
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.onPreviewKeyEvent { event ->
            if (event.key != Key.DirectionDown) false else {
                if (event.type == KeyEventType.KeyDown) phoneBtn.requestFocus()
                true
            }
        }) {
            LiveTextField(
                input,
                { input = it },
                stringResource(R.string.iptv_ai_translate_key_hint),
                focusRequester = field,
                password = true,
                onDone = ::saveDirect
            )
        }
        statusText?.let {
            Spacer(Modifier.height(6.dp))
            LiveText(it, maxLines = 3)
        }
        address?.let { url ->
            val qr = remember(url) { runCatching { QrCodeGenerator.generate(url, 420, margin = 1) }.getOrNull() }
            Spacer(Modifier.height(10.dp))
            LiveText(stringResource(R.string.iptv_ai_translate_phone_scan), maxLines = 3)
            if (qr != null) {
                Spacer(Modifier.height(6.dp))
                Image(qr.asImageBitmap(), contentDescription = null, modifier = Modifier.size(150.dp))
            }
            LiveText(url, maxLines = 2)
        }
        Spacer(Modifier.height(14.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LiveFocusRow(modifier = Modifier.focusRequester(phoneBtn), onClick = ::startPhoneServer) {
                LiveText(stringResource(R.string.iptv_ai_translate_phone))
            }
            LiveFocusRow(onClick = { provider = provider.next() }) {
                LiveText("${stringResource(R.string.iptv_ai_translate_provider)}: ${provider.displayName}")
            }
            LiveFocusRow(onClick = ::saveDirect) {
                LiveText(stringResource(R.string.action_save))
            }
            LiveFocusRow(onClick = ::runTest) {
                LiveText(stringResource(if (testing) R.string.iptv_ai_translate_testing else R.string.iptv_ai_translate_test))
            }
            if (current.hasApiKey) {
                LiveFocusRow(onClick = {
                    LiveSubtitleTranslateSettings.save(context) { it.copy(apiKey = "", enabled = false) }
                    onDone()
                }) {
                    LiveText(stringResource(R.string.action_clear))
                }
            }
            LiveFocusRow(onClick = onDone) {
                LiveText(stringResource(R.string.action_cancel))
            }
        }
    }
}
