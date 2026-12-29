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
    private val initial: LiveSubtitleTranslateSettings.Values,
    private val onSave: (LiveSubtitleTranslateSettings.Values) -> Unit,
    port: Int,
) : NanoHTTPD(port) {

    val path: String = "/" + UUID.randomUUID().toString().take(8)

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != path) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        if (session.method != Method.POST) {
            return page(initial, message = null, error = false)
        }
        val length = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 1..8_000) {
            return page(initial, message = "提交内容无效 / Invalid request", error = true)
        }
        val body = HashMap<String, String>()
        runCatching { session.parseBody(body) }
        @Suppress("DEPRECATION")
        val params = session.parms

        val provider = LiveSubtitleTranslateSettings.Provider.fromId(params["provider"])
        val typedKey = params["api_key"]?.trim().orEmpty()
        val finalKey = typedKey.ifEmpty { initial.apiKey }
        val customBaseUrl = params["base_url"]?.trim().orEmpty()
        val customModel = params["model"]?.trim().orEmpty()
        val targetLang = LiveSubtitleTranslateSettings.TargetLanguage.fromId(params["lang"])
        val displayMode = LiveSubtitleTranslateSettings.DisplayMode.fromId(params["mode"])

        if (finalKey.isEmpty()) {
            return page(initial, message = "请填写 API Key / Please enter an API Key", error = true)
        }
        if (customBaseUrl.isNotEmpty() && !customBaseUrl.startsWith("http://") && !customBaseUrl.startsWith("https://")) {
            return page(initial, message = "API 地址必须以 https:// 或 http:// 开头", error = true)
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
        onSave(updated)
        return page(updated, message = "已保存到电视！可以关闭此页面。 / Saved to TV!", error = false)
    }

    private fun esc(s: String): String = TextUtils.htmlEncode(s)

    private fun page(
        v: LiveSubtitleTranslateSettings.Values,
        message: String?,
        error: Boolean,
    ): Response {
        val statusHtml = message?.let {
            val bg = if (error) "#4a1c1c" else "#163b27"
            "<div style=\"background:$bg;padding:12px;border-radius:8px;margin-bottom:14px\">${esc(it)}</div>"
        }.orEmpty()
        val keyPlaceholder = if (v.hasApiKey) "已保存（留空则保持不变） / Saved (leave blank to keep)" else "sk-..."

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
<form method="post" action="$path">
  <label for="provider">服务商 / Provider</label>
  <select id="provider" name="provider" onchange="onProviderChange()">
    <option value="deepseek" ${if (v.provider == LiveSubtitleTranslateSettings.Provider.DEEPSEEK) "selected" else ""}>DeepSeek (推荐 · deepseek-flash)</option>
    <option value="gemini" ${if (v.provider == LiveSubtitleTranslateSettings.Provider.GEMINI) "selected" else ""}>Google Gemini (gemini-2.5-flash-lite)</option>
    <option value="groq" ${if (v.provider == LiveSubtitleTranslateSettings.Provider.GROQ) "selected" else ""}>Groq (llama-3.1-8b-instant)</option>
    <option value="custom" ${if (v.provider == LiveSubtitleTranslateSettings.Provider.CUSTOM) "selected" else ""}>自定义 OpenAI 兼容接口 / Custom</option>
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
  <input id="model" name="model" value="${esc(v.customModel)}" placeholder="${esc(v.provider.defaultModel)}" autocomplete="off" autocapitalize="off" spellcheck="false">

  <label for="base_url">接口地址（可选，留空用默认）/ Base URL (optional)</label>
  <input id="base_url" name="base_url" value="${esc(v.customBaseUrl)}" placeholder="${esc(v.provider.defaultBaseUrl)}" autocomplete="off" autocapitalize="off" spellcheck="false">
  <div class="hint">DeepSeek 默认使用 deepseek-flash，闲时看电视约 RM 0.07/小时。</div>

  <button type="submit">保存并开启 / Save &amp; Enable</button>
</form>
<script>
const defaults = {
  deepseek: { url: "https://api.deepseek.com/v1/chat/completions", model: "deepseek-flash" },
  gemini: { url: "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", model: "gemini-2.5-flash-lite" },
  groq: { url: "https://api.groq.com/openai/v1/chat/completions", model: "llama-3.1-8b-instant" },
  custom: { url: "https://api.deepseek.com/v1/chat/completions", model: "deepseek-flash" }
};
function onProviderChange() {
  const p = document.getElementById('provider').value;
  const d = defaults[p] || defaults.deepseek;
  document.getElementById('model').placeholder = d.model;
  document.getElementById('base_url').placeholder = d.url;
}
</script>
</body>
</html>"""
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    companion object {
        fun start(
            initial: LiveSubtitleTranslateSettings.Values,
            onSave: (LiveSubtitleTranslateSettings.Values) -> Unit,
        ): LiveSubtitleKeyServer? {
            for (port in 8140 until 8150) {
                try {
                    return LiveSubtitleKeyServer(initial, onSave, port).apply {
                        start(SOCKET_READ_TIMEOUT, false)
                    }
                } catch (_: Exception) {
                }
            }
            return null
        }
    }
}
