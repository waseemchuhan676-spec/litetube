package com.litetube.app

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.player.SabrMediaSource
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * (v1.15.6) Records the first bytes + HTTP status of every direct
 * stream ExoPlayer opens, and fails fast when they are provably not
 * video. The Guzarish 3003 on v1.15.5 proved the direct path had no
 * byte capture: a googlevideo URL answering an HTML error body (or
 * an empty body) with HTTP 200 sniffs as nothing → 3003 with no
 * evidence. The wrapper delegates everything — including transfer
 * listeners, so the bandwidth meter still hears the delegate
 * directly — and only inspects the first reads of each open; video
 * bytes pass through untouched. SABR never goes through here
 * (SabrDataSource), so the SABR diagnostics are untouched.
 * (v1.15.7) The first read can be as short as 3 bytes on a slow
 * connection (`<?x`) — enough to prove "text" but not to name the
 * document (MPD vs error). So the wrapper now accumulates up to 128
 * bytes across reads and, once the text verdict is conclusive,
 * pulls the rest of the snippet in a bounded read-ahead before
 * throwing, so the overlay can name the document.
 * (v1.15.8) The guard keys on the OPEN'S URI, not on "first open
 * after a reset". v1.15.7 proved why: when the guard threw on the
 * first open, Media3's Loader retried the load internally — a plain
 * IOException is retryable under DefaultLoadErrorHandlingPolicy,
 * only ParserException is fatal — and the retry re-opened the same
 * media URL through this factory WITHOUT any playSource/reset, so
 * the first-open-only gate left it unguarded and its XML bytes
 * reached ExoPlayer's sniffing as a 3003 (Guzarish, v1.15.7).
 * The evidence (first bytes / headline) still records only the
 * first guarded open — the video half of a Merged source — but the
 * THROW now runs on every open of a guarded media URL. Subtitle
 * opens are never guarded (their URIs are not in the set), so a
 * TTML subtitle can never trip the guard; a DASH manifest URL is
 * never guarded either (manifests are XML by design — the MPD
 * branch is dead today, the fork returns "", but the filter
 * keeps a future revival from breaking).
 */
