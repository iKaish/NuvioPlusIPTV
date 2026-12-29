package com.nuvio.tv.livetv.translate

import android.text.TextUtils
import fi.iki.elonen.NanoHTTPD
import java.util.UUID

/**
 * Local Wi-Fi phone setup page for entering the AI translation API key, provider, model,
 * target language, and display mode without typing on a TV remote.
 * Open only while the TV QR dialog is visible; never echoes saved API keys back.
 */
internal class LiveSubtitleKeyServer private constructor(
    initial: LiveSubtitleTranslateSettings.Values,
    selected: LiveSubtitleTranslateSettings.Provider,
    private val onSave: (LiveSubtitleTranslateSettings.Values) -> Unit,
    port: Int,
) : NanoHTTPD(port) {

    val path: String = "/" + UUID.randomUUID().toString().take(8)

    @Volatile private var saved = initial
    @Volatile private var picked = selected

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != path) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        if (session.method != Method.POST) {
            return page(saved, picked, message = null, error = false)
        }
        val length = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 1..8_000) {
            return page(saved, picked, message = "提交内容无效 / Invalid request", error = true)
        }
        val body = HashMap<String, String>()
        runCatching { session.parseBody(body) }
        @Suppress("DEPRECATION")
        val params = session.parms

        val provider = LiveSubtitleTranslateSettings.Provider.fromId(params["provider"])
        val typedKey = params["api_key"]?.trim().orEmpty()
        // A saved key is only kept for the provider it was entered for.
        val finalKey = typedKey.ifEmpty { saved.switchedTo(provider).apiKey }
        val customBaseUrl = params["base_url"]?.trim().orEmpty()
        val customModel = params["model"]?.trim().orEmpty()
        val targetLang = LiveSubtitleTranslateSettings.TargetLanguage.fromId(params["lang"])
        val displayMode = LiveSubtitleTranslateSettings.DisplayMode.fromId(params["mode"])

        if (finalKey.isEmpty()) {
            return page(saved, provider, message = "请填写 ${provider.displayName} 的 API Key / Please enter an API Key", error = true)
        }
        if (customBaseUrl.isNotEmpty() && !customBaseUrl.startsWith("http://") && !customBaseUrl.startsWith("https://")) {
            return page(saved, provider, message = "API 地址必须以 https:// 或 http:// 开头", error = true)
        }

        val updated = LiveSubtitleTranslateSettings.Values(
            enabled = true,
            provider = provider,
            apiKey = finalKey,
            customBaseUrl = if (customBaseUrl == provider.defaultBaseUrl) "" else customBaseUrl,
            customModel = if (customModel == provider.defaultModel) "" else customModel,
            targetLanguage = targetLang,
            displayMode = displayMode,
        )
        saved = updated
        picked = provider
        onSave(updated)
        return page(updated, provider, message = "已保存到电视！可以关闭此页面。 / Saved to TV!", error = false)
    }

    private fun esc(s: String): String = TextUtils.htmlEncode(s)

    private fun page(
        v: LiveSubtitleTranslateSettings.Values,
        picked: LiveSubtitleTranslateSettings.Provider,
        message: String?,
        error: Boolean,
    ): Response {
        val statusHtml = message?.let {
            val bg = if (error) "#4a1c1c" else "#163b27"
            "<div style=\"background:$bg;padding:12px;border-radius:8px;margin-bottom:14px\">${esc(it)}</div>"
        }.orEmpty()
        val savedKeyHint = if (v.hasApiKey) "已保存（留空则保持不变） / Saved (leave blank to keep)" else "sk-..."
        val shown = v.switchedTo(picked)
        val keyPlaceholder = if (shown.hasApiKey) savedKeyHint else "sk-..."

        val html = """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Live TV AI 字幕翻译设置</title>
<style>
body{font-family:system-ui,-apple-system,sans-serif;background:#0e1218;color:#eef2f7;margin:20px;max-width:520px}
h2{margin:0 0 6px 0;font-size:20px}
p.sub{color:#9aa6b8;font-size:13px;margin:0 0 18px 0}
label{display:block;font-size:13px;color:#b8c4d4;margin:14px 0 6px 0}
input,select,button{box-sizing:border-box;width:100%;font-size:16px;padding:12px;border-radius:8px;border:1px solid #2a3444;background:#171d27;color:#fff}
button{background:#2563eb;border:0;font-weight:600;margin-top:18px;cursor:pointer}
.hint{font-size:12px;color:#8291a6;margin-top:4px}
</style>
</head>
<body>
<h2>IPTV 直播 AI 字幕翻译</h2>
<p class="sub">Live TV AI Subtitle Translation Setup</p>
$statusHtml
<form id="setup" method="post" action="$path" data-provider="${v.provider.id}" data-key-hint="${esc(savedKeyHint)}" data-model="${esc(v.customModel)}" data-url="${esc(v.customBaseUrl)}">
  <label for="provider">服务商 / Provider</label>
  <select id="provider" name="provider" onchange="onProviderChange()">
    <option value="deepseek" ${if (picked == LiveSubtitleTranslateSettings.Provider.DEEPSEEK) "selected" else ""}>DeepSeek (推荐 · deepseek-flash)</option>
    <option value="gemini" ${if (picked == LiveSubtitleTranslateSettings.Provider.GEMINI) "selected" else ""}>Google Gemini (gemini-2.5-flash-lite)</option>
    <option value="groq" ${if (picked == LiveSubtitleTranslateSettings.Provider.GROQ) "selected" else ""}>Groq (${LiveSubtitleTranslateSettings.Provider.GROQ.defaultModel})</option>
    <option value="custom" ${if (picked == LiveSubtitleTranslateSettings.Provider.CUSTOM) "selected" else ""}>自定义 OpenAI 兼容接口 / Custom</option>
  </select>

  <label for="api_key">API Key</label>
  <input id="api_key" name="api_key" type="password" placeholder="${esc(keyPlaceholder)}" autocomplete="off" autocapitalize="off" spellcheck="false">

  <label for="lang">目标语言 / Target Language</label>
  <select id="lang" name="lang">
    <option value="zh-CN" ${if (v.targetLanguage == LiveSubtitleTranslateSettings.TargetLanguage.ZH_CN) "selected" else ""}>简体中文 (Simplified Chinese)</option>
    <option value="zh-TW" ${if (v.targetLanguage == LiveSubtitleTranslateSettings.TargetLanguage.ZH_TW) "selected" else ""}>繁體中文 (Traditional Chinese)</option>
  </select>

  <label for="mode">显示模式 / Display Mode</label>
  <select id="mode" name="mode">
    <option value="translated_only" ${if (v.displayMode == LiveSubtitleTranslateSettings.DisplayMode.TRANSLATED_ONLY) "selected" else ""}>仅显示中文 (Chinese only)</option>
    <option value="bilingual" ${if (v.displayMode == LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL) "selected" else ""}>中英双语 (Original + Chinese)</option>
  </select>

  <label for="model">模型名称（可选，留空用默认）/ Model (optional)</label>
  <input id="model" name="model" value="${esc(shown.customModel)}" placeholder="${esc(picked.defaultModel)}" autocomplete="off" autocapitalize="off" spellcheck="false">

  <label for="base_url">接口地址（可选，留空用默认）/ Base URL (optional)</label>
  <input id="base_url" name="base_url" value="${esc(shown.customBaseUrl)}" placeholder="${esc(picked.defaultBaseUrl)}" autocomplete="off" autocapitalize="off" spellcheck="false">
  <div class="hint">DeepSeek 默认使用 deepseek-flash，闲时看电视约 RM 0.07/小时。</div>

  <button type="submit">保存并开启 / Save &amp; Enable</button>
</form>
<script>
const defaults = {
  deepseek: { url: "https://api.deepseek.com/v1/chat/completions", model: "deepseek-flash" },
  gemini: { url: "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", model: "gemini-2.5-flash-lite" },
  groq: { url: "https://api.groq.com/openai/v1/chat/completions", model: "${LiveSubtitleTranslateSettings.Provider.GROQ.defaultModel}" },
  custom: { url: "https://api.deepseek.com/v1/chat/completions", model: "deepseek-flash" }
};
function onProviderChange() {
  const p = document.getElementById('provider').value;
  const d = defaults[p] || defaults.deepseek;
  const saved = document.getElementById('setup').dataset;
  const same = p === saved.provider;
  const key = document.getElementById('api_key');
  const model = document.getElementById('model');
  const url = document.getElementById('base_url');
  key.placeholder = same ? saved.keyHint : 'sk-...';
  model.value = same ? saved.model : '';
  model.placeholder = d.model;
  url.value = same ? saved.url : '';
  url.placeholder = d.url;
}
</script>
</body>
</html>"""
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    companion object {
        fun start(
            initial: LiveSubtitleTranslateSettings.Values,
            selected: LiveSubtitleTranslateSettings.Provider,
            onSave: (LiveSubtitleTranslateSettings.Values) -> Unit,
        ): LiveSubtitleKeyServer? {
            for (port in 8140 until 8150) {
                try {
                    return LiveSubtitleKeyServer(initial, selected, onSave, port).apply {
                        start(SOCKET_READ_TIMEOUT, false)
                    }
                } catch (_: Exception) {
                }
            }
            return null
        }
    }
}
