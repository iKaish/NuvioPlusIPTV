package com.nuvio.tv.livetv.translate

/**
 * What is on right now, told to the translation model so it can guess names and topics right.
 * The player says which channel is on and the guide what it shows; read from the caption threads.
 */
internal object CaptionSubject {
    class Channel(val key: String, val name: String, val catchupTitle: String?)

    @Volatile var channel: () -> Channel? = { null }
    @Volatile var guideTitle: (channelKey: String) -> String? = { null }

    fun describe(): String? {
        val on = runCatching { channel() }.getOrNull() ?: return null
        val show = on.catchupTitle ?: runCatching { guideTitle(on.key) }.getOrNull()
        return describe(on.name, show)
    }

    fun describe(channelName: String, show: String?): String? {
        val parts = listOfNotNull(tidy(channelName), show?.let(::tidy)).distinct()
        return parts.joinToString(" - ").ifEmpty { null }
    }

    private fun tidy(text: String): String? =
        text.replace(Regex("""[\s"]+"""), " ").trim().take(MAX_CHARS).ifEmpty { null }

    private const val MAX_CHARS = 80
}