private class RecordingDataSource(
    private val delegate: DataSource
) : DataSource {

    private var firstReadDone = false

    /** (v1.15.7) Bytes accumulated for the diagnostic snippet —
     *  up to 128, across reads. Only this open's bytes: reset in
     *  [open]. */
    private var accCount = 0
    private val acc = ByteArray(128)
    /** (v1.15.7) True once this open was chosen as the recorded
     *  one (the first guarded open after a reset — the video half
     *  of a Merged source). Later opens (audio) pass through
     *  without recording, so audio bytes can never overwrite the
     *  video's evidence. The GUARD does not use this flag any
     *  more (v1.15.8): it uses [guardThisOpen] instead. */
    private var recordThisOpen = false
    /** (v1.15.8) True when this open's URI is one of the media
     *  URLs the current attempt is playing (set by playUrl /
     *  playMerged). The guard runs on every guarded open —
     *  including the Media3 Loader's internal retry, which
     *  re-opens the same URL without a reset. */
    private var guardThisOpen = false
    /** (v1.15.8) This open's own response facts, for the guard's
     *  exception message — the holder's facts belong to the first
     *  recorded open and may be stale on a retried open. */
    private var openHttpCode: Int? = null
    private var openContentType: String? = null
    private var openHost: String? = null
    /** (v1.15.7) True once the text verdict has been thrown for
     *  this open, so a second read cannot throw twice. */
    private var verdictDone = false

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        firstReadDone = false
        accCount = 0
        verdictDone = false
        // (v1.15.8) Decide the guard from the URI BEFORE opening:
        // the Loader's retry re-opens the same media URL, so it
        // must be guarded even though no reset happened since the
        // first open. Subtitle URLs are not in the set.
        guardThisOpen = PlayerManager.isGuardedDirectUri(dataSpec.uri)
        val bytes = delegate.open(dataSpec)
        // Response facts first: the status + content type say more
        // than the URL does, and the overlay reads them from the
        // holder. Only the first guarded open after a reset is kept
        // as evidence.
        val http = delegate as? HttpDataSource
        openHttpCode = http?.responseCode
        openContentType = delegate.responseHeaders
            .entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.value?.firstOrNull()
        openHost = dataSpec.uri.host ?: ""
        recordThisOpen = guardThisOpen &&
            PlayerManager.recordDirectOpen(openHttpCode, openContentType, openHost)
        return bytes
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        val n = delegate.read(buffer, offset, readLength)
        // (v1.15.8) The guard runs on EVERY guarded open — a
        // retried open has guardThisOpen true and recordThisOpen
        // false, and must still throw instead of passing XML to
        // ExoPlayer. Recording stays first-guarded-open-only.
        if (!guardThisOpen || verdictDone) return n
        if (n > 0) {
            // Accumulate the first 128 bytes for the diagnostic
            // snippet; the holder keeps the longest seen, so the
            // hex/ascii only ever get more complete.
            val take = minOf(n, 128 - accCount)
            if (take > 0) {
                System.arraycopy(buffer, offset, acc, accCount, take)
                accCount += take
                if (recordThisOpen) {
                    val head = acc.copyOf(accCount)
                    PlayerManager.recordDirectFirstBytes(
                        DirectStreamProbe.firstBytesHex(head)
                    )
                    PlayerManager.recordDirectFirstBytesAscii(
                        DirectStreamProbe.asciiSnippet(head)
                    )
                    PlayerManager.recordDirectBodyHeadline(
                        DirectStreamProbe.xmlHeadline(head)
                    )
                }
            }
            firstReadDone = true
            if (DirectStreamProbe.looksLikeText(acc.copyOf(accCount))) {
                // The first byte is '<' or '{': provably not video.
                // Pull the rest of the snippet in a bounded
                // read-ahead before throwing, so the overlay can
                // name the document instead of only "<?x".
                verdictDone = true
                throwNonVideoAfterFill()
            }
        } else if (n == C.RESULT_END_OF_INPUT) {
            verdictDone = true
            if (accCount == 0) {
                throw DirectNonVideoBytesException(
                    "direct stream returned empty response " +
                        "http=$openHttpCode"
                )
            }
            // Bytes arrived but the stream ended before any parse:
            // if they were text we already threw above; anything
            // else passes through (ExoPlayer reports the short read
            // itself, with the suffix carrying the bytes).
        }
        return n
    }

    /**
     * (v1.15.7) Reads ahead until the 128-byte snippet is full (or
     * the stream ends), then throws with the full diagnostic. The
     * text verdict is already conclusive from the first byte, so
     * the bytes consumed here would only have reached ExoPlayer to
     * fail its sniff — nothing playable is lost. Bounded: at most
     * 8 extra reads; a stalled connection returns end-of-input and
     * we throw with what we have.
     */
    private fun throwNonVideoAfterFill(): Nothing {
        val tmp = ByteArray(128)
        var attempts = 0
        while (accCount < 128 && attempts < 8) {
            attempts++
            val m = try {
                delegate.read(tmp, 0, minOf(128 - accCount, tmp.size))
            } catch (e: Exception) {
                break
            }
            if (m <= 0) break
            val take = minOf(m, 128 - accCount)
            System.arraycopy(tmp, 0, acc, accCount, take)
            accCount += take
        }
        val head = acc.copyOf(accCount)
        val hex = DirectStreamProbe.firstBytesHex(head)
        val snippet = DirectStreamProbe.asciiSnippet(head)
        val headline = DirectStreamProbe.xmlHeadline(head)
        if (recordThisOpen) {
            PlayerManager.recordDirectFirstBytes(hex)
            PlayerManager.recordDirectFirstBytesAscii(snippet)
            PlayerManager.recordDirectBodyHeadline(headline)
        }
        Log.w(
            "PlayerManager",
            "direct stream non-video bytes: branch=${PlayerManager.lastDirectBranch} " +
                "host=$openHost http=$openHttpCode " +
                "ct=$openContentType firstBytes=$hex body=$headline"
        )
        throw DirectNonVideoBytesException(
            "direct stream returned non-video bytes: firstBytes=$hex " +
                "http=$openHttpCode"
        )
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate.responseHeaders

    override fun close() {
        delegate.close()
    }
}

