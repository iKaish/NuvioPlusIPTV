package com.nuvio.tv.livetv.translate

import com.nuvio.tv.livetv.data.ForkHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI-compatible Chat Completions client for live subtitle translation.
 * Works with DeepSeek (default: deepseek-flash), Google Gemini OpenAI endpoint, Groq, and custom endpoints.
 */
internal object LiveSubtitleApiClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        ForkHttp.builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    sealed class Result {
        data class Success(val text: String) : Result()
        data class Failure(val reason: String, val httpCode: Int = 0) : Result()
    }

    /**
     * How long to stop asking after a failed request: until the settings change when the key, balance,
     * model or address is the problem, a short while when there were too many requests.
     */
    fun pauseAfterFailureMs(httpCode: Int): Long = when (httpCode) {
        401, 402, 403, 404 -> Long.MAX_VALUE
        429 -> 30_000L
        else -> 0L
    }

    fun buildRequestJson(
        model: String,
        targetLanguage: LiveSubtitleTranslateSettings.TargetLanguage,
        text: String,
        recentContext: List<SlidingTranslationContext.PairEntry>,
        disableDeepSeekThinking: Boolean = false,
        groqReasoningModel: Boolean = false,
        subject: String? = null,
    ): String {
        val messages = JSONArray()
        messages.put(
            JSONObject()
                .put("role", "system")
                .put("content", LiveSubtitleTextPipeline.systemPrompt(targetLanguage, subject))
        )
        for (pair in recentContext) {
            messages.put(JSONObject().put("role", "user").put("content", pair.source))
            messages.put(JSONObject().put("role", "assistant").put("content", pair.target))
        }
        messages.put(JSONObject().put("role", "user").put("content", text))

        val root = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            // Reasoning counts toward the limit, so a reasoning model needs room left for the answer.
            .put("max_tokens", if (groqReasoningModel) 1024 else 256)
            .put("stream", false)
            .put("messages", messages)
        if (disableDeepSeekThinking) {
            root.put("thinking", JSONObject().put("type", "disabled"))
        }
        if (groqReasoningModel) {
            root.put("reasoning_effort", "low").put("include_reasoning", false)
        }
        return root.toString()
    }

    fun parseResponseJson(body: String): String? {
        val root = JSONObject(body)
        val choices = root.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val first = choices.optJSONObject(0) ?: return null
        val message = first.optJSONObject("message") ?: return null
        val content = message.optString("content", "").trim()
        if (content.isEmpty()) return null
        return LiveSubtitleTextPipeline.cleanModelOutput(content)
    }

    fun translate(
        settings: LiveSubtitleTranslateSettings.Values,
        text: String,
        recentContext: List<SlidingTranslationContext.PairEntry> = emptyList(),
        subject: String? = null,
    ): Result {
        val apiKey = settings.apiKey.trim()
        if (apiKey.isEmpty()) return Result.Failure("API Key 未设置")
        val url = settings.effectiveBaseUrl
        val model = settings.effectiveModel
        val isDeepSeek = settings.provider == LiveSubtitleTranslateSettings.Provider.DEEPSEEK ||
            url.contains("deepseek.com", ignoreCase = true) ||
            model.startsWith("deepseek-", ignoreCase = true)
        val payload = buildRequestJson(
            model = model,
            targetLanguage = settings.targetLanguage,
            text = text,
            recentContext = recentContext,
            subject = subject,
            disableDeepSeekThinking = isDeepSeek,
            groqReasoningModel = url.contains("groq.com", ignoreCase = true) &&
                model.contains("gpt-oss", ignoreCase = true),
        )

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val reason = when (response.code) {
                        401 -> "API Key 无效 (HTTP 401)"
                        402 -> "API 账户余额不足 (HTTP 402)"
                        404 -> "模型名称或接口地址错误 (HTTP 404)"
                        429 -> "请求过于频繁或额度超限 (HTTP 429)"
                        else -> "翻译请求失败 (HTTP ${response.code})"
                    }
                    return Result.Failure(reason, response.code)
                }
                val translated = parseResponseJson(body)
                if (translated.isNullOrEmpty()) {
                    Result.Failure("翻译返回为空")
                } else {
                    Result.Success(translated)
                }
            }
        } catch (e: IOException) {
            Result.Failure("网络连接失败: ${e.message?.take(40) ?: "timeout"}")
        } catch (e: Exception) {
            Result.Failure("翻译解析异常: ${e.message?.take(40) ?: "error"}")
        }
    }

    fun testConnection(settings: LiveSubtitleTranslateSettings.Values): Result =
        translate(settings, "Hello, welcome to live TV.")
}
