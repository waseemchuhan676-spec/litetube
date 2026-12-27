/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.parser.SabrClient — package renamed
 * to com.litetube.app.sabr.parser. See the README in com.litetube.app.sabr
 * for the full attribution note.
 *
 * LiteTube adaptations (deliberate, not upstream):
 * - PoToken: uses LiteTube's Phase 1 `PoTokenGenerator` (an object, not a
 *   class). `getCachedWebClientPoToken()` returns a raw token String ("" when
 *   none/expired) instead of a PoTokenResult, and `getWebClientPoToken(videoId)`
 *   returns the same raw String. (v1.14.3 Stage I, D1) That string is a
 *   base64url encoding of the raw token bytes (PoTokenWebView's
 *   `u8ToBase64`), so BOTH call sites base64url-decode it (pad first,
 *   fork `padBase64` style) and send the DECODED bytes — the fork does
 *   the same and upstream's UTF-8-of-the-string form is wrong for this
 *   client. Decode failure logs and falls back to UTF-8 bytes once.
 *   Made public in PoTokenGenerator.kt in Stage 3 (it was private when
 *   this file was staged).
 * - (v1.14.3 Stage III) Manifest/chunk-source hardening support:
 *   per-format downloaded-segment cap 64 (D8), init segment returned
 *   for a segment-0 request regardless of its stored sequence number,
 *   thread-safe init-segment / metadata-duration snapshots for the
 *   chunk source's init watchdog and duration reconciliation, and a
 *   public fatal-error accessor so the chunk source can surface a
 *   dead session through maybeThrowError.
 * - `LibreTubeApp.instance` -> LiteTube's `LiteTubeApp.instance` (same shape:
 *   Application singleton), for the HDR check. (The bandwidth meter that
 *   used to live here is gone in v1.14.3 Stage I — see the EWMA note in
 *   the class body.)
 * - `DisplayHelper.supportsHdr` -> local `supportsHdr()` below (default
 *   display's HdrCapabilities via DisplayManager; false on any failure).
 *   LiteTube has no DisplayHelper.
 * - `ShareDialog.YOUTUBE_FRONTEND_URL` -> local const
 *   `YOUTUBE_FRONTEND_URL = "https://www.youtube.com"` (LiteTube has no such
 *   constant; the value is the same string upstream uses).
 * - `Representation.stream` (LibreTube's PipedStream) does not exist in
 *   LiteTube's Stage 1 Representation; every `.stream.<field>` read is now
 *   `.sabrFormat.<field>` (fork `YoutubeSabrInfo.Format`: audioTrackId,
 *   isDrc, width, height, itag).
 * - STREAMING READ (behaviour change vs upstream, on purpose): upstream's
 *   `fetchStreamData` ends with `return response.body.bytes()` — it buffers
 *   the WHOLE SABR batch (50-150 MB at 4K) in RAM before parsing. Here
 *   `fetchStreamData` returns the response body's InputStream and `media()`
 *   parses UMP parts incrementally as they arrive (64 KiB reads, complete
 *   parts processed at once, at most one incomplete part buffered). Peak
 *   memory is one part + one chunk, never the whole batch. The peek helpers
 *   (`readVarintAt` / `partLengthAt`, now in UmpStreamFramer.kt) replicate
 *   UmpParser's varint scheme exactly and never consume bytes, so an
 *   incomplete part stays buffered verbatim. Everything else — the
 *   single-thread dispatcher + runBlocking shape, the visionOS User-Agent +
 *   StreamerContext.client_info — is upstream verbatim; the deliberate
 *   throw on ReloadPlayerResponse and the one attestation regeneration
 *   are NOT (v1.14.3 Stage I replaced them with the reloader hot-swap
 *   and the 3-strike regen bound — see media() and processPart).
 */
package com.litetube.app.sabr.parser

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.hardware.display.DisplayManager
import android.util.Base64
import android.util.Log
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.litetube.app.sabr.manifest.Representation
import com.litetube.app.sabr.manifest.SabrManifest
import com.google.protobuf.ByteString
import com.litetube.app.LiteTubeApp
import com.litetube.app.PoTokenGenerator
import com.litetube.app.RemoteConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import misc.Common.CompressionType
import misc.Common.FormatId
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import video_streaming.BufferedRangeOuterClass.BufferedRange
import video_streaming.ClientAbrStateOuterClass.ClientAbrState
import video_streaming.FormatInitializationMetadataOuterClass.FormatInitializationMetadata
import video_streaming.MediaCapabilitiesOuterClass.MediaCapabilities
import video_streaming.MediaCapabilitiesOuterClass.MediaCapabilities.VideoFormatCapability
import video_streaming.MediaHeaderOuterClass.MediaHeader
import video_streaming.NextRequestPolicyOuterClass.NextRequestPolicy
import video_streaming.PlaybackCookieOuterClass.PlaybackCookie
import video_streaming.SabrContextSendingPolicyOuterClass.SabrContextSendingPolicy
import video_streaming.SabrContextUpdateOuterClass.SabrContextUpdate
import video_streaming.SabrContextUpdateOuterClass.SabrContextUpdate.SabrContextWritePolicy
import video_streaming.SabrErrorOuterClass.SabrError
import video_streaming.SabrRedirectOuterClass.SabrRedirect
import video_streaming.StreamProtectionStatusOuterClass.StreamProtectionStatus
import video_streaming.StreamerContextOuterClass.StreamerContext
import video_streaming.StreamerContextOuterClass.StreamerContext.SabrContext
import video_streaming.UmpPartId.UMPPartId
import video_streaming.VideoPlaybackAbrRequestOuterClass.VideoPlaybackAbrRequest
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * (v1.14.3 Stage I, spec item 10) Typed HTTP failure from a SABR POST,
 * so the error classification (Stage III/IV) can tell a 403 from any
 * other HTTP failure instead of substring-matching a message.
 */
class SabrHttpException(val code: Int) : Exception("HTTP request failed: $code")

/**
 * (v1.14.3 Stage I, spec items 8/18) Named protocol violation inside
 * the SABR session (bad redirect, media for an uninitialised itag,
 * length mismatch, unsupported compression, ...). Carries a specific
 * message instead of an NPE or a bare Exception.
 */
class SabrProtocolException(message: String) : Exception(message)

/**
 * (v1.14.3 Stage I, spec item 7) Fresh SABR session info for a
 * RELOAD_PLAYER_RESPONSE hot-swap: a new streaming URL, a new
 * ustreamer config and a new poToken (raw bytes), for the same video.
 * Set by the repository (Stage II); this client only consumes it.
 */
data class ReloadedSabrInfo(
    val url: String,
    val ustreamerConfig: ByteArray,
    val poToken: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReloadedSabrInfo) return false
        return url == other.url &&
            ustreamerConfig.contentEquals(other.ustreamerConfig) &&
            poToken.contentEquals(other.poToken)
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + ustreamerConfig.contentHashCode()
        result = 31 * result + poToken.contentHashCode()
        return result
    }
}

/**
 * (v1.14.3 Stage I, spec item 7) The provider a [SabrClient] calls on
 * a RELOAD_PLAYER_RESPONSE part to re-resolve the video's SABR info.
 * Set once via [SabrClient.setInfoReloader] (by YoutubeRepository
 * init, Stage II); null until then, in which case a reload is fatal
 * exactly as in v1.14.0–v1.14.2.
 */
typealias SabrInfoReloader = suspend (videoId: String) -> ReloadedSabrInfo?

/**
 * Control-flow marker: a RELOAD_PLAYER_RESPONSE part arrived while a
 * reloader is set and budget remains. Caught inside [SabrClient.media],
 * never shown to the player.
 */
internal class ReloadRequestedException : Exception("Server requested player reload")

class PlaybackRequest(
    /* Format for which new media data is being requested */
    val format: FormatId,
    /* Position of the player in milliseconds */
    val playerPosition: Long,
    /* Multiplier applied to the speed at which content is played. */
    val playbackSpeed: Float,
    /* Sequence number of which segment is loaded */
    val segment: Long,
    /* List of segments which are buffered for the format */
    val segmentStartTimeMs: Long,
    /* List of segments which are buffered for the format */
    val bufferedSegments: List<Long>,
) {
    companion object {
        fun initRequest(
            format: FormatId, playerPosition: Long, playbackSpeed: Float,
        ): PlaybackRequest = PlaybackRequest(
            format, playerPosition, playbackSpeed, 0, 0, emptyList()
        )
    }
}

/**
 * A segment of a media stream.
 *
 * Contains metadata, such as the position in the stream, its own duration, as well the raw
 * media data.
 */
data class Segment(
    /** Header of the media segment containing metadata. */
    val header: MediaHeader,
    /** Sequence number indicating the position of the segment in the media stream. */
    val sequenceNumber: Long,
    /** Raw media data for the segment. */
    val data: MutableList<ByteArray>,
    /** Duration of the segment in milliseconds. */
    val duration: Long,
) {
    /**
     * Length of the media data.
     */
    fun length(): Int = data.sumOf { it.size }
}

/**
 * (v1.14.3 Stage V, item 59) Diagnostic snapshot of the current
 * SABR session for MainActivity's error detail line and hidden
 * long-press debug line. Itags, the effective segment compression
 * algorithm name and the last served segment sequence only — no
 * token, no URL, no media bytes. Every field is nullable: absent
 * means unknown, never invented.
 * (v1.15.5) [firstBytes] is the first 8 bytes (hex) of the last
 * segment handed to the player, [segmentBytes] its byte count, and
 * [declaredCompression] the compression flag the server declared —
 * so a code 3003 screenshot shows what the player actually got.
 */