/**
 * (v1.15.29) Scheme routing: http/https opens go to [httpFactory]
 * (recording OkHttp, optionally behind the media cache); every
 * other scheme — content:// from My Files, file:// — goes to
 * [localFactory] (Media3 DefaultDataSource). Before this, the
 * player's only data source was OkHttp, so a downloaded file's
 * content:// URI died as HttpDataSourceException "Malformed URL"
 * (code 1004) and My Files playback never worked. Local files
 * also bypass the media cache: caching a file that is already on
 * the device only wastes the 200MB cache. The delegate is chosen
 * per open, so one player instance serves online and local media.
 */
@OptIn(UnstableApi::class)
private class SchemeRoutingDataSource(
    private val httpFactory: DataSource.Factory,
    private val localFactory: DataSource.Factory
) : DataSource {

    private var delegate: DataSource? = null
    private val transferListeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme?.lowercase()
        val chosen = if (scheme == "http" || scheme == "https") {
            httpFactory.createDataSource()
        } else {
            localFactory.createDataSource()
        }
        transferListeners.forEach { chosen.addTransferListener(it) }
        delegate = chosen
        return chosen.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(delegate) { "read before open" }.read(buffer, offset, length)

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()

    override fun close() {
        delegate?.close()
        delegate = null
    }
}

/**
 * Thin Media3 wrapper. The only tuning that matters on 1–2 GB TV boxes is
 * the buffer: small enough to never OOM, large enough to survive slow
 * connections. 15s min / 30s max / 1s to start / 5s after a rebuffer is
 * the balance used here (v1.13.3: bufferForPlaybackMs cut from 2.5s so
 * the first frame arrives faster on a decent connection). Playback itself
 * is hardware-accelerated MediaCodec rendering via ExoPlayer — the only
 * WebView in the app is PoTokenWebView (Phase 1), which mints poTokens
 * headlessly and never renders video.
 */
class PlayerManager(context: Context, private val okHttpClientForSubtitles: OkHttpClient) {

    private val appContext: Context = context.applicationContext

    val player: ExoPlayer = createPlayer(context, okHttpClientForSubtitles)

    /** Media-source factory for merged playback (v1.13.11): the
     *  player built by createPlayer() keeps its own factory for
     *  setMediaItem() calls; merged sources are built here and handed
     *  to setMediaSource() directly, so the factory is never
     *  involved for them. Same OkHttp client + UA as the player.
     *  (v1.15.6) Both factories go through the recording wrapper, so
     *  a Single and a Merged direct source get the same first-bytes
     *  capture and non-video guard. */
    @OptIn(UnstableApi::class)
    private val mediaSourceFactory = DefaultMediaSourceFactory(
        recordingDataSourceFactory(appContext, okHttpClientForSubtitles)
    ).setLoadErrorHandlingPolicy(attestationLoadErrorPolicy())

