package com.litetube.app

/**
 * (Phase 1, v1.15.15) One shared header set for every googlevideo /
 * YouTube request: playback, HEAD size probes and downloads.
 *
 * The old custom "LittleTube/1.0" User-Agent named the app on every
 * stream request and several paths sent no Origin at all. The UA now
 * matches the MWEB client that minted the stream URLs (same string
 * SabrClient sends), and Origin/Referer are always the YouTube
 * frontend, so a direct URL is fetched the way the client that
 * issued it would fetch it.
 */
object YoutubeHeaders {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val ORIGIN = "https://www.youtube.com"
    const val REFERER = "https://www.youtube.com/"

    /** For OkHttpDataSource.Factory.setDefaultRequestProperties. */
    val defaultRequestProperties: Map<String, String> = mapOf(
        "Origin" to ORIGIN,
        "Referer" to REFERER
    )
}