data class SabrDebugInfo(
    val videoItag: Int?,
    val audioItag: Int?,
    val compression: String?,
    val lastSegmentSequence: Long?,
    val firstBytes: String? = null,
    val segmentBytes: Int? = null,
    val declaredCompression: String? = null,
)

/**
 * An initialized format within a video stream.
 */private data class InitializedFormat(
    /** Identifier of the format. */
    val id: FormatId,
    /** Segments that have been downloaded for this format. */
    val downloadedSegments: MutableMap<Long, Segment> = mutableMapOf(),
    /** Segments that have been downloaded for this format. */
    val bufferedSegments: MutableMap<Long, Segment> = mutableMapOf(),
    /** Sequence number of the last segment in the format. */
    val endSegmentNumber: Long,
    /** Initial segment containing metadata about the stream,
     *  such as the position of the other segments.
     **/
    var initSegment: Segment? = null,
    /** Duration of the format in milliseconds. */
    val duration: Long,
) {
    /** Returns a list of all downloaded segments for the format. */
    fun getSegment(sequenceNumber: Long): Segment? {
        // (v1.14.3 Stage III, item 40) A segment-0 request is always
        // the init segment, regardless of the sequence number the
        // server stamped on it — the chunk index does not count the
        // init segment as segment 0, so a stored sequence number of
        // e.g. 1 must not make the init segment unfindable.
        if (sequenceNumber == 0L) {
            val init = initSegment
            if (init != null) {
                // mark retrieved segment as buffered
                bufferedSegments[sequenceNumber] = init.copy(data = mutableListOf())
                return init
            }
            // No init segment (yet): fall through — a media segment
            // numbered 0 may still have been downloaded.
        }
        val segment = downloadedSegments.remove(sequenceNumber)
            ?: initSegment?.takeIf { it.sequenceNumber == sequenceNumber }
            ?: return null
        // mark retrieved segment as buffered
        bufferedSegments[sequenceNumber] = segment.copy(data = mutableListOf())
        return segment
    }

    /** Returns a list of all downloaded segments for the format. */
    fun buildBufferedRanges(): List<BufferedRange> =
        bufferedSegments.entries.union(downloadedSegments.entries).sortedBy { it.key }
        .fold(mutableListOf<MutableList<Pair<Long, Segment>>>()) { acc, (id, segment) ->
            val previousId = acc.lastOrNull()?.lastOrNull()?.first
            if (previousId?.plus(1) != id) {
                //we found a discontinuity, create a new partition
                acc.add(mutableListOf())
            }
            acc.lastOrNull()?.let { partition ->
                partition.add(Pair(id, segment))
            } ?: throw SabrProtocolException(
                "SabrClient: buffered-range partition missing for itag=$id"
            )
            acc
        }.map { partition ->
            val duration = partition.sumOf { it.second.duration }
            val (firstId, firstSegment) = partition.first()
            BufferedRange.newBuilder().setFormatId(id).setStartTimeMs(firstSegment.header.startMs)
                .setDurationMs(duration).setStartSegmentIndex(firstId.toInt())
                .setEndSegmentIndex(partition.last().first.toInt()).build()
        }

    /**
     * Whether the format has non-retrieved data.
     */
    fun hasSegment(segmentNumber: Long): Boolean =
        downloadedSegments.containsKey(segmentNumber) || initSegment?.sequenceNumber == segmentNumber
}

/**
 * A SABR/UMP streaming client.
 *
 * Handles the fetching and processing of streaming media data using the UMP protocol.
 */
