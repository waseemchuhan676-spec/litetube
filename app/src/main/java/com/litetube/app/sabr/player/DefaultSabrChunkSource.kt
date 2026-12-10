/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.DefaultSabrChunkSource — package
 * renamed to com.litetube.app.sabr.player. See the README in
 * com.litetube.app.sabr for the full attribution note.
 *
 * LiteTube adaptation (one line): upstream's RepresentationHolder duration
 * is `representation.stream.durationMs` (LibreTube's PipedStream), which
 * LiteTube's Stage 1 Representation does not have. It now reads the fork
 * format's `approxDurationMs`, falling back to the manifest duration when
 * the itag carries no usable duration — same fallback position as upstream.
 * The `segmentNum + 1` offset and the one-selection quality delay are kept
 * exactly as upstream (see the comments in getNextChunk); do not "fix" them.
 *
 * (v1.14.3 Stage III) Hardening: init watchdog (item 42 — two init
 * loads without a segment index, or 15 s without one, is a fatal
 * distinct error surfaced via maybeThrowError; a zero-segment index
 * after a successful init load is an error, not end-of-stream),
 * period-duration reconciliation after the init chunk (item 36), and
 * the SabrClient session fatal error wired through maybeThrowError
 * (item 45 — this class's own fatalError was never assigned).
 */
package com.litetube.app.sabr.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.C.TrackType
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.chunk.BaseMediaChunkIterator
import androidx.media3.exoplayer.source.chunk.BundledChunkExtractor
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.source.chunk.ChunkExtractor
import androidx.media3.exoplayer.source.chunk.ChunkHolder
import androidx.media3.exoplayer.source.chunk.ContainerMediaChunk
import androidx.media3.exoplayer.source.chunk.InitializationChunk
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.FallbackOptions
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.extractor.ChunkIndex
import com.litetube.app.sabr.manifest.Representation
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.PlaybackRequest
import com.litetube.app.sabr.parser.SabrClient
import com.litetube.app.sabr.parser.SabrProbe
import java.time.Instant
import kotlin.math.abs

/** A default [SabrChunkSource] implementation.  */
@UnstableApi
class DefaultSabrChunkSource(
    chunkExtractorFactory: ChunkExtractor.Factory,
    private val manifest: SabrManifest,
    private val sabrClient: SabrClient,
    private val adaptationSetIndices: IntArray,
    private var trackSelection: ExoTrackSelection,
    private val trackType: @TrackType Int,
    private val dataSource: DataSource,
    private val playerId: PlayerId,
) : SabrChunkSource {

    /** [SabrChunkSource.Factory] for [DefaultSabrChunkSource] instances.  */
    class Factory(
        private val dataSourceFactory: DataSource.Factory,
    ) : SabrChunkSource.Factory {
        private val chunkExtractorFactory = BundledChunkExtractor.Factory()

        override fun createSabrChunkSource(
            manifest: SabrManifest,
            sabrClient: SabrClient,
            adaptationSetIndices: IntArray,
            trackSelection: ExoTrackSelection,
            trackType: @TrackType Int,
            elapsedRealtimeOffsetMs: Long,
            transferListener: TransferListener?,
            playerId: PlayerId,
            cmcdConfiguration: CmcdConfiguration?,
        ): SabrChunkSource {
            val dataSource = dataSourceFactory.createDataSource()
            transferListener?.let { dataSource.addTransferListener(it) }
            return DefaultSabrChunkSource(
                chunkExtractorFactory,
                manifest,
                sabrClient,
                adaptationSetIndices,
                trackSelection,
                trackType,
                dataSource,
                playerId,
            )
        }

        /**
         * {@inheritDoc}
         *
         *
         * This implementation delegates determining of the output format to the [ ] passed to the constructor of this class.
         */
        override fun getOutputTextFormat(sourceFormat: Format): Format {
            return chunkExtractorFactory.getOutputTextFormat(sourceFormat)
        }
    }

    private val representationHolders: MutableList<RepresentationHolder>

    private var fatalError: Exception? = null
    private var missingLastSegment = false

    companion object {
        private const val TAG = "DefaultSabrChunkSource"

        /**
         * (v1.14.3 Stage III, item 42) Init-chunk loads that complete
         * without producing a segment index before the stream is
         * declared dead.
         */
        private const val MAX_INIT_LOADS_WITHOUT_INDEX = 2

        /**
         * (item 42) …or this long without an index, whichever comes
         * first. The clock starts at the first init-chunk request.
         */
        private const val MAX_INIT_WAIT_MS = 15_000L
    }

    /**
     * @param chunkExtractorFactory Creates [ChunkExtractor] instances to use for extracting
     * chunks.
     * @param manifest The initial manifest.
     * @param adaptationSetIndices The indices of the adaptation sets in the period.
     * @param trackSelection The track selection.
     * @param trackType The [type][C.TrackType] of the tracks in the selection.
     * @param dataSource A [DataSource] suitable for loading the media data.
     * @param playerId The [PlayerId] of the player using this chunk source.
     */
    init {
        val representations =
            adaptationSetIndices.flatMap { manifest.adaptationSets[it].representations }
                .filterNotNull().toList()
        representationHolders = (0..<trackSelection.length()).map {
            val representation = representations[trackSelection.getIndexInTrackGroup(it)]
            RepresentationHolder(
                Util.msToUs(
                    representation.sabrFormat.approxDurationMs.takeIf { it > 0 }
                        ?: manifest.durationMs
                ),
                representation,
                chunkExtractorFactory.createProgressiveMediaExtractor(
                    trackType,
                    representation.format,
                    false,
                    emptyList(),
                    null,
                    playerId
                ),
            )
        }.toMutableList()
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long {
        // inform the server when we last sought to a new position
        sabrClient.lastSeekMs = Instant.now().toEpochMilli()

        // Segments are aligned across representations, so any segment index will do.
        for (representationHolder in representationHolders) {
            if (representationHolder.chunkIndex != null) {
                val segmentCount = representationHolder.segmentCount
                if (segmentCount == 0L) {
                    continue
                }
                val segmentNum = representationHolder.getSegmentNum(positionUs)
                val firstSyncUs = representationHolder.getSegmentStartTimeUs(segmentNum)
                val secondSyncUs = if (firstSyncUs < positionUs && (segmentNum < segmentCount - 1))
                        representationHolder.getSegmentStartTimeUs(segmentNum + 1)
                    else firstSyncUs
                return seekParameters.resolveSeekPositionUs(positionUs, firstSyncUs, secondSyncUs)
            }
        }
        // We don't have a segment index to adjust the seek position with yet.
        return positionUs
    }

    override fun updateTrackSelection(trackSelection: ExoTrackSelection?) {
        this.trackSelection = trackSelection!!
    }

    override fun maybeThrowError() {
        fatalError?.let { throw it }
        // (v1.14.3 Stage III, item 45) This class's own fatalError is
        // only ever set by the init watchdog / empty-index paths
        // below — a SABR_ERROR part kills the session in SabrClient
        // instead. Surface that here too, so a dead session throws
        // even when no segment fetch is in flight to hit
        // getNextSegment's identical check.
        sabrClient.getFatalError()?.let { throw Exception("SABR error: ${it.type}") }
    }

    override fun getPreferredQueueSize(
        playbackPositionUs: Long,
        queue: MutableList<out MediaChunk>,
    ): Int {
        if (fatalError != null || trackSelection.length() < 2) {
            return queue.size
        }
        return trackSelection.evaluateQueueSize(playbackPositionUs, queue)
    }

    override fun shouldCancelLoad(
        playbackPositionUs: Long, loadingChunk: Chunk, queue: MutableList<out MediaChunk>,
    ): Boolean {
        if (fatalError != null) {
            return false
        }
        return trackSelection.shouldCancelChunkLoad(playbackPositionUs, loadingChunk, queue)
    }

    override fun getNextChunk(
        loadingInfo: LoadingInfo,
        loadPositionUs: Long,
        queue: List<MediaChunk>,
        out: ChunkHolder,
    ) {
        // (v1.15.11) Diagnostics: chunk loading started at all —
        // recorded BEFORE the fatalError early-return, so a failure
        // that never reaches selectFormat is visible in the
        // diagnostics instead of an empty probe.
        SabrProbe.recordChunkSourceCalled()
        if (fatalError != null) {
            return
        }

        val playbackPositionUs = loadingInfo.playbackPositionUs
        val bufferedDurationUs = loadPositionUs - playbackPositionUs

        val previousChunk = queue.lastOrNull()

        val chunkIterators = representationHolders.map {
            if (it.chunkIndex == null) MediaChunkIterator.EMPTY
            else {
                val lastAvailableSegmentNum= it.getLastAvailableSegmentNum()

                val segmentNum = previousChunk?.nextChunkIndex ?: Util.constrainValue(
                    it.getSegmentNum(loadPositionUs),
                    0,
                    lastAvailableSegmentNum
                )

                RepresentationSegmentIterator(
                    it, segmentNum, lastAvailableSegmentNum
                )
            }
        }.toTypedArray()

        // adaptive track selection may change the selected for when called `updateSelectedTrack`.
        // this can lead to playback errors, if only one stream changes (e.g. video, but audio continues to be loaded).
        // We artificially delay this by only changing the format on the next selection,
        // ensuring there is some data already buffered (from the current data request).
        //FIXME: there is probably a better way
        val representationHolder = representationHolders[trackSelection.selectedIndex]
        sabrClient.selectFormat(representationHolder.representation)
        trackSelection.updateSelectedTrack(
            playbackPositionUs,
            bufferedDurationUs,
            C.TIME_UNSET,
            queue,
            chunkIterators,
        )

        if (representationHolder.chunkExtractor != null) {
                if (representationHolder.chunkIndex == null) {
                // when we request a new format, it should start with an initialization chunk
                // (v1.14.3 Stage III, item 42) Start the init-watchdog
                // clock on the first init-chunk request for this holder.
                if (representationHolder.firstInitRequestMs == 0L) {
                    representationHolder.firstInitRequestMs = SystemClock.elapsedRealtime()
                }
                val dataSpec = DataSpec.Builder()
                    // must be non-null, but is unused
                    .setUri(manifest.serverAbrStreamingUri)
                    .setCustomData(
                        PlaybackRequest.initRequest(
                            representationHolder.representation.formatId(),
                            Util.usToMs(playbackPositionUs),
                            loadingInfo.playbackSpeed,
                        )
                    )
                    .build()

                out.chunk = InitializationChunk(
                    dataSource,
                    dataSpec,
                    trackSelection.selectedFormat,
                    trackSelection.selectionReason,
                    trackSelection.selectionData,
                    representationHolder.chunkExtractor
                )
                return
            }
        }

        if (representationHolder.segmentCount == 0L) {
            // (v1.14.3 Stage III, item 42) The init chunk loaded
            // successfully and produced a segment index with zero
            // segments. That is a broken stream, not the end of one:
            // fail loudly so maybeThrowError surfaces it instead of
            // ending playback as if the video were over.
            fatalError = Exception(
                "SABR init segment produced an empty segment index: " +
                    "itag=${representationHolder.representation.sabrFormat.itag}"
            )
            Log.e(TAG, "getNextChunk: $fatalError")
            return
        }

        val lastAvailableSegmentNum = representationHolder.getLastAvailableSegmentNum()
        val segmentNum = previousChunk?.nextChunkIndex ?: Util.constrainValue(
            representationHolder.getSegmentNum(loadPositionUs),
            0,
            lastAvailableSegmentNum
        )

        if (segmentNum > lastAvailableSegmentNum
            || (missingLastSegment && segmentNum >= lastAvailableSegmentNum)) {
          // The segment is beyond the end of the period.
          out.endOfStream = true;
          return;
        }

        if (representationHolder.getSegmentStartTimeUs(segmentNum) >= representationHolder.periodDurationUs) {
          // The period duration clips the period to a position before the segment.
          out.endOfStream = true;
          return;
        }

        val seekTimeUs = if (queue.isEmpty()) loadPositionUs else C.TIME_UNSET
        val startTimeUs = representationHolder.getSegmentStartTimeUs(segmentNum)


        // use the queue to build the buffered segments
        // each queue media chunk corresponds to 1 segment
        val bufferedSegments = queue.mapNotNull { (it.dataSpec.customData as PlaybackRequest?)?.segment }
        val dataSpec = DataSpec.Builder()
            // must be non-null, but is unused
            .setUri(manifest.serverAbrStreamingUri)
            .setCustomData(PlaybackRequest(
                representationHolder.representation.formatId(),
                Util.usToMs(playbackPositionUs),
                loadingInfo.playbackSpeed,
                // the chunk index doesn't count the index segment as segment 0
                segmentNum + 1,
                Util.usToMs(startTimeUs),
                bufferedSegments,
            ))
            .build()

        out.chunk = ContainerMediaChunk(
            dataSource,
            dataSpec,
            trackSelection.selectedFormat,
            trackSelection.selectionReason,
            trackSelection.selectionData,
            startTimeUs,
            representationHolder.getSegmentEndTimeUs(segmentNum),
            seekTimeUs,
            representationHolder.periodDurationUs,
            segmentNum,
            1,
            0,
            representationHolder.chunkExtractor!!
        )
    }

    override fun onChunkLoadCompleted(chunk: Chunk) {
        if (chunk is InitializationChunk) {
            val trackIndex = trackSelection.indexOf(chunk.trackFormat)
            val representationHolder = representationHolders[trackIndex]
            // The null check avoids overwriting an index obtained from the manifest with one obtained
            // from the stream. If the manifest defines an index then the stream shouldn't, but in cases
            // where it does we should ignore it.
            if (representationHolder.chunkIndex == null) {
                representationHolder.chunkExtractor?.chunkIndex?.let {
                    representationHolders[trackIndex].chunkIndex = it
                }
            }
            if (representationHolder.chunkIndex == null) {
                // (v1.14.3 Stage III, item 42) Init watchdog: this init
                // load completed but the extractor still produced no
                // segment index — the init bytes were unparseable (or
                // the wrong bytes entirely). One such load can be a
                // fluke; two in a row, or 15 s without an index, is a
                // dead stream: fail loudly instead of re-requesting
                // the init chunk forever.
                representationHolder.consecutiveInitLoadsWithoutIndex++
                val elapsedMs = if (representationHolder.firstInitRequestMs == 0L) 0L
                else SystemClock.elapsedRealtime() - representationHolder.firstInitRequestMs
                if (representationHolder.consecutiveInitLoadsWithoutIndex >= MAX_INIT_LOADS_WITHOUT_INDEX ||
                    elapsedMs > MAX_INIT_WAIT_MS
                ) {
                    val itag = representationHolder.representation.sabrFormat.itag
                    val initInfo = sabrClient.describeInitSegment(itag)
                        ?: "no init segment received"
                    fatalError = Exception(
                        "SABR init segment has no segment index: itag=$itag $initInfo " +
                            "(init loads without index=" +
                            "${representationHolder.consecutiveInitLoadsWithoutIndex}, " +
                            "${elapsedMs}ms since first init request)"
                    )
                    Log.e(TAG, "onChunkLoadCompleted: $fatalError")
                }
            } else {
                representationHolder.consecutiveInitLoadsWithoutIndex = 0
                representationHolder.firstInitRequestMs = 0L
                // (item 36) The init chunk completed and the index is
                // in: reconcile the period duration against the init
                // metadata and the index before any media chunk is
                // requested.
                reconcilePeriodDuration(representationHolder)
            }
        }
    }

    /**
     * (v1.14.3 Stage III, item 36) After the init chunk completes, the
     * period duration is the max of the three sources that know it:
     * the format's approx duration (or manifest duration) the holder
     * was built with, the FORMAT_INITIALIZATION_METADATA endTimeMs,
     * and the segment index's own total duration. A disagreement
     * larger than one segment — or an unknown/invalid current value —
     * is logged; the holder takes the max either way, so a manifest
     * with an unknown (TIME_UNSET) duration still gets a real period
     * length before the first media chunk is requested.
     */
    private fun reconcilePeriodDuration(holder: RepresentationHolder) {
        val chunkIndex = holder.chunkIndex ?: return
        if (chunkIndex.length == 0) return
        val chunkIndexTotalUs = chunkIndex.durationsUs.sum()
        val metadataUs = sabrClient.getMetadataDurationMs(holder.representation.sabrFormat.itag)
            ?.takeIf { it > 0 }
            ?.let { Util.msToUs(it) }
        val candidates = listOfNotNull(
            holder.periodDurationUs.takeIf { it > 0 && it != C.TIME_UNSET },
            metadataUs,
            chunkIndexTotalUs.takeIf { it > 0 }
        )
        if (candidates.isEmpty()) return
        val reconciledUs = candidates.max()
        val avgSegmentUs = chunkIndexTotalUs / chunkIndex.length
        val currentUs = holder.periodDurationUs
        // (TIME_UNSET is Long.MIN_VALUE: never subtract it — the
        // short-circuit below keeps the difference uncomputed.)
        val disagrees = currentUs == C.TIME_UNSET || currentUs <= 0 ||
            abs(reconciledUs - currentUs) > avgSegmentUs
        if (disagrees) {
            Log.w(
                TAG,
                "reconcilePeriodDuration: itag=${holder.representation.sabrFormat.itag} " +
                    "periodDurationUs ${currentUs}us -> ${reconciledUs}us " +
                    "(approx/manifest=${currentUs}us metadata=${metadataUs}us " +
                    "chunkIndex=${chunkIndexTotalUs}us avgSegment=${avgSegmentUs}us)"
            )
        }
        holder.periodDurationUs = reconciledUs
    }

    override fun onChunkLoadError(
        chunk: Chunk,
        cancelable: Boolean,
        loadErrorInfo: LoadErrorInfo,
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): Boolean {
        if (!cancelable) {
            return false
        }
        // Workaround for missing segment at the end of the period
        if (chunk is MediaChunk
            && loadErrorInfo.exception is InvalidResponseCodeException
            && (loadErrorInfo.exception as InvalidResponseCodeException).responseCode == 404
        ) {
            val representationHolder =
                representationHolders[trackSelection.indexOf(chunk.trackFormat)]
            val segmentCount = representationHolder.segmentCount
            if (segmentCount != 0L) {
                val lastAvailableSegmentNum = segmentCount - 1
                if (chunk.nextChunkIndex > lastAvailableSegmentNum) {
                    // (v1.14.3 Stage V, item 58a) A 404 for a chunk
                    // past the last indexed segment is the player
                    // asking for data that does not exist — the end
                    // of the stream, not a failure. Log it in the
                    // Area 5 audit's format so logcat shows the
                    // chunk the player wanted vs the last one there is.
                    Log.i(
                        TAG,
                        "onChunkLoadError: 404 past end (chunkIndex=${chunk.nextChunkIndex} lastSegment=$lastAvailableSegmentNum), treating as end-of-stream"
                    )
                    missingLastSegment = true
                    return true
                }
            }
        }

        val fallbackOptions = createFallbackOptions(trackSelection)
        if (!fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK)
            && !fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION)
        ) {
            return false
        }
        val fallbackSelection =
            loadErrorHandlingPolicy.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
        if (fallbackSelection == null || !fallbackOptions.isFallbackAvailable(fallbackSelection.type)) {
            // Policy indicated to not use any fallback or a fallback type that is not available.
            return false
        }

        var cancelLoad = false
        // (v1.14.3 Stage V, item 58a) A fallback actually ran: log
        // which kind, and what failed, in the Area 5 audit's format.
        // (The exception class only — never a URL or a token.)
        val fallbackType = when (fallbackSelection.type) {
            LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK -> "TRACK"
            LoadErrorHandlingPolicy.FALLBACK_TYPE_LOCATION -> "LOCATION"
            else -> "UNKNOWN(${fallbackSelection.type})"
        }
        Log.w(
            TAG,
            "onChunkLoadError: fallback $fallbackType for ${loadErrorInfo.exception.javaClass.simpleName}"
        )
        if (fallbackSelection.type == LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK) {
            cancelLoad =
                trackSelection.excludeTrack(
                    trackSelection.indexOf(chunk.trackFormat), fallbackSelection.exclusionDurationMs
                )
        }
        return cancelLoad
    }

    override fun release() {
        for (representationHolder in representationHolders) {
            representationHolder.chunkExtractor?.release()
        }
    }

    private fun createFallbackOptions(trackSelection: ExoTrackSelection): FallbackOptions {
        val nowMs = SystemClock.elapsedRealtime()
        val numberOfTracks = trackSelection.length()
        var numberOfExcludedTracks = 0
        for (i in 0..<numberOfTracks) {
            if (trackSelection.isTrackExcluded(i, nowMs)) {
                numberOfExcludedTracks++
            }
        }
        return FallbackOptions(
            0,
            0,
            numberOfTracks,
            numberOfExcludedTracks
        )
    }

    /** [MediaChunkIterator] wrapping a [RepresentationHolder].  */
    class RepresentationSegmentIterator
    /**
     * Creates iterator.
     *
     * @param representationHolder The [RepresentationHolder] to wrap.
     * @param firstAvailableSegmentNum The number of the first available segment.
     * @param lastAvailableSegmentNum The number of the last available segment.
     */(
        private val representationHolder: RepresentationHolder,
        firstAvailableSegmentNum: Long,
        lastAvailableSegmentNum: Long,
    ) : BaseMediaChunkIterator(firstAvailableSegmentNum, lastAvailableSegmentNum) {
        override fun getDataSpec(): DataSpec {
            checkInBounds()
            val dataSpec = DataSpec.Builder()
                // must be non-null, but is unused
                .setUri("sabr://unused")
                .build()
            return dataSpec
        }

        override fun getChunkStartTimeUs(): Long {
            checkInBounds()
            return representationHolder.getSegmentStartTimeUs(currentIndex)
        }

        override fun getChunkEndTimeUs(): Long {
            checkInBounds()
            return representationHolder.getSegmentEndTimeUs(currentIndex)
        }
    }

    /** Holds information about a snapshot of a single [Representation].  */
    data class RepresentationHolder(
        // var (v1.14.3 Stage III, item 36): the period duration is
        // reconciled against the init metadata and the segment index
        // after the init chunk completes (see reconcilePeriodDuration).
        var periodDurationUs: Long,
        val representation: Representation,
        val chunkExtractor: ChunkExtractor?,
    ) {
        var chunkIndex: ChunkIndex? = null

        /**
         * (v1.14.3 Stage III, item 42) Consecutive init-chunk loads
         * that completed without producing a segment index; reset to
         * 0 as soon as an init load does produce one.
         */
        var consecutiveInitLoadsWithoutIndex: Int = 0

        /**
         * (item 42) Elapsed-realtime ms of the first init-chunk
         * request for this holder; 0 until the first one, reset to 0
         * when an init load produces an index.
         */
        var firstInitRequestMs: Long = 0L

        val segmentCount: Long
            get() = chunkIndex?.length?.toLong() ?: 0

        fun getSegmentStartTimeUs(segmentNum: Long): Long = chunkIndex!!.timesUs[segmentNum.toInt()]

        fun getSegmentEndTimeUs(segmentNum: Long): Long =
            (getSegmentStartTimeUs(segmentNum) + chunkIndex!!.durationsUs[segmentNum.toInt()])

        fun getSegmentNum(positionUs: Long): Long =
            chunkIndex!!.getChunkIndex(positionUs).toLong()

        fun getLastAvailableSegmentNum(): Long = chunkIndex!!.length.toLong() - 1
    }
}