    /** One shared player factory (v1.13.0, §1): the Activity player
     *  and the background service must sound identical, so both build
     *  their ExoPlayer here — same buffer tuning, same browser headers.
     *  Two players never run together (see MainActivity.playAsMusic /
     *  PlaybackService). */
    companion object {
        // (v1.14.3 Stage V, item 58d) TAG for consistency with the
        // rest of the SABR layer (this file's only log, playSabr,
        // used the literal before).
        private const val TAG = "PlayerManager"

        /** (v1.15.6) Last direct-stream probe, written by
         *  [RecordingDataSource] on the first open/read after a
         *  reset and read by MainActivity's error detail line. The
         *  full URL is never stored (googlevideo URLs carry
         *  signatures) — only the host, the HTTP status, the
         *  content type and the first bytes. Volatile: the data
         *  source reads on ExoPlayer's loader threads while the
         *  overlay reads on the main thread. */
        @Volatile
        var lastDirectFirstBytes: String? = null
            private set
        /** (v1.15.7) Printable-ASCII snippet of the first bytes
         *  (up to 48), so the overlay can name the document. */
        @Volatile
        var lastDirectFirstBytesAscii: String? = null
            private set
        /** (v1.15.8) XML-declaration + root-tag headline of the
         *  first bytes (see DirectStreamProbe.xmlHeadline) — the
         *  overlay's `body=` value. Longest wins, like the snippet
         *  above. */
        @Volatile
        var lastDirectBodyHeadline: String? = null
            private set
        @Volatile
        var lastDirectHttpCode: Int? = null
            private set
        @Volatile
        var lastDirectContentType: String? = null
            private set
        @Volatile
        var lastDirectHost: String? = null
            private set
        /** (v1.15.7) Which direct branch selected the URL that was
         *  opened ("auto/progressive", "merged", "direct-video-only",
         *  "sabr", …) — set by the Activity in playSource, read by
         *  the overlay and the guard's log line. */
        @Volatile
        var lastDirectBranch: String? = null
            private set
        @Volatile
        private var directProbeRecorded = false
        /** (v1.15.8) Media URLs the current attempt is playing —
         *  set by playUrl / playMerged, cleared by
         *  resetDirectProbe. The guard keys on this set (see
         *  RecordingDataSource): the Media3 Loader's internal
         *  retry re-opens the same media URL without a reset, so
         *  only a URI check guards it. Subtitle URLs are never in
         *  the set, so they pass through unguarded. */
        @Volatile
        private var guardedDirectUris: Set<String> = emptySet()

        /** (v1.15.6) Clear the probe before a new source attempt, so
         *  a later error can never show a previous video's bytes. */
        fun resetDirectProbe() {
            lastDirectFirstBytes = null
            lastDirectFirstBytesAscii = null
            lastDirectBodyHeadline = null
            lastDirectHttpCode = null
            lastDirectContentType = null
            lastDirectHost = null
            lastDirectBranch = null
            directProbeRecorded = false
            guardedDirectUris = emptySet()
        }

        /** (v1.15.8) Arm the guard for this attempt's media URLs.
         *  A DASH manifest URL is never guarded: manifests are XML
         *  by design, and guarding one would throw on every DASH
         *  open. (The MPD branch is dead today — the fork returns
         *  "" — this is insurance for a future revival.) */
        fun setGuardedDirectUris(uris: List<String>) {
            // (v1.15.29) Only http/https media is guarded: a local
            // content:// / file:// URI (My Files) is not a direct
            // stream, and guarding it would run the online
            // non-video check against a file on the device.
            guardedDirectUris = uris
                .filter {
                    (it.startsWith("http://", ignoreCase = true) ||
                        it.startsWith("https://", ignoreCase = true)) &&
                        !it.endsWith(".mpd", ignoreCase = true)
                }
                .toSet()
        }

        /** (v1.15.8) True when [uri] is one of this attempt's
         *  guarded media URLs. */
        fun isGuardedDirectUri(uri: Uri): Boolean =
            guardedDirectUris.contains(uri.toString())

        /** (v1.15.6) Record the response facts of the first open
         *  after a reset; later opens (audio half, subtitles) are
         *  ignored — the video's bytes are the parse evidence.
         *  Returns true when this open is the recorded one. */
        fun recordDirectOpen(httpCode: Int?, contentType: String?, host: String?): Boolean {
            if (directProbeRecorded) return false
            directProbeRecorded = true
            lastDirectHttpCode = httpCode
            lastDirectContentType = contentType
            lastDirectHost = host?.takeIf { it.isNotBlank() }
            return true
        }

        /** (v1.15.6) Record the first bytes of the first read after
         *  a reset; later reads are ignored. (v1.15.7) Keeps the
         *  longest seen: the first read on a slow connection can be
         *  3 bytes, and the snippet only ever gets more complete. */
        fun recordDirectFirstBytes(hex: String?) {
            if (hex == null) return
            val cur = lastDirectFirstBytes
            if (cur == null || hex.length > cur.length) lastDirectFirstBytes = hex
        }

        /** (v1.15.7) Record the ASCII snippet; longest wins, same
         *  as the hex above. */
        fun recordDirectFirstBytesAscii(ascii: String?) {
            if (ascii == null) return
            val cur = lastDirectFirstBytesAscii
            if (cur == null || ascii.length > cur.length) lastDirectFirstBytesAscii = ascii
        }

        /** (v1.15.8) Record the XML headline; longest wins, same
         *  as the snippet above. */
        fun recordDirectBodyHeadline(headline: String?) {
            if (headline == null) return
            val cur = lastDirectBodyHeadline
            if (cur == null || headline.length > cur.length) lastDirectBodyHeadline = headline
        }

        /** (v1.15.7) Record which direct branch selected the URL. */
        fun recordDirectBranch(branch: String?) {
            lastDirectBranch = branch
        }

        /** (v1.15.6) The direct tail of the error detail line, e.g.
         *  ` body=<?xml version="1.0"?><errors> firstBytes=0000001866747970
         *  http=200` — only the facts actually recorded, never
         *  invented. Empty when nothing was recorded (SABR sources
         *  never open here). (v1.15.7) Also the host, the branch
         *  and the body snippet, so the overlay names the document
         *  (MPD vs error). (v1.15.8) The body headline LEADS: on
         *  v1.15.7 the tail (host/branch/body) fell outside the
         *  screenshot's visible area, so the most diagnostic fact
         *  now comes first; the content type is cut at ';' (the
         *  "; charset=UTF-8" tail is noise); the raw 48-char ASCII
         *  snippet is no longer shown — the headline supersedes it
         *  (it stays recorded for the log line). */
        fun directProbeSuffix(): String {
            val parts = StringBuilder()
            if (lastDirectBodyHeadline != null) parts.append(" body=$lastDirectBodyHeadline")
            if (lastDirectFirstBytes != null) parts.append(" firstBytes=$lastDirectFirstBytes")
            if (lastDirectHttpCode != null) parts.append(" http=$lastDirectHttpCode")
            val contentType = lastDirectContentType
            if (contentType != null) {
                parts.append(" ct=${contentType.substringBefore(';').trim()}")
            }
            if (lastDirectHost != null) parts.append(" host=$lastDirectHost")
            if (lastDirectBranch != null) parts.append(" branch=$lastDirectBranch")
            return parts.toString()
        }

        /** (v1.15.6) The recording wrapper around the OkHttp data
         *  source: same client + UA as before, plus the first-bytes
         *  capture and the non-video guard. */
        @Volatile private var cacheInstance: SimpleCache? = null
        @OptIn(UnstableApi::class)
        fun mediaCache(context: Context): SimpleCache =
            cacheInstance ?: synchronized(this) {
                cacheInstance ?: SimpleCache(
                    File(context.cacheDir, "media-cache"),
                    LeastRecentlyUsedCacheEvictor(200L * 1024 * 1024),
                    StandaloneDatabaseProvider(context)
                ).also { cacheInstance = it }
            }

        /** The recording OkHttp factory alone — http/https only. */
        @OptIn(UnstableApi::class)
        fun recordingHttpDataSourceFactory(okHttpClient: OkHttpClient): DataSource.Factory =
            DataSource.Factory {
                RecordingDataSource(
                    OkHttpDataSource.Factory(okHttpClient)
                        .setUserAgent(YoutubeHeaders.USER_AGENT)
                        .setDefaultRequestProperties(
                            YoutubeHeaders.defaultRequestProperties
                        )
                        .createDataSource()
                )
            }

        /** (v1.15.29) Local schemes (content://, file://) through
         *  Media3's DefaultDataSource. */
        @OptIn(UnstableApi::class)
        fun localDataSourceFactory(context: Context): DataSource.Factory =
            DefaultDataSource.Factory(context.applicationContext)

        /** (v1.15.29) Scheme-aware factory: http/https through the
         *  recording OkHttp source (guard + diagnostics unchanged),
         *  local schemes through DefaultDataSource. */
        @OptIn(UnstableApi::class)
        fun recordingDataSourceFactory(
            context: Context,
            okHttpClient: OkHttpClient
        ): DataSource.Factory =
            DataSource.Factory {
                SchemeRoutingDataSource(
                    recordingHttpDataSourceFactory(okHttpClient),
                    localDataSourceFactory(context)
                )
            }

        /** (v1.15.14) Attestation refusal is fatal for this SABR
         *  session: no loader retries, no track fallback (247 -> 278
         *  on-device) delaying the error — it must reach
         *  onPlayerError at once so the direct-client fallback
         *  fires. (Phase 1, v1.15.15) A direct stream that returned
         *  non-video bytes is fatal for that URL for the same
         *  reason: retrying the same broken URL only delays the
         *  re-resolve / SABR fallback in onPlayerError. All other
         *  errors keep defaults. */
        @OptIn(UnstableApi::class)
        fun attestationLoadErrorPolicy(): LoadErrorHandlingPolicy =
            object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(
                    loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
                ): Long =
                    if (isFatal(loadErrorInfo.exception)) C.TIME_UNSET
                    else super.getRetryDelayMsFor(loadErrorInfo)

                override fun getFallbackSelectionFor(
                    fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
                    loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
                ): LoadErrorHandlingPolicy.FallbackSelection? =
                    if (isFatal(loadErrorInfo.exception)) null
                    else super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)

