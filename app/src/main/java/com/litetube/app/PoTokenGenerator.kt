package com.litetube.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    private const val MAX_CACHED_TOKENS = 8

    private var webPoTokenGenerator: PoTokenWebView? = null
    private var visitorData: String? = null

    /** (Phase 1, v1.15.15) Tokens are content-bound to the videoId
     *  they were minted for (PoTokenWebView passes it as the
     *  BotGuard identifier), so the cache is keyed by videoId —
     *  the old single global token was reused across videos.
     *  Small LRU (access-ordered), each entry with its own expiry:
     *  min(mint+5min, the WebView's expirationInstant). Guarded by
     *  [cacheLock]; minting itself stays under webPoTokenGenLock. */
    private data class CachedToken(val token: String, val expiresAtMs: Long)

    private val cacheLock = Any()
    private val tokenCache =
        object : LinkedHashMap<String, CachedToken>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CachedToken>
            ): Boolean = size > MAX_CACHED_TOKENS
        }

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
     *
     * (v1.14.3 Stage II, item 26/D10) The cached token expires at
     * min(now+5min, the WebView's expirationInstant), computed when
     * the token was minted in [getWebClientPoToken]; the check
     * itself is unchanged.
     */
    /** Cached token for exactly this [videoId], or "" — never a
     *  token minted for a different video. */
    fun getCachedWebClientPoToken(videoId: String): String =
        synchronized(cacheLock) {
            val entry = tokenCache[videoId] ?: return ""
            if (entry.expiresAtMs > System.currentTimeMillis()) {
                entry.token
            } else {
                tokenCache.remove(videoId)
                ""
            }
        }

    /** Presence check only (diagnostics / retry logging): any
     *  unexpired cached token. Callers that will SEND a token must
     *  use the per-video overload above. */
    fun getCachedWebClientPoToken(): String =
        synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            tokenCache.entries.removeAll { it.value.expiresAtMs <= now }
            tokenCache.values.lastOrNull()?.token ?: ""
        }

    /**
     * (v1.14.3 Stage I, spec item 2) Drops the cached token and its
     * expiry so the next mint is fresh. Called by
     * [SabrClient.generatePoToken] on the attestation path (and by
     * the repository retry in Stage II) BEFORE minting; the
     * SabrClient keeps its previous token bytes locally until the
     * fresh mint succeeds, so a failed regen never leaves the
     * session token-less.
     */
    fun invalidateCachedToken() {
        synchronized(cacheLock) { tokenCache.clear() }
        Log.i(TAG, "invalidateCachedToken: cached poTokens cleared")
    }

    /**
     * (v1.15.13) Attestation refusal: discard the whole minter, not
     * just the cached token. When YouTube refuses a token, every
     * token from the same BotGuard minter is refused too, so
     * re-minting from the kept WebView (the old invalidateCachedToken
     * path) cannot recover — PipePipe's SabrAttestationRetryHandler
     * throws the minter away and resets the session. Here: close the
     * WebView, clear the token AND the visitorData, so the next mint
     * builds a fresh minter in a fresh session.
     */
    fun invalidateMinter() {
        invalidateCachedToken()
        visitorData = null
        closeWebView()
        Log.i(TAG, "invalidateMinter: BotGuard minter discarded, session reset")
    }

    // (v1.14.0) Public, not private: SabrClient.generatePoToken()
    // calls this (Stage 2 merge blocker — the private visibility
    // broke the SABR client build). Same behaviour as before.
    fun getWebClientPoToken(videoId: String): String {
        val cached = getCachedWebClientPoToken(videoId)
        // (v1.14.3 Stage V, item 58b) Cached-vs-fresh, length only —
        // never the token value.
        if (cached.isNotEmpty()) {
            Log.i(TAG, "getWebClientPoToken: cached poToken reused for $videoId (len=${cached.length})")
            return cached
        }

        val token = try {
            runBlocking {
                // (v1.15.2, P0-8) Bound the whole mint (create + JS)
                // to one budget: a WebView that never calls back used
                // to hang the caller forever. The budget covers the
                // retry below too, so the lock is never held across
                // an unbounded wait.
                withTimeout(PoTokenWebView.MINT_TIMEOUT_MS) {
                    webPoTokenGenLock.lock()
                    try {
                        // (Phase 1, v1.15.15) Expiry check INSIDE the
                        // lock: outside it, two minters could both
                        // close/replace the WebView concurrently.
                        if (webPoTokenGenerator?.isExpired() == true) {
                            closeWebView()
                            webPoTokenGenerator = null
                        }
                        val generator = webPoTokenGenerator ?: run {
                            if (!supportsWebView()) {
                                throw PoTokenException("WebView is not supported on this device")
                            }
                            PoTokenWebView.newPoTokenGenerator(LiteTubeApp.instance).also {
                                webPoTokenGenerator = it
                            }
                        }
                        generator.generatePoToken(videoId)
                    } catch (e: TimeoutCancellationException) {
                        // A timeout is terminal for this call — never
                        // retry it into a second wait; the outer catch
                        // below converts it to the named error.
                        throw e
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
            }
        } catch (e: TimeoutCancellationException) {
            // (v1.15.2, P0-8) The mint budget ran out: drop the
            // WebView and the cached token and surface a named error
            // so the SABR refresh ladder can run — never a silent
            // infinite stall.
            closeWebView()
            webPoTokenGenerator = null
            invalidateCachedToken()
            throw PoTokenException("mint timed out")
        }
        // (v1.14.3 Stage II, item 26/D10) Unified token clock: the
        // cached token expires at min(now+5min, the WebView's
        // expirationInstant), so a token the WebView considers dead is
        // never served from cache. Unknown WebView expiry (0) keeps
        // the old 5-minute behaviour. (Phase 1) Stored under this
        // videoId only.
        val webViewExpiry = webPoTokenGenerator?.expirationInstantMillis() ?: 0L
        val now = System.currentTimeMillis()
        val expiresAtMs = if (webViewExpiry > 0L) {
            minOf(now + WEB_PO_TOKEN_EXPIRATION_MS, webViewExpiry)
        } else {
            now + WEB_PO_TOKEN_EXPIRATION_MS
        }
        if (token.isNotEmpty()) {
            synchronized(cacheLock) {
                tokenCache[videoId] = CachedToken(token, expiresAtMs)
            }
        }
        if (webViewExpiry > 0L && webViewExpiry < now + WEB_PO_TOKEN_EXPIRATION_MS) {
            Log.i(TAG, "poToken cached until WebView expiry (webViewExpiryMs=$webViewExpiry)")
        }
        // (v1.14.3 Stage V, item 58b) Fresh mint, length only — never
        // the token value. (len 0 here means the mint returned an
        // empty token without throwing; callers treat that as missing.)
        Log.i(TAG, "getWebClientPoToken: minted fresh poToken for $videoId (len=${token.length})")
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
