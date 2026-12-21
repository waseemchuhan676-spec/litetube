package com.litetube.app

/**
 * Phase 3 (scoped): share-to-app / deep-link / clipboard link parsing.
 * Pure Kotlin (no Android types) so it is unit-testable on the JVM.
 *
 * Recognises YouTube links in any shared text (watch, youtu.be, shorts,
 * live, embed, music) and canonicalises them to a watch URL the existing
 * resolver understands. Also recognises direct media URLs
 * (.mp4/.m3u8/.mpd/.webm/.mp3/.m4a) so a pasted/shared media link can be
 * played directly without extraction.
 */
object VideoLinkParser {

    data class ParsedLink(
        /** Canonical URL to hand to the resolver/player. */
        val url: String,
        /** 11-char YouTube video id, or null for direct media. */
        val videoId: String?,
        /** True when [url] is a direct media file/stream, not a page. */
        val isDirectMedia: Boolean
    )

    private val urlRegex = Regex("""https?://[^\s<>"')\]]+""", RegexOption.IGNORE_CASE)
    private val idRegex = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val mediaExt = listOf(".mp4", ".m3u8", ".mpd", ".webm", ".mkv", ".mp3", ".m4a", ".aac", ".ogg")

    /** First recognisable link in [text], or null. */
    fun parse(text: String?): ParsedLink? {
        if (text.isNullOrBlank()) return null
        for (match in urlRegex.findAll(text)) {
            val raw = match.value.trimEnd('.', ',', ';', '!', '?')
            parseUrl(raw)?.let { return it }
        }
        // Bare 11-char id shared on its own.
        val trimmed = text.trim()
        if (idRegex.matches(trimmed)) return youtube(trimmed)
        return null
    }

    fun parseUrl(raw: String): ParsedLink? {
        val url = raw.trim()
        val lower = url.lowercase()
        val host = lower.substringAfter("://", "").substringBefore("/").substringBefore("?")
            .removePrefix("www.").removePrefix("m.")
        val isYoutube = host == "youtube.com" || host == "music.youtube.com" ||
            host == "youtu.be" || host == "youtube-nocookie.com"
        if (isYoutube) {
            extractYoutubeId(url, host)?.let { return youtube(it) }
            return null
        }
        val path = lower.substringBefore("?").substringBefore("#")
        if (mediaExt.any { path.endsWith(it) }) {
            return ParsedLink(url = url, videoId = null, isDirectMedia = true)
        }
        return null
    }

    private fun youtube(id: String) = ParsedLink(
        url = "https://www.youtube.com/watch?v=$id",
        videoId = id,
        isDirectMedia = false
    )

    private fun extractYoutubeId(url: String, host: String): String? {
        val afterHost = url.substringAfter(host, "")
        // youtu.be/<id>, /shorts/<id>, /live/<id>, /embed/<id>, /v/<id>
        val segments = afterHost.substringBefore("?").substringBefore("#")
            .split("/").filter { it.isNotEmpty() }
        if (host == "youtu.be") {
            segments.firstOrNull()?.takeIf { idRegex.matches(it) }?.let { return it }
        }
        if (segments.size >= 2 && segments[0] in setOf("shorts", "live", "embed", "v")) {
            segments[1].takeIf { idRegex.matches(it) }?.let { return it }
        }
        // watch?v=<id> (any param position)
        val query = url.substringAfter("?", "").substringBefore("#")
        for (pair in query.split("&")) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2 && kv[0] == "v" && idRegex.matches(kv[1])) return kv[1]
        }
        return null
    }
}