                private fun isFatal(e: Throwable?): Boolean {
                    var cause = e
                    while (cause != null) {
                        if (cause is DirectNonVideoBytesException) return true
                        if (cause.message?.contains("Attestation required") == true) {
                            return true
                        }
                        cause = cause.cause
                    }
                    return false
                }
            }

        /** [trackSelector] is only used by the background service
         *  (§1), which disables the video renderer for audio-only. */
        @OptIn(UnstableApi::class)
        fun createPlayer(
            context: Context,
            okHttpClient: OkHttpClient,
            trackSelector: DefaultTrackSelector? = null
        ): ExoPlayer {
            // (v1.15.6) The player's own factory goes through the
            // recording wrapper too, so playUrl (Single) sources get
            // the same first-bytes capture and non-video guard as
            // merged sources.
            // (v1.15.18) 200MB media cache: repeat/seek-back/retry no longer
            // re-download. Singleton SimpleCache per process.
            // (v1.15.29) Cache wraps ONLY the http path: a local
            // content:// / file:// open routes straight to
            // DefaultDataSource, uncached and unguarded.
            val cacheFactory = CacheDataSource.Factory()
                .setCache(mediaCache(context))
                .setUpstreamDataSourceFactory(recordingHttpDataSourceFactory(okHttpClient))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val dataSourceFactory = DataSource.Factory {
                SchemeRoutingDataSource(
                    cacheFactory,
                    localDataSourceFactory(context)
                )
            }
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 15_000,
                    /* maxBufferMs = */ 30_000,
                    /* bufferForPlaybackMs = */ 1_000,
                    /* bufferForPlaybackAfterRebufferMs = */ 5_000
                )
                .build()
            val builder = ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                // (v1.15.14) Media3 1.3.1: LoadErrorHandlingPolicy
                // lives on MediaSource.Factory, NOT ExoPlayer.Builder
                // (CI #70 unresolved reference). SABR sources bypass
                // this factory (setMediaSource in playSabr), so the
                // same policy is set on SabrMediaSource.Factory there.
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(attestationLoadErrorPolicy())
                )
            if (trackSelector != null) builder.setTrackSelector(trackSelector)
            val player = builder.build()
            // No wake mode here (v1.13.8): setWakeMode must run on the
            // main thread, and this factory also runs on a background
            // thread during prewarm — calling it here threw
            // IllegalStateException off the application thread. Callers
            // apply it on the main thread instead: PlayerManager.
            // applyWakeMode() (Activity) or directly (PlaybackService).
            return player
        }
    }

    /** Applies the wake lock — MAIN THREAD ONLY (v1.13.8). Keep the
     *  CPU awake while playing: the screen-off handover plays in the
     *  background service, and without a wake lock the CPU sleeps and
     *  the audio stalls even though the service is foreground.
     *  Call this after the player is claimed on the main thread —
     *  never from a background thread (prewarm builds the player on
     *  Dispatchers.Default). */
    fun applyWakeMode() {
        player.setWakeMode(C.WAKE_MODE_LOCAL)
    }

    fun bind(view: PlayerView) {
        view.player = player
    }

    fun playUrl(url: String) {
        playUrl(url, emptyList())
    }

    /** Plays [url] with optional subtitle tracks (v1.13.0, §6b).
     *  VTT only (what the extractor returns); the first config is the
     *  default (C.SELECTION_FLAG_DEFAULT). */
    fun playUrl(url: String, subtitles: List<MediaItem.SubtitleConfiguration>) {
        playUrl(url, subtitles, positionMs = 0, playWhenReady = true)
    }

    /**
     * Same as [playUrl] but resumes at [positionMs] and keeps the
     * caller's play/pause state (v1.13.3): quality and subtitle
     * switches re-set the media item without restarting the video or
     * flipping a paused video back to playing. seekTo before prepare
     * is queued by ExoPlayer and applied on prepare.
     */
    fun playUrl(
        url: String,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long,
        playWhenReady: Boolean
    ) {
        // (v1.15.8) Arm the guard for this URL. No reset here:
        // playSource resets first and records the branch before
        // calling this, and a reset here would wipe the branch.
        // The ladder's direct playUrl calls (360p fallback,
        // local-file retry) reset explicitly at their own sites.
        PlayerManager.setGuardedDirectUris(listOf(url))
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setSubtitleConfigurations(subtitles)
            .build()
        player.setMediaItem(mediaItem)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    /**
     * Plays a video-only stream TOGETHER with an audio-only stream
     * (v1.13.11): ExoPlayer's MergingMediaSource plays both in sync,
     * so a video with no progressive stream still plays WITH sound —
     * a lone video-only URL is silent video. Explicit MIME types
     * (from the streams' containers) so ExoPlayer never has to sniff
     * a video-only URL. Subtitles ride on the video item, as with
     * playUrl(). Position / play-state behave exactly like playUrl().
     */
    fun playMerged(
        video: VideoStream,
        audio: AudioStream,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long = 0,
        playWhenReady: Boolean = true
    ) {
        // (v1.15.8) Arm the guard for both halves. No reset here,
        // same reason as playUrl: playSource resets and records
        // the branch first; the ladder's direct playMerged calls
        // (merged downgrade, AVC fallback) reset at their sites.
        PlayerManager.setGuardedDirectUris(listOf(video.url, audio.url).filterNotNull())
        val videoItem = MediaItem.Builder()
            .setUri(video.url)
            .setMimeType(QualitySelector.videoMimeType(QualitySelector.videoExtension(video)))
            .setSubtitleConfigurations(subtitles)
            .build()
        val audioItem = MediaItem.Builder()
            .setUri(audio.url)
            .setMimeType(QualitySelector.audioMimeType(QualitySelector.audioExtension(audio)))
            .build()
        val merged = MergingMediaSource(
            mediaSourceFactory.createMediaSource(videoItem),
            mediaSourceFactory.createMediaSource(audioItem)
        )
        player.setMediaSource(merged)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    /**
     * Plays a SABR (server adaptive-bitrate) stream (v1.14.0): the
     * manifest carries the video id, the SABR endpoint, the ustreamer
     * config and the adaptation sets; SabrMediaSource.Factory builds
     * one SabrClient per source, and ExoPlayer drives it through the
     * chunk-source machinery. Subtitles ride in a MergingMediaSource
     * the way playMerged() does (no reflection hack). Like
     * playMerged() this hands a MediaSource to setMediaSource() —
     * NOT setMediaItem — because the SABR source is custom. Same
     * load control (from createPlayer) and the same applyWakeMode()
     * main-thread contract as the other play methods; the caller
     * applies the wake mode. The media item's URI is the watch URL:
     * SabrMediaSource requires a local configuration, and the URI is
     * only an identity — no bytes are ever fetched from it.
     */
    @OptIn(UnstableApi::class)
    fun playSabr(
        manifest: SabrManifest,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long = 0,
        playWhenReady: Boolean = true,
        /** (v1.14.3 Stage IV, item 55) True when the caller disabled
         *  the video track (⋮ menu "Audio only" on a SABR video) —
         *  MainActivity passes PlaybackSource.Sabr.audioOnly. */
        audioOnly: Boolean = false
    ) {
        // (v1.14.3 Stage IV, item 55) One line per SABR start so a
        // phone test proves what the player was actually asked for.
        val videoFormats = manifest.adaptationSets
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .sumOf { it.representations.size }
        val audioFormats = manifest.adaptationSets
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .sumOf { it.representations.size }
        Log.i(
            TAG,
            "playSabr: videoId=${manifest.videoId} audioOnly=$audioOnly videoFormats=$videoFormats audioFormats=$audioFormats"
        )
        // (v1.15.8) No guarded URIs here: SABR video never opens
        // through the recording data source, and the subtitles
        // merged below must pass through unguarded. playSource
        // already reset the probe (clearing any guarded set) for
        // this attempt.
        val mediaItem = MediaItem.Builder()
            .setUri("https://www.youtube.com/watch?v=${manifest.videoId}")
            .build()
        // (v1.15.14) Policy on the SABR factory itself: this source
        // is handed to setMediaSource(), so the player's
        // DefaultMediaSourceFactory policy never sees its errors.
        val sabrSource = SabrMediaSource.Factory(manifest)
            .setLoadErrorHandlingPolicy(attestationLoadErrorPolicy())
            .createMediaSource(mediaItem)
        val source: MediaSource = if (subtitles.isEmpty()) {
            sabrSource
        } else {
            // (v1.15.12) Subtitles MUST ride as SingleSampleMediaSource,
            // never as a DefaultMediaSourceFactory item with the VTT
            // mime on the MediaItem: that builds a ProgressiveMediaSource
            // which sniffs the subtitle text with the container
            // extractors and dies with 3003
            // (UnrecognizedInputFormatException) before SABR chunk
            // loading ever starts — Guzarish v1.15.11 diagnostics:
            // branch=sabr, subs=1, probe completely empty (no
            // chunkSource/openItag), error 3003. SingleSampleMediaSource
            // is Media3's side-loaded subtitle source: it parses the
            // sample with the subtitle parser named by the
            // configuration's mime type, no container sniffing.
            val subtitleFactory = SingleSampleMediaSource.Factory(
                recordingDataSourceFactory(appContext, okHttpClientForSubtitles)
            )
            // Media3 1.3.1: SingleSampleMediaSource.Factory
            // .createMediaSource takes the SubtitleConfiguration
            // itself (its uri + mimeType drive the load/parse),
            // not a MediaItem wrapping it.
            val subtitleSources = subtitles.map { subtitle ->
                subtitleFactory.createMediaSource(subtitle, C.TIME_UNSET)
            }
            MergingMediaSource(sabrSource, *subtitleSources.toTypedArray())
        }
        player.setMediaSource(source)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    fun pause() {
        player.pause()
    }

    /** Playback speed (v1.11.0, P0-2): Media3 keeps the speed across
     *  media items, so MainActivity resets it to 1x on every new video. */
    fun setPlaybackSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    /** Stops playback and unloads the media (v1.11.0, P0-3): BACK and
     *  the × button use this so no audio keeps playing under the feed. */
    fun stopPlayback() {
        player.stop()
        player.clearMediaItems()
    }

    fun release() {
        player.release()
    }
}
