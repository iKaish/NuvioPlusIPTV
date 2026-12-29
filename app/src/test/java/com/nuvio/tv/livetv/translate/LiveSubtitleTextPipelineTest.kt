package com.nuvio.tv.livetv.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSubtitleTextPipelineTest {

    @Test
    fun normalizeCueLines_cleansWhitespaceAndLineBreaks() {
        val out = LiveSubtitleTextPipeline.normalizeCueLines(
            listOf("  Hello   world \r\n", "   ", "This  is   live TV.  ")
        )
        assertEquals("Hello world\nThis is live TV.", out)
    }

    @Test
    fun isAlreadyChinese_detectsChineseAndAllowsEnglish() {
        assertTrue(LiveSubtitleTextPipeline.isAlreadyChinese("欢迎收看晚间新闻"))
        assertTrue(LiveSubtitleTextPipeline.isAlreadyChinese("NBA 季后赛直播"))
        assertFalse(LiveSubtitleTextPipeline.isAlreadyChinese("Welcome to evening news"))
        assertFalse(LiveSubtitleTextPipeline.isAlreadyChinese("♪ ♫"))
    }

    @Test
    fun isNonTranslatable_skipsMusicAndPunctuation() {
        assertTrue(LiveSubtitleTextPipeline.isNonTranslatable("♪ ♪"))
        assertTrue(LiveSubtitleTextPipeline.isNonTranslatable("..."))
        assertTrue(LiveSubtitleTextPipeline.isNonTranslatable("123"))
        assertFalse(LiveSubtitleTextPipeline.isNonTranslatable("Breaking news"))
    }

    @Test
    fun rollingCaptionDetectionAndDebounce() {
        val prev = "THE PRESIDENT SAID"
        val curr = "THE PRESIDENT SAID TODAY"
        assertTrue(LiveSubtitleTextPipeline.isRollingContinuation(prev, curr))
        assertEquals(450L, LiveSubtitleTextPipeline.computeDebounceMs(prev, curr))
        // Sentence-ending punctuation translates quickly
        assertEquals(150L, LiveSubtitleTextPipeline.computeDebounceMs(prev, "THE PRESIDENT SAID TODAY."))
    }

    @Test
    fun overlapsFindsScrolledLinesButNotNewCaptions() {
        assertTrue(LiveSubtitleTextPipeline.overlaps("FIRST LINE\nSECOND LINE\nTHIRD", "SECOND LINE\nTHIRD LINE\nFOURTH"))
        assertFalse(LiveSubtitleTextPipeline.overlaps("Good evening everyone.", "Here is the news."))
        assertFalse(LiveSubtitleTextPipeline.overlaps("", "Here is the news."))
    }

    @Test
    fun cleanModelOutput_removesQuotesAndFences() {
        assertEquals("你好，欢迎收看。", LiveSubtitleTextPipeline.cleanModelOutput("\"你好，欢迎收看。\""))
        assertEquals("你好", LiveSubtitleTextPipeline.cleanModelOutput("```text\n你好\n```"))
    }

    @Test
    fun formatDisplayText_handlesChineseOnlyAndBilingual() {
        assertEquals(
            "欢迎收看直播",
            LiveSubtitleTextPipeline.formatDisplayText(
                "Welcome to\nlive TV",
                "欢迎收看直播",
                LiveSubtitleTranslateSettings.DisplayMode.TRANSLATED_ONLY,
            )
        )
        assertEquals(
            "Welcome to live TV\n欢迎收看直播",
            LiveSubtitleTextPipeline.formatDisplayText(
                "Welcome to\nlive TV",
                "欢迎收看直播",
                LiveSubtitleTranslateSettings.DisplayMode.BILINGUAL,
            )
        )
    }

    @Test
    fun lruCacheEvictsOldestEntry() {
        val cache = TranslationLruCache(maxEntries = 2)
        cache.put("a", "1")
        cache.put("b", "2")
        assertEquals("1", cache.get("a")) // refreshes "a"
        cache.put("c", "3") // evicts "b"
        assertEquals("1", cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals("3", cache.get("c"))
    }

    @Test
    fun apiClientParsesOpenAiResponse() {
        val json = """{"choices":[{"message":{"role":"assistant","content":"“欢迎收看体育直播。”"}}]}"""
        assertEquals("欢迎收看体育直播。", LiveSubtitleApiClient.parseResponseJson(json))
    }

    @Test
    fun apiClientDisablesThinkingForDeepSeekOnly() {
        val dsPayload = LiveSubtitleApiClient.buildRequestJson(
            model = "deepseek-flash",
            targetLanguage = LiveSubtitleTranslateSettings.TargetLanguage.ZH_CN,
            text = "Goal!",
            recentContext = emptyList(),
            disableDeepSeekThinking = true,
        )
        assertTrue(dsPayload.contains("\"thinking\":{\"type\":\"disabled\"}"))

        val otherPayload = LiveSubtitleApiClient.buildRequestJson(
            model = "gemini-2.5-flash-lite",
            targetLanguage = LiveSubtitleTranslateSettings.TargetLanguage.ZH_CN,
            text = "Goal!",
            recentContext = emptyList(),
            disableDeepSeekThinking = false,
        )
        assertFalse(otherPayload.contains("\"thinking\""))
        assertFalse(otherPayload.contains("reasoning"))
    }

    @Test
    fun apiClientLeavesRoomForAnswerOnGroqReasoningModel() {
        val payload = LiveSubtitleApiClient.buildRequestJson(
            model = LiveSubtitleTranslateSettings.Provider.GROQ.defaultModel,
            targetLanguage = LiveSubtitleTranslateSettings.TargetLanguage.ZH_CN,
            text = "Goal!",
            recentContext = emptyList(),
            groqReasoningModel = true,
        )
        assertTrue(payload.contains("\"reasoning_effort\":\"low\""))
        assertTrue(payload.contains("\"include_reasoning\":false"))
        assertTrue(payload.contains("\"max_tokens\":1024"))
    }

    @Test
    fun failuresThatRepeatThemselvesStopTheRequests() {
        assertEquals(Long.MAX_VALUE, LiveSubtitleApiClient.pauseAfterFailureMs(401))
        assertEquals(Long.MAX_VALUE, LiveSubtitleApiClient.pauseAfterFailureMs(402))
        assertEquals(30_000L, LiveSubtitleApiClient.pauseAfterFailureMs(429))
        assertEquals(0L, LiveSubtitleApiClient.pauseAfterFailureMs(500))
        assertEquals(0L, LiveSubtitleApiClient.pauseAfterFailureMs(0))
    }

    @Test
    fun switchingProviderDropsTheOldKeyAddressAndModel() {
        val saved = LiveSubtitleTranslateSettings.Values(
            enabled = true,
            provider = LiveSubtitleTranslateSettings.Provider.DEEPSEEK,
            apiKey = "deepseek-key",
            customBaseUrl = "https://proxy.example/v1/chat/completions",
            customModel = "my-model",
        )
        assertEquals(saved, saved.switchedTo(LiveSubtitleTranslateSettings.Provider.DEEPSEEK))

        val gemini = saved.switchedTo(LiveSubtitleTranslateSettings.Provider.GEMINI)
        assertFalse(gemini.hasApiKey)
        assertFalse(gemini.ready)
        assertEquals(LiveSubtitleTranslateSettings.Provider.GEMINI.defaultBaseUrl, gemini.effectiveBaseUrl)
        assertEquals(LiveSubtitleTranslateSettings.Provider.GEMINI.defaultModel, gemini.effectiveModel)
    }
}
