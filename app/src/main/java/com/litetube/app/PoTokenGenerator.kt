package com.litetube.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.YoutubePoTokenResult
import java.util.concurrent.locks.ReentrantLock

/**
 * PoToken minting for the fork extractor's MWEB player requests,
 * adapted from LibreTube's PoTokenGenerator.kt (GPL-3.0-or-later,
 * https://github.com/libre-tube/LibreTube).
 *
 * IMPORTANT ADAPTATION: the fork extractor does NOT have upstream
 * NewPipeExtractor's `PoTokenProvider` interface. Instead it calls
 * `NewPipe.setYoutubePoTokenResolver(Function<String,
 * YoutubePoTokenResult>)` (NewPipe.java:186-193), and the resolver
 * result is dereferenced immediately in
 * `YoutubeStreamExtractor.fetchMwebJsonPlayer` — a null return
 * would throw a NullPointerException. So [resolve] NEVER returns
 * null: if WebView token minting fails it returns a result with an
 * EMPTY playerPoToken (visitorData + clientVersion still valid), so
 * getInfo() still surfaces streams and the failure stays visible
 * in the logs / SABR diagnostics instead of breaking playback.
 *
 * visitorData: the fork has no `ofWebClient()` factory (its
 * `InnertubeClientRequestInfo` constructors are private), so the
 * visitor_id request is built by hand with the WEB client values,
 * mirroring `YoutubeParsingHelper.prepareJsonBuilder`'s body shape.
 */
object PoTokenGenerator {
    private val TAG = PoTokenGenerator::class.simpleName

    // token expires after 5 min (same as LibreTube's WEB_PO_TOKEN_EXPIRATION_MS)
    private const val WEB_PO_TOKEN_EXPIRATION_MS = 300_000L

    private var webPoTokenGenerator: PoTokenWebView? = null
    private var visitorData: String? = null
    private var poToken: String? = null
    private var poTokenExpirationTime: Long = 0L

    private val webPoTokenGenLock = WebPoTokenGenLock()

    /**
     * The resolver registered with the fork extractor. Called from
     * getInfo() on Dispatchers.IO. Must never return null.
     */
    fun resolve(videoId: String): YoutubePoTokenResult {
        val clientVersion = try {
            YoutubeParsingHelper.getClientVersion()
        } catch (e: Exception) {
            Log.e(TAG, "getClientVersion failed: ${e.message}", e)
            throw e
        }
        val visitor = getVisitorData()

        // Mint a fresh token (WebView + BotGuard). On any failure,
        // return an EMPTY token rather than null so the player
        // request still goes out and streams still surface.
        val token = try {
            getWebClientPoToken(videoId)
        } catch (e: Exception) {
            Log.w(TAG, "poToken minting failed for $videoId, continuing with empty token: ${e.message}", e)
            ""
        }
        return YoutubePoTokenResult(visitor, clientVersion, token)
    }

    /**
     * Returns the cached WebView poToken if it is still valid,
     * otherwise mints a new one. Returns "" when minting is not
     * possible (no WebView) or fails.
     */
    fun getCachedWebClientPoToken(): String {
        return if (poToken != null && poTokenExpirationTime > System.currentTimeMillis()) {
            poToken!!
        } else {
            ""
        }
    }

    // (v1.14.0) Public, not private: SabrClient.generatePoToken()
    // calls this (Stage 2 merge blocker — the private visibility
    // broke the SABR client build). Same behaviour as before.
    fun getWebClientPoToken(videoId: String): String {
        val cached = getCachedWebClientPoToken()
        if (cached.isNotEmpty()) return cached

        val token = runBlocking {
            if (webPoTokenGenerator?.isExpired() == true) {
                closeWebView()
                webPoTokenGenerator = null
            }
            webPoTokenGenLock.lock()
            try {
                val generator = webPoTokenGenerator ?: run {
                    if (!supportsWebView()) {
                        throw PoTokenException("WebView is not supported on this device")
                    }
                    PoTokenWebView.newPoTokenGenerator(LiteTubeApp.instance).also {
                        webPoTokenGenerator = it
                    }
                }
                generator.generatePoToken(videoId)
            } catch (e: Exception) {
                // retry once with a fresh WebView (LibreTube does the same)
                closeWebView()
                webPoTokenGenerator = null
                if (!supportsWebView()) throw e
                val generator = PoTokenWebView.newPoTokenGenerator(LiteTubeApp.instance)
                webPoTokenGenerator = generator
                generator.generatePoToken(videoId)
            } finally {
                webPoTokenGenLock.unlock()
            }
        }
        poToken = token
        poTokenExpirationTime = System.currentTimeMillis() + WEB_PO_TOKEN_EXPIRATION_MS
        return token
    }

    private fun getVisitorData(): String {
        visitorData?.let { return it }
        val clientVersion = YoutubeParsingHelper.getClientVersion()
        val localization = NewPipe.getPreferredLocalization()
        val contentCountry = NewPipe.getPreferredContentCountry()
        val body = JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB")
                    put("clientVersion", clientVersion)
                    put("clientScreen", "WATCH")
                    put("platform", "DESKTOP")
                    put("hl", localization.localizationCode)
                    put("gl", contentCountry.countryCode)
                    put("utcOffsetMinutes", 0)
                })
                put("request", JSONObject().apply {
                    put("internalExperimentFlags", JSONArray())
                    put("useSsl", true)
                })
                put("user", JSONObject().apply {
                    put("lockedSafetyMode", false)
                })
            })
        }.toString()
        val response = NewPipe.getDownloader().post(
            YoutubeParsingHelper.YOUTUBEI_V1_URL + "visitor_id?prettyPrint=false",
            YoutubeParsingHelper.getYouTubeHeaders(),
            body.toByteArray(Charsets.UTF_8)
        )
        val visitor = JSONObject(response.responseBody())
            .getJSONObject("responseContext")
            .getString("visitorData")
        visitorData = visitor
        Log.i(TAG, "visitorData minted (len=${visitor.length})")
        return visitor
    }

    private fun supportsWebView(): Boolean {
        return try {
            CookieManager.getInstance()
            true
        } catch (e: Exception) {
            Log.w(TAG, "WebView not supported: ${e.message}")
            false
        }
    }

    private fun closeWebView() {
        // WebView.destroy() must run on the main thread; post it
        // there and drop the reference immediately.
        val generator = webPoTokenGenerator
        webPoTokenGenerator = null
        if (generator != null) {
            Handler(Looper.getMainLooper()).post { generator.close() }
        }
    }

    private class WebPoTokenGenLock : ReentrantLock()
}
