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
 *   returns the same raw String; both call sites wrap it with
 *   `ByteString.copyFrom(token.toByteArray())`, mirroring upstream's
 *   `ByteString.copyFrom(streamingDataPoToken.toByteArray())` (LibreTube's
 *   streamingDataPoToken IS that same raw string — see its PoTokenGenerator,
 *   `PoTokenResult(visitorData, poToken, poToken)`). Made public in
 *   PoTokenGenerator.kt in Stage 3 (it was private when this file was staged).
 * - `LibreTubeApp.instance` -> LiteTube's `LiteTubeApp.instance` (same shape:
 *   Application singleton), for the bandwidth meter and the HDR check.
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
 *   (`readVarintAt` / `partLengthAt`) replicate UmpParser's varint scheme
 *   exactly and never consume bytes, so an incomplete part stays buffered
 *   verbatim. Everything else — the single-thread dispatcher + runBlocking
 *   shape, the visionOS User-Agent + StreamerContext.client_info, the
 *   deliberate throw on ReloadPlayerResponse, the one attestation
 *   regeneration — is upstream verbatim.
 */
package com.litetube.app.sabr.parser

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.litetube.app.sabr.manifest.Representation
import com.litetube.app.sabr.manifest.SabrManifest
import com.google.protobuf.ByteString
import com.litetube.app.LiteTubeApp
import com.litetube.app.PoTokenGenerator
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
import org.brotli.dec.BrotliInputStream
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.zip.GZIPInputStream
import kotlin.math.max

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
 * An initialized format within a video stream.
 */
