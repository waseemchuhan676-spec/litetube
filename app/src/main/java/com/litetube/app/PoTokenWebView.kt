package com.litetube.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WebView-based poToken minting, adapted from LibreTube's PoTokenWebView.kt
 * (GPL-3.0-or-later, https://github.com/libre-tube/LibreTube).
 * Adaptations for LiteTube:
 * - Retrofit replaced with a plain OkHttp POST (same headers/body shape).
 * - The BotGuard HTML asset is app/src/main/assets/po_token.html
 *   (LibreTube's asset, copied verbatim).
 * - The WebView never loads network content itself (blockNetworkLoads):
 *   it only runs YouTube's BotGuard JS from the local asset, so it is
 *   locked to YouTube origins.
 *
 * NOTE (Phase 1, corrected v1.14.0): LibreTube's botguard request also sends an
 * "x-goog-api-key" header (the public YouTube web client key). The key IS
 * present in this file's makeBotguardServiceRequest() — the earlier note
 * claiming it was omitted was wrong (verified 8 Dec 2026: the header value
 * is a real 39-char AIzaSy key, and the shipped dex contains it too; the
 * "<redacted>" reading was display redaction, not file content). Token
 * minting is therefore not blocked by a missing key; if the jnn endpoint
 * rejects the request, the failure is elsewhere (network / BotGuard).
 */
class PoTokenWebView private constructor(
    context: Context,
    private val generatorContinuation: Continuation<PoTokenWebView>
) {
    private val webView = WebView(context)
    private val poTokenContinuations = mutableMapOf<String, Continuation<String>>()
    /** (v1.15.2, P0-8) Guards close(): a timed-out mint may already
     *  have closed this generator when closeWebView() runs, and
     *  destroy() must not run twice. */
    private var closed = false
    private val exceptionHandler = CoroutineExceptionHandler { _, exception ->
        onInitializationError(exception)
    }
    private lateinit var expirationInstant: Instant

    //region Initialization
    init {
        webView.settings.apply {
            //noinspection SetJavaScriptEnabled we want to use JavaScript!
            javaScriptEnabled = true
            safeBrowsingEnabled = false
            userAgentString = USER_AGENT
            blockNetworkLoads = true // the WebView does not need internet access
        }

        // so that we can run async functions and get back the result
        webView.addJavascriptInterface(this, JS_INTERFACE)
    }

    /**
     * Must be called right after instantiating [PoTokenWebView] to perform the actual
     * initialization. This will asynchronously go through all the steps needed to load BotGuard,
     * run it, and obtain an `integrityToken`.
     */
    private fun loadHtmlAndObtainBotguard(context: Context) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "loadHtmlAndObtainBotguard() called")
        }

        CoroutineScope(Dispatchers.IO).launch(exceptionHandler) {
            try {
                val html = context.assets.open("po_token.html").bufferedReader().use { it.readText() }
                withContext(Dispatchers.Main) {
                    webView.loadDataWithBaseURL(
                        "https://www.youtube.com",
                        html.replaceFirst(
                            "</script>",
                            // calls downloadAndRunBotguard() when the page has finished loading
                            "\n$JS_INTERFACE.downloadAndRunBotguard()</script>"
                        ),
                        "text/html",
                        "utf-8",
                        null,
                    )
                }
            } catch (e: Exception) {
                onInitializationError(e)
            }
        }
    }

    /**
     * Called during initialization by the JavaScript snippet appended to the HTML page content in
     * [loadHtmlAndObtainBotguard] after the WebView content has been loaded.
     */
    @JavascriptInterface
    fun downloadAndRunBotguard() {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "downloadAndRunBotguard() called")
        }

        CoroutineScope(Dispatchers.IO).launch(exceptionHandler) {
            val responseBody = makeBotguardServiceRequest(
                "https://www.youtube.com/api/jnn/v1/Create",
                listOf(REQUEST_KEY)
            )
            val parsedChallengeData = parseChallengeData(responseBody)
            withContext(Dispatchers.Main) {
                webView.evaluateJavascript(
                    """try {
                             data = $parsedChallengeData
                             runBotGuard(data).then(function (result) {
                                 this.webPoSignalOutput = result.webPoSignalOutput
                                 $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                             }, function (error) {
                                 $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                             })
                         } catch (error) {
                             $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                         }""",
                    null
                )
            }
        }
    }

    /**
     * Called during initialization by the JavaScript snippets from either
     * [downloadAndRunBotguard] or [onRunBotguardResult].
     */
    @JavascriptInterface
    fun onJsInitializationError(error: String) {
        if (BuildConfig.DEBUG) {
            Log.e(TAG, "Initialization error from JavaScript: $error")
        }
        onInitializationError(PoTokenException(error))
    }

    /**
     * Called during initialization by the JavaScript snippet from [downloadAndRunBotguard] after
     * obtaining the BotGuard execution output [botguardResponse].
     */
    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        CoroutineScope(Dispatchers.IO).launch(exceptionHandler) {
            val response = makeBotguardServiceRequest(
                "https://www.youtube.com/api/jnn/v1/GenerateIT",
                listOf(REQUEST_KEY, botguardResponse)
            )
            val (integrityToken, expirationTimeInSeconds) = parseIntegrityTokenData(response)

            // Leave 10 minutes of margin just to be sure — but
            // (Phase 1, v1.15.15) never let the margin eat the whole
            // lifetime: a short-lived integrity token (<= 600 s)
            // used to be born already expired.
            val marginSeconds = maxOf(
                expirationTimeInSeconds - 600,
                expirationTimeInSeconds / 2
            )
            expirationInstant = Instant.now().plusSeconds(marginSeconds)

            withContext(Dispatchers.Main) {
                webView.evaluateJavascript(
                    "this.integrityToken = $integrityToken"
                ) {
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "initialization finished, expiration=${expirationTimeInSeconds}s")
                    }
                    generatorContinuation.resume(this@PoTokenWebView)
                }
            }
        }
    }
    //endregion

    //region Obtaining poTokens
    suspend fun generatePoToken(identifier: String): String {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "generatePoToken() called with identifier $identifier")
        }
        // (v1.15.2, P0-8) Bound the mint: the JS callback may never
        // fire (dead WebView, swallowed BotGuard error), and without
        // a timeout playback stalls on a spinner forever.
        return withTimeout(MINT_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    poTokenContinuations.remove(identifier)
                    // Release the WebView on cancel so a timed-out mint
                    // does not leave a live renderer behind; close()
                    // must run on the main thread.
                    Handler(Looper.getMainLooper()).post { close() }
                }
                poTokenContinuations[identifier] = continuation
                val u8Identifier = stringToU8(identifier)
                // (Phase 1, v1.15.15) JSON-escape the identifier before
                // interpolating it into JS: a quote/backslash in it
                // must never break (or inject into) the snippet.
                val jsIdentifier = org.json.JSONObject.quote(identifier)

                Handler(Looper.getMainLooper()).post {
                    webView.evaluateJavascript(
                        """try {
                        identifier = $jsIdentifier
                        u8Identifier = $u8Identifier
                        poTokenU8 = obtainPoToken(webPoSignalOutput, integrityToken, u8Identifier)
                        poTokenU8String = ""
                        for (i = 0; i < poTokenU8.length; i++) {
                            if (i != 0) poTokenU8String += ","
                            poTokenU8String += poTokenU8[i]
                        }
                        $JS_INTERFACE.onObtainPoTokenResult(identifier, poTokenU8String)
                    } catch (error) {
                        $JS_INTERFACE.onObtainPoTokenError(identifier, error + "\n" + error.stack)
                    }""",
                    ) {}
                }
            }
        }
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] when an error occurs in calling the
     * JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenError(identifier: String, error: String) {
        if (BuildConfig.DEBUG) {
            Log.e(TAG, "obtainPoToken error from JavaScript: $error")
        }
        poTokenContinuations.remove(identifier)?.resumeWithException(PoTokenException(error))
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] with the original identifier and the
     * result of the JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
        if (BuildConfig.DEBUG) {
            // (v1.14.3 Stage IV, item 57) Length only — the old line
            // logged the full live poToken value.
            Log.d(TAG, "Generated poToken (before decoding): identifier=$identifier poTokenU8Length=${poTokenU8.length}")
        }
        val poToken = try {
            u8ToBase64(poTokenU8)
        } catch (t: Throwable) {
            poTokenContinuations.remove(identifier)?.resumeWithException(t)
            return
        }

        if (BuildConfig.DEBUG) {
            // (v1.14.3 Stage IV, item 57) Length only — the old line
            // logged the full live poToken value.
            Log.d(TAG, "Generated poToken: identifier=$identifier poTokenLength=${poToken.length}")
        }
        poTokenContinuations.remove(identifier)?.resume(poToken)
    }

    fun isExpired(): Boolean {
        return Instant.now().isAfter(expirationInstant)
    }

    /**
     * (v1.14.3 Stage II, item 26/D10) Epoch-millis of this WebView's
     * token expiry (set at init from the BotGuard response, minus the
     * 10-minute margin); 0 when the WebView has not finished
     * initialising. [PoTokenGenerator] caps the cached token at this
     * instant. Exposes the instant only — never a token value.
     */
    fun expirationInstantMillis(): Long =
        if (::expirationInstant.isInitialized) expirationInstant.toEpochMilli() else 0L
    //endregion

    //region Utils
    /**
     * POSTs [data] as a JSON array to the BotGuard service [url] and
     * returns the response body as a String. Same headers/body shape
     * as LibreTube's Retrofit call (see the NOTE at the top of this
     * file about the missing x-goog-api-key header).
     */
    private suspend fun makeBotguardServiceRequest(url: String, data: List<String>): String =
        withContext(Dispatchers.IO) {
            val body = JSONArray(data).toString()
                .toRequestBody("application/json+protobuf; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json+protobuf")
                .header("x-user-agent", "grpc-web-javascript/0.1")
                .header("x-goog-api-key", "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw")
                .post(body)
                .build()
            botguardClient.newCall(request).execute().use { response ->
                val responseBody = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    throw PoTokenException(
                        "BotGuard request to $url failed: HTTP ${response.code}"
                    )
                }
                responseBody
            }
        }

    /**
     * Handles any error happening during initialization, releasing resources and sending the error
     * to [generatorContinuation].
     */
    private fun onInitializationError(error: Throwable) {
        CoroutineScope(Dispatchers.Main).launch {
            close()
            generatorContinuation.resumeWithException(error)
        }
    }

    /**
     * Releases all [webView] resources. Idempotent (v1.15.2, P0-8):
     * a timed-out mint may already have closed this generator when
     * closeWebView() runs, and destroy() must not run twice.
     */
    @MainThread
    fun close() = with(webView) {
        if (closed) return
        closed = true
        clearHistory()
        // clears RAM cache and disk cache (globally for all WebViews)
        clearCache(true)

        // ensures that the WebView isn't doing anything when destroying it
        loadUrl("about:blank")

        onPause()
        removeAllViews()
        destroy()
    }
    //endregion

    companion object {
        private val TAG = PoTokenWebView::class.simpleName
        /** (v1.15.2, P0-8) One mint budget, shared by the init wait
         *  and the token mint (and by PoTokenGenerator's outer
         *  bound): 60 s. A WebView that never calls back must fail
         *  loudly instead of hanging playback forever. */
        const val MINT_TIMEOUT_MS = 60_000L
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private val JS_INTERFACE = PoTokenWebView::class.simpleName!!
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"

        private val botguardClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        suspend fun newPoTokenGenerator(context: Context): PoTokenWebView {
            // (v1.15.2, P0-8) Bound the init wait the same way as the
            // mint: a BotGuard/JS failure that never resumes the
            // continuation used to hang the caller forever.
            return withTimeout(MINT_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    Handler(Looper.getMainLooper()).post {
                        val poTokenWebView = PoTokenWebView(context, continuation)
                        continuation.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post { poTokenWebView.close() }
                        }
                        poTokenWebView.loadHtmlAndObtainBotguard(context)
                    }
                }
            }
        }
    }
}

class PoTokenException(message: String) : Exception(message)
