package com.nuvio.tv.livetv.translate

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local settings for real-time Live TV AI subtitle translation.
 * Stored in private SharedPreferences on this TV (API keys are never synced or backed up).
 */
object LiveSubtitleTranslateSettings {
    enum class Provider(
        val id: String,
        val displayName: String,
        val defaultBaseUrl: String,
        val defaultModel: String,
    ) {
        DEEPSEEK(
            id = "deepseek",
            displayName = "DeepSeek",
            defaultBaseUrl = "https://api.deepseek.com/v1/chat/completions",
            defaultModel = "deepseek-flash",
        ),
        GEMINI(
            id = "gemini",
            displayName = "Google Gemini",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            defaultModel = "gemini-2.5-flash-lite",
        ),
        GROQ(
            id = "groq",
            displayName = "Groq",
            defaultBaseUrl = "https://api.groq.com/openai/v1/chat/completions",
            defaultModel = "openai/gpt-oss-20b",
        ),
        CUSTOM(
            id = "custom",
            displayName = "Custom (OpenAI)",
            defaultBaseUrl = "https://api.deepseek.com/v1/chat/completions",
            defaultModel = "deepseek-flash",
        );

        fun next(): Provider = entries[(ordinal + 1) % entries.size]

        companion object {
            fun fromId(id: String?): Provider =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DEEPSEEK
        }
    }

    enum class TargetLanguage(val id: String, val label: String, val promptName: String) {
        ZH_CN("zh-CN", "简体中文", "Simplified Chinese"),
        ZH_TW("zh-TW", "繁體中文", "Traditional Chinese");

        fun next(): TargetLanguage = entries[(ordinal + 1) % entries.size]

        companion object {
            fun fromId(id: String?): TargetLanguage =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ZH_CN
        }
    }

    enum class DisplayMode(val id: String) {
        TRANSLATED_ONLY("translated_only"),
        BILINGUAL("bilingual");

        fun next(): DisplayMode = entries[(ordinal + 1) % entries.size]

        companion object {
            fun fromId(id: String?): DisplayMode =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: TRANSLATED_ONLY
        }
    }

    data class Values(
        val enabled: Boolean = false,
        val provider: Provider = Provider.DEEPSEEK,
        val apiKey: String = "",
        val customBaseUrl: String = "",
        val customModel: String = "",
        val targetLanguage: TargetLanguage = TargetLanguage.ZH_CN,
        val displayMode: DisplayMode = DisplayMode.TRANSLATED_ONLY,
    ) {
        val effectiveBaseUrl: String
            get() = customBaseUrl.trim().ifEmpty { provider.defaultBaseUrl }

        val effectiveModel: String
            get() = customModel.trim().ifEmpty { provider.defaultModel }

        val hasApiKey: Boolean
            get() = apiKey.trim().isNotEmpty()

        val ready: Boolean
            get() = enabled && hasApiKey && effectiveBaseUrl.startsWith("http")

        /**
         * These settings with [newProvider] picked. The key, address and model belong to the provider
         * they were entered for, so another provider starts without them.
         */
        fun switchedTo(newProvider: Provider): Values =
            if (newProvider == provider) this
            else copy(provider = newProvider, apiKey = "", customBaseUrl = "", customModel = "")
    }

    private const val FILE = "live_subtitle_translate"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
    private const val KEY_CUSTOM_MODEL = "custom_model"
    private const val KEY_TARGET_LANGUAGE = "target_language"
    private const val KEY_DISPLAY_MODE = "display_mode"

    private val _values = MutableStateFlow(Values())
    val values: StateFlow<Values> = _values.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile private var loaded = false

    @Volatile var revision: Int = 0
        private set

    fun setLastError(message: String?) {
        _lastError.value = message
    }

    @Synchronized
    fun load(context: Context): Values {
        if (!loaded) {
            val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            _values.value = Values(
                enabled = prefs.getBoolean(KEY_ENABLED, false),
                provider = Provider.fromId(prefs.getString(KEY_PROVIDER, null)),
                apiKey = prefs.getString(KEY_API_KEY, null).orEmpty().trim(),
                customBaseUrl = prefs.getString(KEY_CUSTOM_BASE_URL, null).orEmpty().trim(),
                customModel = prefs.getString(KEY_CUSTOM_MODEL, null).orEmpty().trim(),
                targetLanguage = TargetLanguage.fromId(prefs.getString(KEY_TARGET_LANGUAGE, null)),
                displayMode = DisplayMode.fromId(prefs.getString(KEY_DISPLAY_MODE, null)),
            )
            loaded = true
        }
        return _values.value
    }

    @Synchronized
    fun save(context: Context, change: (Values) -> Values): Values {
        val next = change(load(context)).let {
            it.copy(
                apiKey = it.apiKey.trim(),
                customBaseUrl = it.customBaseUrl.trim(),
                customModel = it.customModel.trim(),
            )
        }
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_PROVIDER, next.provider.id)
            .putString(KEY_API_KEY, next.apiKey)
            .putString(KEY_CUSTOM_BASE_URL, next.customBaseUrl)
            .putString(KEY_CUSTOM_MODEL, next.customModel)
            .putString(KEY_TARGET_LANGUAGE, next.targetLanguage.id)
            .putString(KEY_DISPLAY_MODE, next.displayMode.id)
            .apply()
        _values.value = next
        _lastError.value = null
        revision++
        return next
    }
}