private data class InitializedFormat(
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
            acc.lastOrNull()!!.add(Pair(id, segment))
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
    private val ustreamerConfig: ByteString,
) {

    /** Po (Proof of Origin) Token. */
    private var poToken: ByteString? = null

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
    )

    init {
        // LiteTube's PoTokenGenerator returns the cached token as a String
        // ("" when there is none or it expired); upstream's PoTokenResult
        // carried the same raw string as streamingDataPoToken.
        PoTokenGenerator.getCachedWebClientPoToken()
            .takeIf { it.isNotEmpty() }
            ?.let {
                poToken = ByteString.copyFrom(it.toByteArray(Charsets.UTF_8))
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
     * Partial segments that are being processed.
     *
     * Segments are stored here temporarily until they are fully processed.
     */
    private val partialSegments = mutableMapOf<Int, Segment>()

    /** HTTP Client for requesting UMP data. */
    private val client: OkHttpClient = OkHttpClient.Builder()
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


    private val bandwidthEstimator = DefaultBandwidthMeter.getSingletonInstance(LiteTubeApp.instance)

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

    @OptIn(UnstableApi::class)
    fun selectFormat(representation: Representation) {
        if (videoFormat == representation || audioFormat == representation) {
            return
        }

        if (MimeTypes.isAudio(representation.format.containerMimeType)) {
            audioFormat = representation
        } else if (MimeTypes.isVideo(representation.format.containerMimeType)) {
            videoFormat = representation
        }
    }

    /**
     * Get the number of the last segment.
     *
     * Calling [getNextSegment] with [PlaybackRequest.segment] set to a value larger than the last
     * segment number will crash the client.
     */
    fun getEndSegmentNumber(formatId: FormatId): Long? = initializedFormats[formatId.itag]?.endSegmentNumber

    /**
     * Returns the segment specified in [playbackRequest].
     * Segments are usually of a length between 2 and 10 seconds.
     */
    fun getNextSegment(playbackRequest: PlaybackRequest): Segment? {
        if (fatalError != null) {
            throw Exception("SABR error: ${fatalError!!.type}")
        }
        val itag = playbackRequest.format.itag

        // the player should never request data past the end of the stream
        assert(
            playbackRequest.playerPosition < (initializedFormats[itag]?.duration ?: Long.MAX_VALUE)
        ) { "Requested segment for finished format" }

        Log.d(
            TAG,
            "getNextSegment: loading media data for $itag at position ${playbackRequest.playerPosition}"
        )

        // synchronize buffered segments with the actually buffered segments from the player
        initializedFormats[itag]?.bufferedSegments?.keys?.retainAll(playbackRequest.bufferedSegments)

        return runBlocking {
            // ensure that the data is only ever accessed by a single thread
            withContext(dispatcher) {
                var format = initializedFormats[itag]
                if (format == null || !format.hasSegment(playbackRequest.segment)) {
                    // remove segments that where downloaded, but never requested by the player
                    // (e.g. due to seeking), to avoid keeping them around forever and thus leaking memory
                    format?.downloadedSegments?.clear()

                    // fetch new data
                    media(playbackRequest)

                    // clear previous formats to prevent advertising stale data to the server/buffering them
                    // we only dio this after requesting new data, to avoid accidentally clearing to the currently selected format,
                    // e.g. killing the current buffer
                    initializedFormats.keys.retainAll { audioFormat?.sabrFormat?.itag == it || videoFormat?.sabrFormat?.itag == it }
                }
                format = format ?: initializedFormats[itag]
                return@withContext format?.getSegment(playbackRequest.segment)
            }
        }
    }


    /**
     * Extracts the raw media data from the stream.
     *
     * The data is returned as a pair of lists: (audio segments, video segments).
     */
    private suspend fun media(playbackRequest: PlaybackRequest) {
        // STREAMING READ (LiteTube change, see the file header): upstream
        // buffered the whole response with response.body.bytes() before
        // parsing. A 4K SABR batch is 50-150 MB; here the response is read
        // in 64 KiB chunks and each UMP part is processed as soon as it is
        // complete, so the pending buffer holds at most one incomplete part
        // plus one read chunk — never the whole batch.
        fetchStreamData(playbackRequest, audioFormat, videoFormat).use { stream ->
            var pending = ByteArray(0)
            val chunk = ByteArray(STREAM_READ_CHUNK_SIZE)

            while (true) {
                pending = drainCompleteParts(pending)

                val read = stream.read(chunk)
                if (read == -1) break
                if (read == 0) continue

                val grown = pending.copyOf(pending.size + read)
                chunk.copyInto(grown, pending.size, 0, read)
                pending = grown
            }

            pending = drainCompleteParts(pending)

            assert(pending.isEmpty()) { "Parser has left-over data" }
        }
    }

    /**
     * Parses and processes every complete UMP part in [pending], returning
     * the leftover bytes of the first incomplete part (empty when the buffer
     * ends exactly on a part boundary). A part is only parsed once its full
     * length is buffered, as computed by [partLengthAt] — an incomplete part
     * stays buffered verbatim.
     */
    private fun drainCompleteParts(pending: ByteArray): ByteArray {
        var buffer = pending
        while (true) {
            val partLength = partLengthAt(buffer, 0) ?: return buffer
            if (buffer.size < partLength) return buffer
            val part = UmpParser(buffer.copyOfRange(0, partLength)).readPart()
                ?: throw IllegalStateException("SabrClient: failed to parse a complete UMP part")
            processPart(part)
            buffer = buffer.copyOfRange(partLength, buffer.size)
        }
    }

    /**
     * Total length in bytes of the UMP part starting at [offset] in [bytes],
     * or null when the part's header (type/size varints) is not fully
     * buffered yet.
     *
     * @throws IllegalStateException if the part claims a length that cannot
     * be held (corrupt stream) instead of buffering forever.
     */
    private fun partLengthAt(bytes: ByteArray, offset: Int): Int? {
        // UMP part wire format: varint(part type) varint(data length) data.
        // The FIRST varint is the type, the SECOND varint's VALUE is the
        // data length — do not mix them up: using the type value as the
        // length desyncs the whole stream (the part is sliced at the wrong
        // boundary, following parts parse from mid-payload, and the segment
        // bytes fed to ExoPlayer are garbage -> code 3003
        // UnrecognizedInputFormatException on the phone, 8 Dec 2026).
        val (_, typeLen) = readVarintAt(bytes, offset) ?: return null
        val (size, sizeLen) = readVarintAt(bytes, offset + typeLen) ?: return null
        val total = typeLen.toLong() + sizeLen.toLong() + size.toLong()
        if (total > Int.MAX_VALUE) {
            throw IllegalStateException("SabrClient: UMP part too large: $total bytes")
        }
        return total.toInt()
    }

    /**
     * Reads a UMP varint starting at [offset] in [bytes] without consuming
     * anything: returns the value and the number of bytes it occupies, or
     * null when the varint is not fully buffered yet. The decoding is
     * identical to [UmpParser.readVarint] — keep the two in sync.
     */
    private fun readVarintAt(bytes: ByteArray, offset: Int): Pair<UInt, Int>? {
        if (offset >= bytes.size) return null
        val prefix = bytes[offset].toUByte()

        // decode the size from the first 5 bits
        // [0...4] bits corresponds to a size of 1...5 bytes
        val varintSize = minOf(prefix.inv().countLeadingZeroBits(), 4) + 1
        if (offset + varintSize > bytes.size) return null

        var shift = 0
        var result = 0u

        if (varintSize != 5) {
            shift = 8 - varintSize
            // compute mask of prefix
            val mask = (1u shl shift) - 1u
            result = result or (prefix.toUInt() and mask)
        }

        for (i in 1 until varintSize) {
            val byte = bytes[offset + i].toUInt()
            result = result or (byte shl shift)
            shift += 8
        }

        return result to varintSize
    }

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
            Log.i(TAG, "fetchStreamData: Waiting for ${backoff}ms before making a request")
            delay(backoff.toLong())
            backoffTime = null
        }

        val now = Instant.now().toEpochMilli()
        val xtags = audioFormat?.formatId()?.xtags?.let { Xtags(it) }

        val playerTimeMs = playbackRequest.segmentStartTimeMs
        val clientState = ClientAbrState.newBuilder()
            .setPlayerTimeMs(playerTimeMs)
            // only set for mobile clients
            .setMediaCapabilities(
                MediaCapabilities.newBuilder()
                    .setHdrModeBitmask(if (supportsHdr(LiteTubeApp.instance)) 3 else 0)
                    .addAllVideoFormatCapabilities(
                        VideoFormatCapability.VideoCodec.entries.map {
                            VideoFormatCapability.newBuilder()
                                .setVideoCodec(it.ordinal)
                                .setIs10BitSupported(true)
                                .setEfficient(true)
                                .build()
                        }
                    )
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
            .setBandwidthEstimate(bandwidthEstimator.bitrateEstimate)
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
                        StreamerContext.ClientInfo.newBuilder()
                            .setClientName(101)
                            .setClientVersion("1.02")
                            .setDeviceMake("Apple")
                            .setDeviceModel("RealityDevice14,1")
                            .setOsName("visionOS")
                            .setOsVersion("25.6.0.23O471")
                            .build()
                    )
                    .addAllSabrContexts(activeSabrContexts.mapNotNull { sabrContexts[it] })
                    .addAllUnsentSabrContexts(
                        sabrContexts.keys.filter { it !in activeSabrContexts })
                    .setPlaybackCookie(playbackCookie?.toByteString() ?: ByteString.empty())
                    .build()
            )
            .build()

        // ideally we would use HTTP3 here, like the official, however okhttp does not support it
        val request = Request.Builder()
            .url("$url&rn=${requestNumber++}")
            .post(
                playbackRequest.toByteArray()
                    .toRequestBody(CONTENT_TYPE.toMediaType())
            )
            .build()

        lastRequestMs = Instant.now().toEpochMilli()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            Log.e(TAG, "fetchStreamData: Failed to fetch data (${response.code})")
            // The body is streamed, not consumed here: close the response
            // so the connection is released instead of leaking.
            response.close()
            throw Exception("HTTP request failed: ${response.code}")
        }

        return response.body?.byteStream()
            ?: run {
                response.close()
                throw Exception("Empty SABR response body")
            }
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

                val format = initializedFormats[header.formatId.itag]!!

                if (format.downloadedSegments.containsKey(sequenceNumber)) {
                    Log.w(TAG, "processPart: Segment $sequenceNumber is already downloaded. Ignoring.")
                    return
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
                val headerId = parser.readVarint()?.toInt()!!

                // repeated segment are skipped, when their header is found and their not added
                // to the partial segment queue
                val segment = partialSegments[headerId] ?: return
                // (v1.14.2) No per-part decompression here: a gzip/brotli
                // stream spans the whole segment, so it is decompressed
                // once, at MEDIA_END, after the length check — see
                // maybeDecompressSegment. (Upstream's TODO above this
                // line is the same gap, unhandled there.)
                segment.data.add(parser.data())
            }

            UMPPartId.MEDIA_END -> {
                val parser = UmpParser(part.data)
                val headerId = parser.readVarint()?.toInt()!!
                val segment = partialSegments.remove(headerId) ?: return
                Log.v(TAG, "processPart: Dequeuing partial segment $headerId")

                val segmentLength = segment.length()
                if (segmentLength != segment.header.contentLength.toInt()) {
                    Log.w(
                        TAG,
                        "processPart: Content length mismatch for segment $headerId: expected ${segment.header.contentLength}, got $segmentLength"
                    )
                    throw Exception("Content length mismatch")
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

                val format = initializedFormats[segment.header.itag]!!
                format.downloadedSegments[segment.sequenceNumber] = segment

                if (segment.header.isInitSeg) {
                    format.initSegment = segment
                }
            }

            UMPPartId.NEXT_REQUEST_POLICY -> {
                val policy = NextRequestPolicy.parseFrom(part.data)
                backoffTime = policy.backoffTimeMs
                playbackCookie = policy.playbackCookie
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
            }

            UMPPartId.SABR_REDIRECT -> {
                val redirect = SabrRedirect.parseFrom(part.data)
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
                // this is called if the streams are expired or a new configuration feature needs to be set
                // in either case, we purposefully crash the player here, as the first one is a rare edge-case
                // and the second one cannot be handled
                throw Exception("Server requested player reload")
            }

            UMPPartId.STREAM_PROTECTION_STATUS -> {
                val status = StreamProtectionStatus.parseFrom(part.data)
                // https://github.com/coletdjnz/yt-dlp-dev/blob/5c0c2963396009a92101bc6e038b61844368409d/yt_dlp/extractor/youtube/_streaming/sabr/part.py
                when (status.status) {
                    1 -> Log.i(TAG, "processPart: [StreamProtectionStatus] OK")
                    2 -> {
                        Log.i(TAG, "processPart: [StreamProtectionStatus] Attestation pending.")
                        // try to regenerate the poToken for the next request
                        poToken = generatePoToken()
                    }
                    // we assume that we got an attestation pending warning before and already tried to regenerate the token,
                    // but it's not accepted, so we bail
                    3 -> throw Exception("Attestation required")
                    else -> Log.e(TAG, "processPart: Unknown StreamProtectionStatus (${status.status})")
                }
            }

            UMPPartId.SABR_ERROR -> {
                val error = SabrError.parseFrom(part.data)
                Log.e(TAG, "processPart: Received SABR error: ${error.type} (${error.code})")
                fatalError = error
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
     */
    private fun maybeDecompressSegment(segment: Segment): ByteArray? {
        val algorithm = segment.header.compressionAlgorithm
        if (algorithm == CompressionType.UNKNOWN) return null
        val compressed = segment.data.fold(ByteArrayOutputStream()) { out, bytes ->
            out.write(bytes)
            out
        }.toByteArray()
        val decompressed = when (algorithm) {
            CompressionType.GZIP -> gunzip(compressed)
            CompressionType.BROTLI -> brotli(compressed)
            else -> throw Exception("Unsupported SABR media compression: $algorithm")
        }
        Log.i(TAG, "maybeDecompress: itag=${segment.header.itag} seq=${segment.sequenceNumber} init=${segment.header.isInitSeg} algorithm=$algorithm compressed=${compressed.size} -> decompressed=${decompressed.size}")
        return decompressed
    }

    private fun gunzip(bytes: ByteArray): ByteArray {
        try {
            val output = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
            }
            return output.toByteArray()
        } catch (e: IOException) {
            throw Exception("Could not decompress gzip SABR media segment", e)
        }
    }

    private fun brotli(bytes: ByteArray): ByteArray {
        try {
            val output = ByteArrayOutputStream()
            BrotliInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
            }
            return output.toByteArray()
        } catch (e: IOException) {
            throw Exception("Could not decompress brotli SABR media segment", e)
        }
    }

    /**
     * Generates new poToken using the set generator.
     *
     * NOTE: This should use the same client used for the requests made for the server
     */
    fun generatePoToken() : ByteString? {
        // LiteTube's PoTokenGenerator returns the raw token String ("" when
        // minting failed); upstream's PoTokenResult.streamingDataPoToken was
        // the same raw string, wrapped with toByteArray() there too.
        val token = PoTokenGenerator.getWebClientPoToken(videoId)
        if (token.isEmpty()) return null
        return ByteString.copyFrom(token.toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val TAG = "SabrStream"
        private const val CONTENT_TYPE = "application/x-protobuf"
        private const val ENCODING = "identity"
        private const val ACCEPT = "application/vnd.yt-ump"
        private const val USER_AGENT = "com.google.visionos.youtube/1.02(RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; GB)";

        // LiteTube has no ShareDialog.YOUTUBE_FRONTEND_URL constant; the
        // value is the same string upstream uses for Origin/Referer.
        private const val YOUTUBE_FRONTEND_URL = "https://www.youtube.com"

        // Read chunk for the streaming UMP parse in media(): large enough
        // to hold several small parts per read, small enough to stay cheap.
        private const val STREAM_READ_CHUNK_SIZE = 64 * 1024
    }
}