@OptIn(UnstableApi::class)
class SabrClient private constructor(
    /** Unique identifier for the SABR stream resource. */
    private val videoId: String,
    /** The URL pointing to the SABR/UMP stream. */
    var url: String,
    /** UStreamer configuration data. */
    // var, not val (v1.14.3 Stage I, item 7): a RELOAD hot-swap
    // replaces the config in place along with the URL and poToken.
    private var ustreamerConfig: ByteString,
) {

    /** Po (Proof of Origin) Token. */
    private var poToken: ByteString? = null

    // @Volatile (v1.14.3 Stage III, item 45): set on the dispatcher
    // thread in processPart, read from the player's loading thread by
    // DefaultSabrChunkSource.maybeThrowError via getFatalError().
    @Volatile
    private var fatalError: SabrError? = null
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)

    /** Audio format video format */
    private var audioFormat: Representation? = null
    /** Optional video format */
    private var videoFormat: Representation? = null

    constructor(manifest: SabrManifest) : this(
        manifest.videoId,
        manifest.serverAbrStreamingUri.toString(),
        ByteString.copyFrom(manifest.videoPlaybackUstreamerConfig)
    ) {
        // (v1.15.18) Seed with extractor token when cache is empty.
        if (poToken == null) manifest.extractorPoToken?.let {
            poToken = ByteString.copyFrom(it)
            Log.i(TAG, "SabrClient init: seeded extractor poToken bytes=${it.size}")
        }
    }

    init {
        // (v1.14.3 Stage V, item 59) A new session owns a fresh
        // debug snapshot: a stale itag / compression / sequence
        // from the previous video must never leak into this
        // session's overlay detail line or debug line.
        lastSelectedVideoItag = null
        lastSelectedAudioItag = null
        lastSegmentCompression = null
        lastSegmentSequence = null
        lastSegmentFirstBytes = null
        lastSegmentBytes = null
        lastSegmentDeclaredCompression = null
        // LiteTube's PoTokenGenerator returns the cached token as a String
        // ("" when there is none or it expired); upstream's PoTokenResult
        // carried the same raw string as streamingDataPoToken.
        //
        // (v1.14.3 Stage I, D1/item 1) That string is a base64url
        // encoding of the raw token bytes, so it is DECODED here (pad
        // first, fork padBase64 style) instead of sending the UTF-8
        // bytes of the string as v1.14.0–v1.14.2 did. Only the byte
        // count and the encoding choice are logged — never the value.
        val cached = PoTokenGenerator.getCachedWebClientPoToken(videoId)
        if (cached.isNotEmpty()) {
            val (bytes, encoding) = decodePoTokenBytes(cached)
            poToken = ByteString.copyFrom(bytes)
            Log.i(TAG, "SabrClient init: videoId=$videoId cachedPoToken=present bytes=${bytes.size} encoding=$encoding")
        } else {
            // (item 3) No cached token: the first fetchStreamData
            // proactively mints one (see fetchStreamData) instead of
            // sending the first request token-less.
            Log.i(TAG, "SabrClient init: videoId=$videoId cachedPoToken=empty (proactive mint on first fetch)")
        }
    }

    /**
     * Initialized formats.
     *
     * A format is initialized when the stream sends a [UMPPartId.FORMAT_INITIALIZATION_METADATA] part,
     * containing the metadata of the format.
     *
     * Each format is identified by its `itag`.
     */
    private val initializedFormats = mutableMapOf<Int, InitializedFormat>()

    /**
     * (v1.14.3 Stage III, items 36/42) Thread-safe snapshots of
     * per-format facts the chunk source needs from the player's
     * loading thread. `initializedFormats` itself lives on the
     * single-thread dispatcher and must not be read from another
     * thread (a plain HashMap read racing a put can corrupt); these
     * ConcurrentHashMaps are written on the dispatcher in processPart
     * and read from DefaultSabrChunkSource.onChunkLoadCompleted.
     * Values only: no token, no URL, no media bytes.
     */
    /** itag -> FORMAT_INITIALIZATION_METADATA endTimeMs. */
    private val metadataDurationsMs = ConcurrentHashMap<Int, Long>()
    /** itag -> short init-segment description (bytes + first bytes hex). */
    private val initSegmentDescriptions = ConcurrentHashMap<Int, String>()
    /** (Phase 2) itag -> last segment number snapshot, so the SABR
     *  downloader can read it off the dispatcher thread safely
     *  (initializedFormats itself is dispatcher-confined). */
    private val endSegmentNumbers = ConcurrentHashMap<Int, Long>()

    /**
     * (item 45) The session-level fatal error, if the server killed
     * the session (SABR_ERROR part). Null while the session is alive.
     * Read by DefaultSabrChunkSource.maybeThrowError so a dead session
     * surfaces even when no segment fetch is in flight (getNextSegment
     * already throws the same error when it is called).
     */
    fun getFatalError(): SabrError? = fatalError

    /**
     * (item 36) The FORMAT_INITIALIZATION_METADATA endTimeMs for
     * [itag], or null when the format was never initialised. One of
     * the three duration sources the chunk source reconciles the
     * period duration against after the init chunk completes.
     */
    fun getMetadataDurationMs(itag: Int): Long? = metadataDurationsMs[itag]

    /**
     * (item 42) A short description of the init segment received for
     * [itag] (`initBytes=<n> initSeq=<n> firstBytes=<hex>`), or null
     * when no init segment arrived — the chunk source puts it in the
     * init-watchdog fatal error so logcat shows what the extractor
     * was given to parse an index from.
     */
    fun describeInitSegment(itag: Int): String? = initSegmentDescriptions[itag]

    /**
     * Partial segments that are being processed.
     *
     * Segments are stored here temporarily until they are fully processed.
     */
    private val partialSegments = mutableMapOf<Int, Segment>()

    /** HTTP Client for requesting UMP data. */
    private val client: OkHttpClient = OkHttpClient.Builder()
        // (v1.14.3 Stage I, item 23) Explicit timeouts, matching the
        // direct-URL client pattern: a stalled SABR POST must fail
        // loudly instead of hanging the loader thread forever.
        // (v1.15.0, signed config) The timeouts come from the active
        // signed config when it sets them, else the baked-in 30 s
        // below. Read at construction — a SabrClient is built per
        // playback session, so a config change applies to the next
        // session, not a running one. v1 signs an empty sabr object,
        // so this changes nothing.
        .connectTimeout(RemoteConfig.sabrConnectTimeoutMs() ?: SABR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(RemoteConfig.sabrReadTimeoutMs() ?: SABR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .addHeader("Content-Type", CONTENT_TYPE)
                .addHeader("Accept-Encoding", ENCODING)
                .addHeader("Accept", ACCEPT)
                .addHeader("Origin", YOUTUBE_FRONTEND_URL)
                .addHeader("Referer", "${YOUTUBE_FRONTEND_URL}/")
                .addHeader("User-Agent", USER_AGENT)
                .build()
            chain.proceed(request)
        }
        .build()

    /** Sequence number of the request. */
    private var requestNumber = 1

    /**
     * PlaybackCookie
     *
     * This cookie needs to be passed to subsequent requests.
     */
    private var playbackCookie: PlaybackCookie? = null

    /**
     * Back off time until the server accepts the next request in milliseconds.
     *
     * When set, the client should wait the specified amount of time before making another
     * request. The server will not send any further data during this period.
     */
    private var backoffTime: Int? = null

    /** SABR contexts for the stream. */
    private val sabrContexts = mutableMapOf<Int, SabrContext>()

    /** Active SABR contexts that should be sent with requests. */
    private val activeSabrContexts = mutableSetOf<Int>()

    /** Timestamp of the last seek */
    var lastSeekMs: Long? = null

    /** Timestamp when the last request was made  */
    private var lastRequestMs: Long? = null

    /**
     * Timestamp when the user/player last selected a format.
     *
     * For us, all format selections are manual, as we do not let the server decide the format.
     **/
    var lastManualFormatSelectionMs: Long? = null

    /**
     * Timestamp when the user last made an action.
     *
     * This is likely the same as [lastManualFormatSelectionMs] for us,
     * as we handle no other actions.
     **/
    var lastActionMs: Long? = null

    // ---- (v1.14.3 Stage I) hardening state ----

    /** Redirects followed this session (D3: cap 3, reset on a media-bearing response). */
    private var redirectCount = 0

    /** RELOAD hot-swaps performed this session (item 7: max 2). */
    private var reloadCount = 0

    /** Consecutive status-2 (attestation-pending) responses with no media (item 4: throw at 3). */
    private var consecutiveAttestationPending = 0

    /** An unknown StreamProtectionStatus was seen on the last response (item 5). */
    private var unknownProtectionStatusSeen = false

    /** The next request must force a token regen (item 5). */
    private var forceTokenRegenNextRequest = false

    /** The one-shot proactive mint (item 3) has been attempted. */
    private var proactiveMintAttempted = false

    /** The "SABR session dead" line (item 25) has been logged. */
    private var fatalErrorLogged = false

    /** The batch currently being read carried MEDIA bytes (item 8: redirect reset). */
    private var batchHadMedia = false

    /**
     * EWMA bitrate (bits/s) from ACTUAL SABR fetch bytes/time (item 23),
     * sent as ClientAbrState.bandwidth_estimate. 0 until the first fetch
     * completes. The old DefaultBandwidthMeter singleton is NOT used
     * here: it measures the in-memory reads SabrDataSource serves, which
     * is not a network estimate at all.
     */
    private var bandwidthEstimateBps: Long = 0L
    private var bandwidthEstimateLogged = false

    /**
     * Counts the bytes of one SABR response body and folds the
     * bytes/time sample into [bandwidthEstimateBps] when the stream
     * closes (item 23). Wraps the response body stream returned by
     * [fetchStreamData]; media() closes it via `use`.
     */
    private inner class CountingInputStream(
        source: InputStream,
        private val startedAtMs: Long,
    ) : FilterInputStream(source) {
        private var bytesRead: Long = 0L

        override fun read(): Int = super.read().also { if (it != -1) bytesRead++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) bytesRead += it }

        override fun close() {
            try {
                super.close()
            } finally {
                updateBandwidthEstimate(bytesRead, System.currentTimeMillis() - startedAtMs)
            }
        }
    }

    private fun updateBandwidthEstimate(bytes: Long, elapsedMs: Long) {
        if (bytes <= 0 || elapsedMs <= 0) return
        val sampleBps = bytes * 1000L / elapsedMs
        bandwidthEstimateBps = if (bandwidthEstimateBps == 0L) {
            sampleBps
        } else {
            // EWMA, alpha 1/8: steady enough to report, fast enough to
            // track a real change in the connection.
            (bandwidthEstimateBps * 7 + sampleBps) / 8
        }
        if (!bandwidthEstimateLogged) {
            bandwidthEstimateLogged = true
            Log.d(TAG, "bandwidth estimate: first sample ${bandwidthEstimateBps} bps ($bytes bytes in ${elapsedMs}ms)")
        }
    }

    /**
     * LiteTube equivalent of LibreTube's `DisplayHelper.supportsHdr`: true
     * when the default display reports any HDR type. LiteTube has no
     * DisplayHelper; a display that cannot answer is treated as SDR rather
     * than crashing playback.
     */
    private fun supportsHdr(context: Context): Boolean {
        return try {
            val displayManager =
                context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
            display?.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * (Phase 1, v1.15.15) VideoFormatCapability list from the real
     * hardware decoders (MediaCodecList, same source SabrManifest
     * filters representations with): a codec is advertised only
     * when a decoder for its mime exists, `efficient` only when
     * that decoder is hardware-accelerated (API 29+; older devices
     * report false rather than guess), and 10-bit only when a
     * decoder profile level says so (HEVC Main10, VP9 Profile 2/3,
     * AV1 Main10). The protobuf enum NUMBER is sent, not the
     * Kotlin ordinal. Computed once per session; a MediaCodecList
     * failure advertises nothing rather than everything.
     */
    private val cachedCapabilities:
        List<VideoFormatCapability> by lazy { queryDeviceCapabilities() }

    private fun deviceVideoFormatCapabilities(): List<VideoFormatCapability> =
        cachedCapabilities

    private fun queryDeviceCapabilities(): List<VideoFormatCapability> {
        val mimeByCodec = mapOf(
            VideoFormatCapability.VideoCodec.H263 to "video/3gpp",
            VideoFormatCapability.VideoCodec.H264 to "video/avc",
            VideoFormatCapability.VideoCodec.VP8 to "video/x-vnd.on2.vp8",
            VideoFormatCapability.VideoCodec.VP9 to "video/x-vnd.on2.vp9",
            VideoFormatCapability.VideoCodec.MPEG4 to "video/mp4v-es",
            VideoFormatCapability.VideoCodec.AV1 to "video/av01",
            VideoFormatCapability.VideoCodec.H265 to "video/hevc"
        )
        val tenBitProfiles = setOf(
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            MediaCodecInfo.CodecProfileLevel.VP9Profile2,
            MediaCodecInfo.CodecProfileLevel.VP9Profile3,
            MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
            MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10
        )
        val decoders = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder }
        }.getOrElse {
            Log.w(TAG, "MediaCodecList unavailable; advertising no video capabilities")
            return emptyList()
        }
        return mimeByCodec.mapNotNull { (codec, mime) ->
            val supporting = decoders.filter { info ->
                runCatching { mime in info.supportedTypes }.getOrDefault(false)
            }
            if (supporting.isEmpty()) return@mapNotNull null
            val efficient = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                supporting.any { it.isHardwareAccelerated }
            val tenBit = supporting.any { info ->
                runCatching {
                    info.getCapabilitiesForType(mime).profileLevels
                        .any { it.profile in tenBitProfiles }
                }.getOrDefault(false)
            }
            VideoFormatCapability.newBuilder()
                .setVideoCodec(codec.number)
                .setIs10BitSupported(tenBit)
                .setEfficient(efficient)
                .build()
        }
    }

    @OptIn(UnstableApi::class)
    fun selectFormat(representation: Representation) {
        if (videoFormat == representation || audioFormat == representation) {
            return
        }

        if (MimeTypes.isAudio(representation.format.containerMimeType)) {
            audioFormat = representation
        } else if (MimeTypes.isVideo(representation.format.containerMimeType)) {
            videoFormat = representation
        } else {
            // (v1.14.3 Stage III, item 35) A representation that is
            // neither audio nor video (unknown/null container mime,
            // unclassifiable codec) is ignored by selection — say so
            // loudly instead of silently dropping it, or a video
            // with no playable rendition looks like a network error.
            Log.w(
                TAG,
                "selectFormat: representation matches neither audio nor video " +
                    "(itag=${representation.sabrFormat.itag} " +
                    "containerMimeType=${representation.format.containerMimeType} " +
                    "sampleMimeType=${representation.format.sampleMimeType} " +
                    "codecs=${representation.format.codecs}); ignoring"
            )
        }

        // (v1.14.3 Stage I, item 22) Which formats the session is
        // actually requesting — the first thing logcat needs when a
        // video plays the wrong rendition or none at all.
        Log.i(TAG, "selectFormat: videoItag=${videoFormat?.sabrFormat?.itag} audioItag=${audioFormat?.sabrFormat?.itag}")
        // (v1.14.3 Stage V, item 59) Keep the debug snapshot
        // current: the overlay detail line and the hidden debug line
        // read the selected itags from it.
        lastSelectedVideoItag = videoFormat?.sabrFormat?.itag
        lastSelectedAudioItag = audioFormat?.sabrFormat?.itag
        // (v1.15.9) Same itags in the probe: the companion snapshot
        // above is reset by every client init, the probe only by a
        // new source attempt (playSource), so the overlay keeps the
        // current attempt's itags even after a ladder rebuild.
        SabrProbe.recordSelectedItags(videoFormat?.sabrFormat?.itag, audioFormat?.sabrFormat?.itag)
    }

    /**
     * Get the number of the last segment.
     *
     * Calling [getNextSegment] with [PlaybackRequest.segment] set to a value larger than the last
     * segment number will crash the client.
     */
    fun getEndSegmentNumber(formatId: FormatId): Long? = endSegmentNumbers[formatId.itag]

    /**
     * Returns the segment specified in [playbackRequest].
     * Segments are usually of a length between 2 and 10 seconds.
     *
     * (v1.14.3 Stage I, item 15) Never returns null: a batch that
     * contained no segment for the requested sequence throws a named
     * exception instead of handing null into the `!!` in SabrDataSource.
     */
    fun getNextSegment(playbackRequest: PlaybackRequest): Segment {
        val fatal = fatalError
        if (fatal != null) {
            throw Exception("SABR error: ${fatal.type}")
        }
        val itag = playbackRequest.format.itag

        // (v1.14.3 Stage III, item 43) Diagnostic-only: JVM asserts
        // are disabled in release builds, so this never guards
        // anything on a phone — it only fires under a local JVM test
        // run. The real guard is the segmentCount / endOfStream
        // handling in DefaultSabrChunkSource.getNextChunk.
        // the player should never request data past the end of the stream
        assert(
            playbackRequest.playerPosition < (initializedFormats[itag]?.duration ?: Long.MAX_VALUE)
        ) { "Requested segment for finished format" }

        Log.d(
            TAG,
            "getNextSegment: loading media data for $itag at position ${playbackRequest.playerPosition}"
        )

        return runBlocking {
            // ensure that the data is only ever accessed by a single thread
            withContext(dispatcher) {
                // (Phase 1, v1.15.15) Synchronize buffered segments
                // INSIDE the dispatcher: this retainAll used to mutate
                // the plain MutableMap from the caller thread while
                // media() wrote it on the dispatcher — a data race.
                initializedFormats[itag]?.bufferedSegments?.keys
                    ?.retainAll(playbackRequest.bufferedSegments)
                var format = initializedFormats[itag]
                if (format == null || !format.hasSegment(playbackRequest.segment)) {
                    // remove segments that where downloaded, but never requested by the player
                    // (e.g. due to seeking), to avoid keeping them around forever and thus leaking memory
                    format?.downloadedSegments?.clear()
                    // (v1.14.3 Stage I, item 19) Drop half-assembled
                    // partials for THIS format too — the fresh fetch
                    // below re-sends them. Per-format on purpose: the
                    // other format's in-flight partial belongs to a
                    // later batch and must survive.
                    partialSegments.entries.removeAll { it.value.header.formatId.itag == itag }

                    // fetch new data
                    media(playbackRequest)

                    // clear previous formats to prevent advertising stale data to the server/buffering them
                    // we only dio this after requesting new data, to avoid accidentally clearing to the currently selected format,
                    // e.g. killing the current buffer
                    initializedFormats.keys.retainAll { audioFormat?.sabrFormat?.itag == it || videoFormat?.sabrFormat?.itag == it }
                }
                format = format ?: initializedFormats[itag]
                // (item 15) Defence log kept even though the throw below
                // makes it unreachable in the normal flow.
                val segment = format?.getSegment(playbackRequest.segment)
                if (segment == null) {
                    Log.e(TAG, "getNextSegment: batch contained no segment ${playbackRequest.segment} for itag $itag")
                    throw Exception("SABR batch contained no segment ${playbackRequest.segment} for itag $itag")
                }
                // (v1.14.3 Stage V, item 59) Last served segment, for
                // the hidden debug line's `seg <seq>`.
                lastSegmentSequence = segment.sequenceNumber
                return@withContext segment
            }
        }
    }


    /**
     * Extracts the raw media data from the stream.
     *
     * The data is returned as a pair of lists: (audio segments, video segments).
     *
     * (v1.14.3 Stage I, items 7/14) The fetch+parse of one batch lives
     * in [fetchAndParseBatch]; this loop only adds the RELOAD hot-swap:
     * on a ReloadPlayerResponse the reloader (if set and budget
     * remains) re-resolves the video's SABR info, the session
     * hot-swaps url + ustreamerConfig + poToken, clears the SABR
     * contexts, KEEPS requestNumber/playbackCookie, and retries the
     * in-flight request in place. Any throw out of here clears
     * [partialSegments] (try/finally) so a half-assembled segment can
     * never be resumed against a different batch.
     */
    private suspend fun media(playbackRequest: PlaybackRequest) {
        var completed = false
        try {
            while (true) {
                try {
                    fetchAndParseBatch(playbackRequest)
                    completed = true
                    return
                } catch (e: ReloadRequestedException) {
                    val reloader = infoReloader
                    if (reloader == null) {
                        Log.w(TAG, "media: server requested player reload but no info reloader is set; failing")
                        throw Exception("Server requested player reload")
                    }
                    if (reloadCount >= MAX_RELOADS_PER_SESSION) {
                        Log.w(TAG, "media: server requested player reload but budget spent ($reloadCount/$MAX_RELOADS_PER_SESSION)")
                        throw Exception("Server requested player reload")
                    }
                    reloadCount++
                    Log.i(TAG, "media: server requested player reload ($reloadCount/$MAX_RELOADS_PER_SESSION), re-fetching SABR info for $videoId")
                    val reloaded = try {
                        reloader(videoId)
                    } catch (re: Exception) {
                        Log.e(TAG, "media: info reloader failed", re)
                        throw Exception("Server requested player reload")
                    } ?: run {
                        Log.w(TAG, "media: info reloader returned null for $videoId")
                        throw Exception("Server requested player reload")
                    }
                    // Hot-swap: new endpoint + config + token. The
                    // requestNumber and playbackCookie are deliberately
                    // KEPT (the server's session continues); the SABR
                    // contexts belong to the old config and go, as do
                    // half-assembled partials from the aborted batch —
                    // the retry re-sends them.
                    url = reloaded.url
                    ustreamerConfig = ByteString.copyFrom(reloaded.ustreamerConfig)
                    poToken = ByteString.copyFrom(reloaded.poToken)
                    sabrContexts.clear()
                    activeSabrContexts.clear()
                    partialSegments.clear()
                    Log.i(
                        TAG,
                        "media: hot-swapped SABR info (new url host=${hostOf(url)}, " +
                            "ustreamerConfig=${reloaded.ustreamerConfig.size} bytes, " +
                            "poToken=${reloaded.poToken.size} bytes); keeping requestNumber=$requestNumber"
                    )
                    // Loop retries the in-flight request in place.
                }
            }
        } finally {
            if (!completed) partialSegments.clear()
        }
    }

    /**
     * One fetch + incremental UMP parse of a single SABR batch.
     *
     * STREAMING READ (LiteTube change, see the file header): upstream
     * buffered the whole response with response.body.bytes() before
     * parsing. A 4K SABR batch is 50-150 MB; here the response is read
     * in 64 KiB chunks and each UMP part is processed as soon as it is
     * complete, so the pending buffer holds at most one incomplete part
     * plus one read chunk — never the whole batch. Framing lives in
     * [UmpStreamFramer] (amortised-growth buffer; the round-1 framing
     * fix is exact there).
     */
    private suspend fun fetchAndParseBatch(playbackRequest: PlaybackRequest) {
        batchHadMedia = false
        fetchStreamData(playbackRequest, audioFormat, videoFormat).use { stream ->
            val framer = UmpStreamFramer()
            val chunk = ByteArray(STREAM_READ_CHUNK_SIZE)
            try {
                while (true) {
                    framer.drainParts(::processPart)

                    val read = stream.read(chunk)
                    if (read == -1) break
                    if (read == 0) continue

                    framer.feed(chunk, read)
                }

                framer.drainParts(::processPart)
                // (item 14) A batch that ends mid-part is corrupt, not
                // ignorable: finish() throws with the leftover count.
                framer.finish()
            } catch (e: IllegalStateException) {
                // UMP framing failures (part too large, unparseable
                // part, truncated batch / leftover bytes): log with the
                // throwable, then let it propagate — never hand a
                // half-parsed batch to the player.
                Log.e(TAG, "media: UMP parse failure: ${e.message}", e)
                throw e
            }
        }
        // (item 8 / D3) This response carried media: the current URL
        // works, so the redirect counter resets.
        if (batchHadMedia) redirectCount = 0
    }

    /** Host part of a URL for logs — never the full URL (item 8). */
    private fun hostOf(rawUrl: String): String =
        runCatching { android.net.Uri.parse(rawUrl).host }.getOrNull() ?: "unknown"

    /**
     * Fetches streaming data from the URL.
     *
     * Returns the response body as a stream: the caller reads (and closes)
     * it incrementally — the batch is never buffered whole in memory. See
     * [media].
     */
    private suspend fun fetchStreamData(
        playbackRequest: PlaybackRequest,
        audioFormat: Representation?,
        videoFormat: Representation?,
    ): InputStream {
        backoffTime?.let { backoff ->
            // (v1.14.3 Stage I, item 9 / D2) The server's backoff is
            // honoured, but never above the 30 s cap — above it the
            // session fails loudly instead of stalling the player.
            if (backoff > MAX_BACKOFF_MS) {
                backoffTime = null
                throw SabrProtocolException("SABR backoff ${backoff}ms exceeds cap ${MAX_BACKOFF_MS}ms")
            }
            Log.i(TAG, "fetchStreamData: honouring backoff ${backoff}ms before making a request")
            delay(backoff.toLong())
            backoffTime = null
        }

        // (item 5) An unknown protection status on the last response
        // forces a token-regen attempt on this request, via the same
        // path as a status-2 regen. A failed regen keeps the old token.
        if (forceTokenRegenNextRequest) {
            forceTokenRegenNextRequest = false
            try {
                Log.i(TAG, "fetchStreamData: unknown protection status seen, forcing token regen")
                generatePoToken(forceRefresh = true)?.let { poToken = it }
            } catch (e: Exception) {
                Log.w(TAG, "fetchStreamData: forced token regen failed (${e.message}), keeping previous token")
            }
        } else if (poToken == null && !proactiveMintAttempted) {
            // (item 3) Proactive mint: the session started with no
            // cached token, so mint one now — once per session — rather
            // than sending the first request token-less and waiting for
            // attestation-pending to tell us. Still empty after the
            // mint: WARN with the videoId and proceed (soft-fail).
            proactiveMintAttempted = true
            poToken = generatePoToken()
            if (poToken == null) {
                Log.w(TAG, "fetchStreamData: no poToken available for videoId=$videoId, proceeding without one")
            }
        }

        val now = Instant.now().toEpochMilli()
        // (item 21) A malformed xtags string must never break the
        // request: fall back to no-xtags (DRC/voice-boost false) and
        // log the itag.
        val audioItag = audioFormat?.formatId()?.itag
        val xtags = audioFormat?.formatId()?.xtags?.let { xtagsString ->
            runCatching { Xtags(xtagsString) }.getOrNull().also {
                if (it == null) {
                    Log.w(TAG, "fetchStreamData: ignoring malformed xtags for itag=$audioItag")
                }
            }
        }

        val playerTimeMs = playbackRequest.segmentStartTimeMs
        val clientState = ClientAbrState.newBuilder()
            .setPlayerTimeMs(playerTimeMs)
            // only set for mobile clients
            .setMediaCapabilities(
                MediaCapabilities.newBuilder()
                    .setHdrModeBitmask(if (supportsHdr(LiteTubeApp.instance)) 3 else 0)
                    // (Phase 1, v1.15.15) Real device capabilities
                    // (MediaCodecList), not "every codec, 10-bit,
                    // efficient" — claiming codecs the box cannot
                    // decode invites formats that then fail.
                    .addAllVideoFormatCapabilities(deviceVideoFormatCapabilities())
                    .build()
            )
            .setEnabledTrackTypesBitfield(if (videoFormat == null) 1 else 0)
            .setPlaybackRate(playbackRequest.playbackSpeed)
            .setElapsedWallTimeMs(lastRequestMs?.let { now -  it } ?: 0 )
            .setTimeSinceLastSeek(lastSeekMs?.let { now - it } ?: 0)
            .setTimeSinceLastManualFormatSelectionMs(lastManualFormatSelectionMs?.let { now - it } ?: 0)
            .setTimeSinceLastActionMs(lastActionMs?.let { now - it } ?: 0)
            .setAudioTrackId(audioFormat?.sabrFormat?.audioTrackId.orEmpty())
            .setDrcEnabled(audioFormat?.sabrFormat?.isDrc ?: false || xtags?.isDrcAudio() ?: false)
            .setEnableVoiceBoost(xtags?.isVoiceBoosted() ?: false)
            .setClientViewportIsFlexible(false)
            // (item 23) EWMA from actual fetch bytes/time (0 until the
            // first fetch completes) — not the DefaultBandwidthMeter
            // singleton, which measures in-memory reads.
            .setBandwidthEstimate(bandwidthEstimateBps)
            .setStickyResolution(max(videoFormat?.sabrFormat?.height ?: 0, 360))
            .setClientViewportHeight(max(videoFormat?.sabrFormat?.height ?: 0, 360))
            .setClientViewportWidth(max(videoFormat?.sabrFormat?.width ?: 0, 640))
            .setLastManualSelectedResolution(max(videoFormat?.sabrFormat?.height ?: 0, 360))
            .setVisibility(1)
            .build()

        val playbackRequest = VideoPlaybackAbrRequest.newBuilder().setClientAbrState(clientState)
            .setPlayerTimeMs(playerTimeMs)
            .setVideoPlaybackUstreamerConfig(ustreamerConfig)
            .addAllPreferredAudioFormatIds(listOfNotNull(audioFormat?.formatId()))
            .addAllPreferredVideoFormatIds(listOfNotNull(videoFormat?.formatId()))
            .addAllSelectedFormatIds(initializedFormats.values.map { it.id }.toList())
            .addAllBufferedRanges(initializedFormats.values.flatMap { it.buildBufferedRanges() })
            .setStreamerContext(
                StreamerContext.newBuilder()
                    .setPoToken(poToken ?: ByteString.empty())
                    .setClientInfo(
                        // (v1.15.13) Identify as MWEB (client id 2),
                        // the client whose player response issued
                        // this SABR session and whose poToken this
                        // request carries. The old visionOS identity
                        // (101 / RealityDevice) mismatched the MWEB
                        // ustreamer config + token, and the server
                        // answered STREAM_PROTECTION attestation-
                        // required (diagnostics 15 Dec v1.15.12).
                        // PipePipe's SABR helper sends MWEB id 2 +
                        // client version + en-US/US.
                        StreamerContext.ClientInfo.newBuilder()
                            .setClientName(2)
                            .setClientVersion(mwebClientVersion())
                            .setAcceptLanguage("en-US")
                            .setAcceptRegion("US")
                            .build()
                    )
                    .addAllSabrContexts(activeSabrContexts.mapNotNull { sabrContexts[it] })
                    .addAllUnsentSabrContexts(
                        sabrContexts.keys.filter { it !in activeSabrContexts })
                    .setPlaybackCookie(playbackCookie?.toByteString() ?: ByteString.empty())
                    .build()
            )
            .build()

        // (item 22) Pre-POST line: request number, formats and token
        // presence — the minimum needed to tell a token problem from a
        // format problem in logcat. No token value, ever. Logged BEFORE
        // the request is built, so `requestNumber` here is the rn the
        // URL below will carry.
        Log.i(
            TAG,
            "fetchStreamData: rn=$requestNumber videoItag=${videoFormat?.formatId()?.itag} " +
                "audioItag=$audioItag poToken=${if (poToken != null) "present" else "empty"}"
        )

        // ideally we would use HTTP3 here, like the official, however okhttp does not support it
        val request = Request.Builder()
            .url("$url&rn=${requestNumber++}")
            .post(
                playbackRequest.toByteArray()
                    .toRequestBody(CONTENT_TYPE.toMediaType())
            )
            .build()

        lastRequestMs = Instant.now().toEpochMilli()
        val fetchStartedAtMs = System.currentTimeMillis()
        val response = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            Log.e(TAG, "fetchStreamData: SABR request failed", e)
            throw e
        }
        if (!response.isSuccessful) {
            Log.e(TAG, "fetchStreamData: Failed to fetch data (${response.code})")
            // The body is streamed, not consumed here: close the response
            // so the connection is released instead of leaking.
            response.close()
            // (item 10) 403 is a typed exception so the error
            // classification can tell it apart from other HTTP failures.
            if (response.code == 403) throw SabrHttpException(403)
            throw Exception("HTTP request failed: ${response.code}")
        }

        val bodyStream = response.body?.byteStream()
            ?: run {
                response.close()
                throw Exception("Empty SABR response body")
            }
        // (item 23) Count the actual response bytes: closing this
        // stream folds the bytes/time sample into the EWMA estimate.
        return CountingInputStream(bodyStream, fetchStartedAtMs)
    }

    /**
     * Parse a UMP Part, handling its contents as appropriate.
     *
     * @throws Exception if parsing fails or the part is invalid
     */
    private fun processPart(part: UmpParser.Part) {
        when (part.type) {
            UMPPartId.MEDIA_HEADER -> {
                val header = MediaHeader.parseFrom(part.data)
                val videoId = header.videoId
                val headerId = header.headerId
                val sequenceNumber = header.sequenceNumber
                val duration = if (header.hasDurationMs()) header.durationMs else {
                    ((header.timeRange.durationTicks.toDouble() / header.timeRange.timescale.toDouble()) * 1000).toLong()
                }

                // (v1.14.2) Log the compression flag per segment: the
                // next phone test's logcat shows whether the server
                // compresses segments for this client at all — the
                // MEDIA_END handler below decompresses them, and this
                // line is what proves the flag was (or was not) set.
                Log.i(TAG, "processPart: MEDIA_HEADER itag=${header.formatId.itag} init=${header.isInitSeg} seq=${header.sequenceNumber} contentLength=${header.contentLength} compression=${header.compressionAlgorithm}")
                if (videoId != this.videoId) {
                    Log.e(TAG, "processPart: Received unexpected media header for $videoId")
                    throw Exception("Header mismatch")
                }

                // (v1.14.3 Stage I, item 18) A MEDIA_HEADER for a format
                // with no FORMAT_INITIALIZATION_METADATA is a named
                // error, not an NPE — it means the server sent media
                // before ever initialising the format.
                val format = initializedFormats[header.formatId.itag]
                    ?: throw SabrProtocolException(
                        "SABR media for uninitialised itag=${header.formatId.itag} " +
                            "seq=$sequenceNumber (MEDIA_HEADER before FORMAT_INITIALIZATION_METADATA)"
                    )

                if (format.downloadedSegments.containsKey(sequenceNumber)) {
                    Log.w(TAG, "processPart: Segment $sequenceNumber is already downloaded. Ignoring.")
                    return
                }

                // (item 20) A second header for the same in-flight
                // partial overwrites it — loud, not silent.
                if (partialSegments.containsKey(headerId)) {
                    Log.w(TAG, "processPart: duplicate MEDIA_HEADER overwriting in-flight partial headerId=$headerId itag=${header.formatId.itag} seq=$sequenceNumber")
                }

                Log.v(TAG, "processPart: Enqueuing partial segment $headerId")
                partialSegments[headerId] = Segment(
                    header = header,
                    sequenceNumber = sequenceNumber,
                    data = mutableListOf(),
                    duration = duration
                )
            }

            UMPPartId.MEDIA -> {
                val parser = UmpParser(part.data)
                // (item 18) A MEDIA part with no header id is malformed
                // input, not a reason to NPE.
                val headerId = parser.readVarint()?.toInt()
                    ?: throw SabrProtocolException("SABR MEDIA part with empty payload (no header id)")

                // repeated segment are skipped, when their header is found and their not added
                // to the partial segment queue
                val segment = partialSegments[headerId] ?: return
                batchHadMedia = true
                // (v1.14.2) No per-part decompression here: a gzip/brotli
                // stream spans the whole segment, so it is decompressed
                // once, at MEDIA_END, after the length check — see
                // maybeDecompressSegment. (Upstream's TODO above this
                // line is the same gap, unhandled there.)
                segment.data.add(parser.data())
                // (item 19) Throw as soon as the bytes so far exceed the
                // header's contentLength — a duplicate MEDIA part for
                // the same segment trips this immediately instead of
                // waiting for MEDIA_END.
                checkSegmentNotOverflowing(segment)
            }

            UMPPartId.MEDIA_END -> {
                val parser = UmpParser(part.data)
                // (item 18) As for MEDIA: an empty payload is a named
                // error, not an NPE.
                val headerId = parser.readVarint()?.toInt()
                    ?: throw SabrProtocolException("SABR MEDIA_END part with empty payload (no header id)")
                // (item 20) A MEDIA_END with no open segment is an
                // orphan — log it with the header id and ignore it
                // instead of silently returning.
                val segment = partialSegments.remove(headerId) ?: run {
                    Log.w(TAG, "processPart: MEDIA_END with no open segment headerId=$headerId (orphan, ignoring)")
                    return
                }
                Log.v(TAG, "processPart: Dequeuing partial segment $headerId")

                // (item 11) The length check runs on the WIRE bytes —
                // the header's contentLength is the compressed length —
                // compared as Long, and only when the header carries
                // the field at all.
                try {
                    checkSegmentLength(segment)
                } catch (e: SabrProtocolException) {
                    Log.w(TAG, "processPart: ${e.message}")
                    throw e
                }

                // (v1.14.2) Decompress when the server sent this segment
                // compressed: MediaHeader.compression_algorithm 1 = GZIP,
                // 2 = BROTLI. The length check above runs on the WIRE
                // bytes (the header's contentLength is the compressed
                // length); decompression runs after it, before the
                // segment is stored. Uncompressed segments (algorithm
                // 0/unset) pass through byte-identical. This mirrors the
                // fork extractor's SabrMediaSegmentCollector
                // .maybeDecompress — LiteTube fed the compressed bytes
                // straight to ExoPlayer, which could match no container
                // and failed every video with code 3003
                // (UnrecognizedInputFormatException), 8 Dec 2026.
                // Upstream LibreTube has the same gap (a TODO, no
                // decompression) — its "not sent for the WEB client"
                // note does not cover the visionOS client used here.
                val decompressed = maybeDecompressSegment(segment)
                if (decompressed != null) {
                    segment.data.clear()
                    segment.data.add(decompressed)
                }

                // (item 13 / D12) Never hand an empty segment to the
                // player: a decompression that yields 0 bytes (or an
                // empty segment at all) is a loud failure, not a
                // 0-byte chunk for the extractor to choke on.
                if (segment.length() == 0) {
                    throw SabrProtocolException(
                        "SABR segment decompressed to empty: itag=${segment.header.formatId.itag} " +
                            "seq=${segment.sequenceNumber} init=${segment.header.isInitSeg}"
                    )
                }

                // (item 18) As in MEDIA_HEADER: media for a format
                // that was never initialised is a named error.
                val format = initializedFormats[segment.header.itag]
                    ?: throw SabrProtocolException(
                        "SABR media for uninitialised itag=${segment.header.itag} " +
                            "seq=${segment.sequenceNumber} (MEDIA_END before FORMAT_INITIALIZATION_METADATA)"
                    )
                format.downloadedSegments[segment.sequenceNumber] = segment

                // (v1.14.3 Stage III, item 41 / D8) Cap the per-format
                // downloaded-segment cache at 64 entries: a long video
                // must not grow it without bound. Evict the oldest
                // UNREQUESTED segment (anything still in the map was
                // never asked for — getSegment removes on request).
                while (format.downloadedSegments.size > MAX_DOWNLOADED_SEGMENTS) {
                    val oldestSeq = format.downloadedSegments.keys.min()
                    format.downloadedSegments.remove(oldestSeq)
                    Log.i(
                        TAG,
                        "processPart: evicted oldest unrequested segment " +
                            "seq=$oldestSeq itag=${segment.header.formatId.itag} " +
                            "(downloadedSegments cap $MAX_DOWNLOADED_SEGMENTS)"
                    )
                }

                if (segment.header.isInitSeg) {
                    format.initSegment = segment
                    // (item 40) Log the init sequence number on
                    // receipt: the chunk source's init watchdog and
                    // the segment-0 lookup both depend on which
                    // sequence number the server stamped the init
                    // segment with, and it is not always 0.
                    val initFirstBytes = segment.data.firstOrNull()?.take(16)
                        ?.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.orEmpty()
                    Log.i(
                        TAG,
                        "processPart: init segment received itag=${segment.header.formatId.itag} " +
                            "seq=${segment.sequenceNumber} bytes=${segment.length()} firstBytes=$initFirstBytes"
                    )
                    // (item 42) Snapshot for the chunk source's init
                    // watchdog (read from the loading thread).
                    initSegmentDescriptions[segment.header.formatId.itag] =
                        "initBytes=${segment.length()} initSeq=${segment.sequenceNumber} " +
                            "firstBytes=$initFirstBytes"
                }

                // Media arrived: the attestation-pending streak (item 4)
                // and the unknown-status flag (item 5) are broken.
                consecutiveAttestationPending = 0
                unknownProtectionStatusSeen = false
            }

            UMPPartId.NEXT_REQUEST_POLICY -> {
                val policy = NextRequestPolicy.parseFrom(part.data)
                backoffTime = policy.backoffTimeMs
                // (item 9) Only overwrite the playback cookie when the
                // policy actually carries one — an absent field must
                // not clobber the cookie the session already has.
                if (policy.hasPlaybackCookie()) {
                    playbackCookie = policy.playbackCookie
                }
            }

            UMPPartId.FORMAT_INITIALIZATION_METADATA -> {
                val metadata = FormatInitializationMetadata.parseFrom(part.data)

                val duration = metadata.endTimeMs
                val endSegmentNumber = metadata.endSegmentNumber
                val formatId = metadata.formatId
                val itag = formatId.itag

                if (initializedFormats.containsKey(itag)) {
                    Log.w(TAG, "processPart: Skipping already initialized format `$itag`")
                    return
                }

                val format = InitializedFormat(
                    id = formatId,
                    endSegmentNumber = endSegmentNumber,
                    duration = duration
                )
                initializedFormats[itag] = format
                endSegmentNumbers[itag] = endSegmentNumber
                // (v1.14.3 Stage III, item 36) Snapshot the metadata
                // duration for the chunk source's period-duration
                // reconciliation (read from the loading thread).
                metadataDurationsMs[itag] = duration
            }

            UMPPartId.SABR_REDIRECT -> {
                val redirect = SabrRedirect.parseFrom(part.data)
                // (item 8 / D3) Redirects are capped at 3 per session
                // and must stay on HTTPS *.googlevideo.com. Only the
                // host is ever logged — never the full URL.
                val host = hostOf(redirect.url)
                val scheme = runCatching { android.net.Uri.parse(redirect.url).scheme }.getOrNull()
                val hostOk = host == "googlevideo.com" || host.endsWith(".googlevideo.com")
                if (scheme != "https" || !hostOk) {
                    Log.e(TAG, "processPart: SABR redirect rejected (not HTTPS *.googlevideo.com): scheme=$scheme host=$host")
                    throw SabrProtocolException("SABR redirect to disallowed host: $host")
                }
                redirectCount++
                if (redirectCount > MAX_REDIRECTS_PER_SESSION) {
                    throw SabrProtocolException("SABR redirect limit exceeded")
                }
                Log.i(TAG, "processPart: SABR redirect $redirectCount/$MAX_REDIRECTS_PER_SESSION host=$host")
                url = redirect.url
            }

            UMPPartId.SABR_CONTEXT_UPDATE -> {
                val contextUpdate = SabrContextUpdate.parseFrom(part.data)

                if (contextUpdate.writePolicy == SabrContextWritePolicy.KEEP_EXISTING &&
                    sabrContexts.containsKey(contextUpdate.type)) {
                    return
                }

                if (contextUpdate.sendByDefault) {
                    activeSabrContexts.add(contextUpdate.type)
                }

                sabrContexts[contextUpdate.type] =
                    SabrContext.newBuilder().setType(contextUpdate.type)
                        .setValue(contextUpdate.value).build()
            }

            UMPPartId.SABR_CONTEXT_SENDING_POLICY -> {
                val policy = SabrContextSendingPolicy.parseFrom(part.data)

                policy.startPolicyList.forEach { startPolicy ->
                    if (!activeSabrContexts.contains(startPolicy)) {
                        Log.v(TAG, "processPart: Server requested to enable SABR Context Update ($startPolicy)")
                        activeSabrContexts.add(startPolicy)
                    }
                }

                policy.stopPolicyList.forEach { stopPolicy ->
                    if (activeSabrContexts.contains(stopPolicy)) {
                        Log.v(TAG, "processPart: Server requested to disable SABR Context Update ($stopPolicy)")
                        activeSabrContexts.remove(stopPolicy)
                    }
                }

                policy.discardPolicyList.forEach { discardPolicy ->
                    if (activeSabrContexts.contains(discardPolicy)) {
                        Log.v(TAG, "processPart: Server requested to discard SABR Context Update ($discardPolicy)")
                        sabrContexts.remove(discardPolicy)
                    }
                }
            }

            UMPPartId.RELOAD_PLAYER_RESPONSE -> {
                // (item 7) The streams are expired or a new
                // configuration feature needs to be set. v1.14.0–v1.14.2
                // (and upstream LibreTube) deliberately crashed the
                // player here. Now media() catches this marker and
                // hot-swaps fresh SABR info in place when a reloader
                // is set and budget remains; without a reloader (or
                // with the budget spent) the throw below still ends
                // the session exactly as before, and MainActivity's
                // full re-resolve remains the fallback.
                Log.i(TAG, "processPart: server requested player reload (attempt ${reloadCount + 1}/$MAX_RELOADS_PER_SESSION)")
                throw ReloadRequestedException()
            }

            UMPPartId.STREAM_PROTECTION_STATUS -> {
                val status = StreamProtectionStatus.parseFrom(part.data)
                // https://github.com/coletdjnz/yt-dlp-dev/blob/5c0c2963396009a92101bc6e038b61844368409d/yt_dlp/extractor/youtube/_streaming/sabr/part.py
                when (status.status) {
                    1 -> {
                        Log.i(TAG, "processPart: [StreamProtectionStatus] OK")
                        consecutiveAttestationPending = 0
                        unknownProtectionStatusSeen = false
                    }
                    2 -> {
                        // (item 22) Attestation-pending is a warning,
                        // not an info line.
                        Log.w(TAG, "processPart: [StreamProtectionStatus] Attestation pending.")
                        // (item 4) Regen is best-effort: the old token
                        // is KEPT on any failure (never assign null),
                        // and after 3 consecutive status-2 responses
                        // with no media the session gives up.
                        val previousToken = poToken
                        try {
                            generatePoToken(forceRefresh = true)?.let { poToken = it }
                                ?: Log.w(TAG, "attestation regen failed (empty token), keeping previous token")
                        } catch (e: Exception) {
                            Log.w(TAG, "attestation regen failed (${e.message}), keeping previous token")
                            poToken = previousToken
                        }
                        consecutiveAttestationPending++
                        unknownProtectionStatusSeen = false
                        if (consecutiveAttestationPending >= MAX_CONSECUTIVE_ATTESTATION_PENDING) {
                            Log.e(TAG, "processPart: attestation pending $consecutiveAttestationPending times with no media, giving up")
                            throw Exception("Attestation required")
                        }
                    }
                    // we assume that we got an attestation pending warning before and already tried to regenerate the token,
                    // but it's not accepted, so we bail
                    3 -> {
                        // (item 6) Log at error level before throwing.
                        Log.e(TAG, "processPart: [StreamProtectionStatus] Attestation required (status 3) for $videoId")
                        throw Exception("Attestation required")
                    }
                    else -> {
                        // (item 5) Unknown status: WARN with videoId +
                        // status, force a token-regen attempt on the
                        // next request; if it repeats on the next
                        // response, the token path is dead — bail.
                        Log.w(TAG, "processPart: Unknown StreamProtectionStatus (${status.status}) for $videoId")
                        if (unknownProtectionStatusSeen) {
                            Log.e(TAG, "processPart: Unknown StreamProtectionStatus repeated for $videoId")
                            throw Exception("Attestation required")
                        }
                        unknownProtectionStatusSeen = true
                        forceTokenRegenNextRequest = true
                    }
                }
            }

            UMPPartId.SABR_ERROR -> {
                val error = SabrError.parseFrom(part.data)
                Log.e(TAG, "processPart: Received SABR error: ${error.type} (${error.code})")
                fatalError = error
                // (item 25) Log once, when the session dies: recovery
                // is a fresh SabrClient (one is created per media
                // source; MainActivity rebuild paths already do this).
                if (!fatalErrorLogged) {
                    fatalErrorLogged = true
                    Log.e(TAG, "SABR session dead (fatalError=${error.type} code=${error.code})")
                }
                throw Exception("SABR error: ${error.type}")
            }

            else -> {
                Log.w(TAG, "processPart: Unhandled UMP part ${part.type}")
            }
        }
    }

    /**
     * Decompresses a completed segment when the server sent it
     * compressed (see MEDIA_END), or null when the segment is
     * uncompressed and must pass through byte-identical. Mirrors the
     * fork extractor's SabrMediaSegmentCollector.maybeDecompress:
     * algorithm 1 = GZIP, 2 = BROTLI, 0/unset = raw. Anything else
     * throws instead of handing unknown bytes to the player. The
     * input is the CONCATENATED segment bytes — a gzip/brotli stream
     * spans the whole segment, so per-part decompression would fail.
     *
     * (v1.14.3 Stage I, item 12) The pure decision lives in
     * [maybeDecompressData] (SabrSegmentCodec.kt): before the UNKNOWN
     * passthrough it sniffs the gzip magic `1F 8B`, and a decompression
     * failure falls back to the raw bytes only when they already look
     * like a container. This wrapper only adds the logging (sizes,
     * and the failure WITH its throwable).
     */
    private fun maybeDecompressSegment(segment: Segment): ByteArray? {
        val algorithm = segment.header.compressionAlgorithm
        val compressed = segment.data.fold(ByteArrayOutputStream()) { out, bytes ->
            out.write(bytes)
            out
        }.toByteArray()
        val decompressed = try {
            maybeDecompressData(algorithm, compressed)
        } catch (e: Exception) {
            Log.e(TAG, "maybeDecompress: failed for itag=${segment.header.itag} seq=${segment.sequenceNumber} algorithm=$algorithm compressed=${compressed.size}", e)
            throw e
        }
        // (v1.15.5) Snapshot the bytes actually handed to the player
        // (after any decompression) for the error overlay + debug
        // line: first-bytes hex, size, and the flag the server
        // declared. The last segment wins; reset per session in init.
        val finalBytes = decompressed ?: compressed
        lastSegmentFirstBytes = finalBytes.take(8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        lastSegmentBytes = finalBytes.size
        lastSegmentDeclaredCompression = algorithm.name.lowercase()
        // (v1.14.3 Stage V, item 59) Record the effective segment
        // compression for the debug snapshot: the header algorithm,
        // except a flag-unset segment that actually decompressed via
        // a sniff (gzip magic or brotli-sniff) and a flag-unset
        // passthrough (genuinely uncompressed). A flagged algorithm
        // that failed to decompress but passed through on container
        // magic still reports the flag — that is what the server
        // said it was.
        lastSegmentCompression = when {
            decompressed != null && algorithm == CompressionType.UNKNOWN ->
                if (hasGzipMagic(compressed)) "gzip-sniffed" else "brotli-sniffed"
            algorithm == CompressionType.UNKNOWN -> "none"
            else -> algorithm.name.lowercase()
        }
        // (v1.15.9) Same facts in the probe, which — unlike the
        // companion snapshot above — is never reset by a client
        // init, so the overlay can name the bytes even after the
        // ladder rebuilds the source.
        SabrProbe.recordSegment(
            lastSegmentCompression,
            segment.sequenceNumber,
            lastSegmentFirstBytes,
            lastSegmentBytes,
            lastSegmentDeclaredCompression,
            segment.header.isInitSeg,
        )
        if (decompressed == null) {
            // Passthrough: either genuinely uncompressed, or
            // decompression failed but the raw bytes already look like
            // a container (see maybeDecompressData).
            if (algorithm != CompressionType.UNKNOWN) {
                Log.w(TAG, "maybeDecompress: itag=${segment.header.itag} seq=${segment.sequenceNumber} algorithm=$algorithm decompression failed, passing through raw bytes (container magic present)")
            } else if (!startsWithSegmentMagic(compressed)) {
                // (v1.15.9) The brotli sniff ran on these bytes and
                // found nothing — they used to go to the player raw
                // and fail there with the cryptic code 3003. The
                // segment guard below refuses them here instead, as
                // a named protocol failure the SABR ladder can
                // recover from (refresh/re-resolve).
                Log.e(TAG, "maybeDecompress: itag=${segment.header.itag} seq=${segment.sequenceNumber} init=${segment.header.isInitSeg} compression flag unset, not gzip, brotli-sniff failed, refusing non-media bytes=${compressed.size} firstBytes=$lastSegmentFirstBytes")
            }
            // (v1.15.9) The SABR equivalent of the direct guard: a
            // segment that does not start like media never reaches
            // the player. Genuinely uncompressed media starts with
            // segment magic, so it still passes through; anything
            // else throws here, named, with the bytes attached.
            try {
                requireSegmentMagic(
                    compressed,
                    segment.header.itag,
                    segment.sequenceNumber,
                    segment.header.isInitSeg,
                    algorithm.name.lowercase(),
                )
            } catch (e: SabrProtocolException) {
                SabrProbe.recordRefusedNonMedia()
                throw e
            }
            return null
        }
        if (algorithm == CompressionType.UNKNOWN) {
            val sniff = if (hasGzipMagic(compressed)) "gzip magic present, gunzipped" else "brotli-sniffed"
            Log.i(TAG, "maybeDecompress: itag=${segment.header.itag} seq=${segment.sequenceNumber} init=${segment.header.isInitSeg} compression flag unset but $sniff compressed=${compressed.size} -> decompressed=${decompressed.size}")
        } else {
            Log.i(TAG, "maybeDecompress: itag=${segment.header.itag} seq=${segment.sequenceNumber} init=${segment.header.isInitSeg} algorithm=$algorithm compressed=${compressed.size} -> decompressed=${decompressed.size}")
        }
        return decompressed
    }

    /**
     * Generates new poToken using the set generator.
     *
     * NOTE: This should use the same client used for the requests made for the server
     *
     * (v1.14.3 Stage I, items 1/2) The minted string is a base64url
     * encoding of the raw token bytes (D1), so it is decoded here —
     * both this call site and the init cached-token path go through
     * [decodePoTokenBytes]. [forceRefresh] is the attestation path:
     * the cached token is invalidated BEFORE minting, and the log
     * line names the regen. Only the byte count and the encoding
     * choice are logged — never the token value.
     */
    fun generatePoToken(forceRefresh: Boolean = false): ByteString? {
        if (forceRefresh) {
            Log.i(TAG, "attestation regen: invalidated cached token, minting fresh")
            PoTokenGenerator.invalidateMinter()
        }
        // LiteTube's PoTokenGenerator returns the raw token String ("" when
        // minting failed); upstream's PoTokenResult.streamingDataPoToken was
        // the same raw string, wrapped with toByteArray() there too.
        val token = PoTokenGenerator.getWebClientPoToken(videoId)
        if (token.isEmpty()) {
            Log.w(TAG, "generatePoToken: empty (minting failed or no WebView) for $videoId forceRefresh=$forceRefresh")
            return null
        }
        val (bytes, encoding) = decodePoTokenBytes(token)
        Log.i(TAG, "generatePoToken: success bytes=${bytes.size} encoding=$encoding for $videoId forceRefresh=$forceRefresh")
        return ByteString.copyFrom(bytes)
    }

    /**
     * (D1) Base64url-decodes a poToken string into the raw bytes the
     * protobuf field carries. The token as minted is unpadded
     * base64url, so `=` padding is added first (fork `padBase64`
     * style). On decode failure the UTF-8 bytes of the string are
     * returned once, with a log — the session still goes out with a
     * token instead of failing outright.
     *
     * Returns the bytes plus the encoding choice (`decoded` or
     * `utf8-fallback`) for the per-session log.
     */
    private fun decodePoTokenBytes(token: String): Pair<ByteArray, String> {
        val cleaned = token.trim()
        return try {
            val remainder = cleaned.length % 4
            val padded = if (remainder == 0) cleaned else cleaned + "=".repeat(4 - remainder)
            Base64.decode(padded, Base64.URL_SAFE) to "decoded"
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "decodePoTokenBytes: base64url decode failed (${e.message}), falling back to UTF-8 bytes")
            cleaned.toByteArray(Charsets.UTF_8) to "utf8-fallback"
        }
    }

    companion object {
        // (v1.14.3 Stage I, item 22) One TAG for the whole SABR layer:
        // was "SabrStream" here; SabrDataSource uses this same constant.
        const val TAG = "SabrClient"

        /** MWEB client version from the extractor (same value the
         *  player request used); a safe fallback if it throws. */
        private fun mwebClientVersion(): String = try {
            org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
                .getClientVersion()
        } catch (e: Exception) {
            "2.20250101.00.00"
        }
        private const val CONTENT_TYPE = "application/x-protobuf"
        private const val ENCODING = "identity"
        private const val ACCEPT = "application/vnd.yt-ump"
        // (v1.15.13) MWEB user agent, matching the MWEB player
        // request that issued this session (was the visionOS UA,
        // mismatched with the MWEB config/token).
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        // LiteTube has no ShareDialog.YOUTUBE_FRONTEND_URL constant; the
        // value is the same string upstream uses for Origin/Referer.
        private const val YOUTUBE_FRONTEND_URL = "https://www.youtube.com"

        // Read chunk for the streaming UMP parse in media(): large enough
        // to hold several small parts per read, small enough to stay cheap.
        private const val STREAM_READ_CHUNK_SIZE = 64 * 1024

        /** (item 9 / D2) Server backoff above this is a failure, not a delay. */
        private const val MAX_BACKOFF_MS = 30_000

        /** (item 8 / D3) SABR redirects allowed per session. */
        private const val MAX_REDIRECTS_PER_SESSION = 3

        /** (item 7) RELOAD hot-swaps allowed per session. */
        private const val MAX_RELOADS_PER_SESSION = 2

        /** (item 41 / D8) Downloaded segments kept per format. */
        private const val MAX_DOWNLOADED_SEGMENTS = 64

        /** (item 4) Consecutive status-2 responses with no media before giving up. */
        private const val MAX_CONSECUTIVE_ATTESTATION_PENDING = 3

        /** (item 23) Connect/read timeout for the SABR OkHttp client. */
        private const val SABR_TIMEOUT_MS = 30_000L

        /**
         * (item 7) The info reloader, set once by YoutubeRepository
         * init (Stage II). Null until then — a reload without it is
         * fatal, exactly as in v1.14.0–v1.14.2.
         */
        @Volatile
        private var infoReloader: SabrInfoReloader? = null

        fun setInfoReloader(reloader: SabrInfoReloader) {
            if (infoReloader != null) {
                Log.w(TAG, "setInfoReloader: reloader already set, ignoring second set")
                return
            }
            infoReloader = reloader
        }

        /** Test-only reset for the set-once reloader. */
        internal fun resetInfoReloaderForTest() {
            infoReloader = null
        }

        /**
         * (v1.14.3 Stage V, item 59) Last-known facts of the current
         * SABR session for MainActivity's error detail line and the
         * hidden long-press debug line. Itags, algorithm name and
         * sequence only — no token, no URL, no media bytes. Written
         * on the dispatcher / loading threads (selectFormat,
         * getNextSegment, maybeDecompressSegment), read on the main
         * thread; @Volatile single values are enough for a
         * diagnostic snapshot. Reset in init so one session never
         * leaks into the next; the last session wins if two clients
         * are ever alive at once (Activity + background service),
         * which is acceptable for a debug line.
         */
        @Volatile
        var lastSelectedVideoItag: Int? = null
        @Volatile
        var lastSelectedAudioItag: Int? = null
        @Volatile
        var lastSegmentCompression: String? = null
        @Volatile
        var lastSegmentSequence: Long? = null
        /** (v1.15.5) First 8 bytes (hex), byte count and declared
         *  compression flag of the last segment handed to the player
         *  — the code 3003 diagnosis for the overlay detail line.
         *  Written in maybeDecompressSegment, reset in init. */
        @Volatile
        var lastSegmentFirstBytes: String? = null
        @Volatile
        var lastSegmentBytes: Int? = null
        @Volatile
        var lastSegmentDeclaredCompression: String? = null

        /**
         * The current debug snapshot, or null when nothing has been
         * selected yet (no itag to report — the overlay/debug line
         * omit the SABR tail entirely instead of inventing one).
         */
        fun lastDebugInfo(): SabrDebugInfo? {
            val video = lastSelectedVideoItag
            val audio = lastSelectedAudioItag
            if (video == null && audio == null) return null
            return SabrDebugInfo(
                video, audio, lastSegmentCompression, lastSegmentSequence,
                lastSegmentFirstBytes, lastSegmentBytes, lastSegmentDeclaredCompression
            )
        }
    }
}