/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.SabrMediaPeriod — package renamed to
 * com.litetube.app.sabr.player. See the README in com.litetube.app.sabr for
 * the full attribution note.
 *
 * Media3 1.3.1 adaptations (LibreTube targets 1.9.2; the reference study's
 * "exactly one change" claim was WRONG — direct javap of the official 1.3.1
 * AARs shows three incompatibilities, all fixed here):
 * 1. buildSampleStream: the 1.3.1 ChunkSampleStream constructor takes 12
 *    params; upstream's call passes 13, adding trailing
 *    (canReportInitialDiscontinuity, null). The last two args are dropped.
 * 2. readDiscontinuity: ChunkSampleStream.consumeInitialDiscontinuity() does
 *    NOT exist in 1.3.1 (the whole initial-discontinuity mechanism was added
 *    in Media3 1.4.0) — no class in the 1.3.1 AARs contains that method. The
 *    period therefore always returns C.TIME_UNSET, as 1.3.1's own DASH period
 *    does. The canReportInitialDiscontinuity / initialStartTimeUs bookkeeping
 *    in selectTracks is kept so a future Media3 bump restores upstream
 *    behaviour by re-adding the consume check.
 * 3. reevaluateBuffer: ChunkSampleStream.discardUpstreamSamplesForClippedDuration()
 *    does NOT exist in 1.3.1 either (same story — absent from the 1.3.1
 *    AARs). The call is dropped; the composite loader's reevaluateBuffer
 *    still propagates to the streams, and the period still ends via the
 *    chunk source's endOfStream + the timeline duration. Samples slightly
 *    past the manifest duration may stay buffered a little longer.
 * Everything else is upstream verbatim.
 *
 * Also fixed vs upstream: getGroupedAdaptationSetIndices's KDoc was copy-
 * pasted DASH documentation (http://Sabrif.org trick-mode properties,
 * urn:mpeg:Sabr:adaptation-set-switching:2016) — wrong for SABR. The code
 * (every adaptation set is its own group) is unchanged; the comment now says
 * what it actually does.
 */
package com.litetube.app.sabr.player

import android.util.Pair
import androidx.media3.common.C
import androidx.media3.common.C.TrackType
import androidx.media3.common.Format
import androidx.media3.common.StreamKey
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.source.CompositeSequenceableLoaderFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSourceEventListener
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SequenceableLoader
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.chunk.ChunkSampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.litetube.app.sabr.manifest.AdaptationSet
import com.litetube.app.sabr.manifest.Representation
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.SabrClient
import java.time.Instant
import java.util.Arrays

/** A Sabr [MediaPeriod].  */
@UnstableApi
class SabrMediaPeriod(
    private val manifest: SabrManifest,
    private val sabrClient: SabrClient,
    private val periodIndex: Int,
    private val chunkSourceFactory: SabrChunkSource.Factory,
    private val transferListener: TransferListener?,
    private val cmcdConfiguration: CmcdConfiguration?,
    private val drmSessionManager: DrmSessionManager,
    private val drmEventDispatcher: DrmSessionEventListener.EventDispatcher,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val mediaSourceEventDispatcher: MediaSourceEventListener.EventDispatcher,
    private val elapsedRealtimeOffsetMs: Long,
    private val allocator: Allocator,
    private val compositeSequenceableLoaderFactory: CompositeSequenceableLoaderFactory,
    private val playerId: PlayerId
) : MediaPeriod, SequenceableLoader.Callback<ChunkSampleStream<SabrChunkSource>> {
    private val trackGroups: TrackGroupArray
    private val trackGroupInfos: Array<TrackGroupInfo>

    private var callback: MediaPeriod.Callback? = null
    private var sampleStreams: Array<ChunkSampleStream<SabrChunkSource?>> = emptyArray()
    private var compositeSequenceableLoader: SequenceableLoader = compositeSequenceableLoaderFactory.empty()
    private var canReportInitialDiscontinuity = true
    private var initialStartTimeUs: Long = 0

    init {
        val result = buildTrackGroups(
            drmSessionManager,
            chunkSourceFactory,
            manifest.adaptationSets
        )
        trackGroups = result.first
        trackGroupInfos = result.second as Array<TrackGroupInfo>
    }

    fun release() {
        sampleStreams.forEach { it.release(null) }
        callback = null
    }

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        callback.onPrepared(this)
    }

    override fun maybeThrowPrepareError() {}

    override fun getTrackGroups(): TrackGroupArray = trackGroups

    override fun getStreamKeys(trackSelections: MutableList<ExoTrackSelection>): List<StreamKey> {
        val manifestAdaptationSets = manifest.adaptationSets
        val streamKeys = mutableListOf<StreamKey>()
        for (trackSelection in trackSelections) {
            val trackGroupIndex = trackGroups.indexOf(trackSelection.trackGroup)
            val trackGroupInfo = trackGroupInfos[trackGroupIndex]
            val adaptationSetIndices = trackGroupInfo.adaptationSetIndices
            val trackIndices = IntArray(trackSelection.length())
            for (i in 0..<trackSelection.length()) {
                trackIndices[i] = trackSelection.getIndexInTrackGroup(i)
            }
            Arrays.sort(trackIndices)

            var currentAdaptationSetIndex = 0
            var totalTracksInPreviousAdaptationSets = 0
            var tracksInCurrentAdaptationSet =
                manifestAdaptationSets[adaptationSetIndices[0]].representations.size
            for (trackIndex in trackIndices) {
                while (trackIndex >= totalTracksInPreviousAdaptationSets + tracksInCurrentAdaptationSet) {
                    currentAdaptationSetIndex++
                    totalTracksInPreviousAdaptationSets += tracksInCurrentAdaptationSet
                    tracksInCurrentAdaptationSet =
                        manifestAdaptationSets[adaptationSetIndices[currentAdaptationSetIndex]].representations
                            .size
                }
                streamKeys.add(
                    StreamKey(
                        periodIndex,
                        adaptationSetIndices[currentAdaptationSetIndex],
                        trackIndex - totalTracksInPreviousAdaptationSets
                    )
                )
            }
        }
        return streamKeys
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long
    ): Long {
        val streamIndexToTrackGroupIndex = getStreamIndexToTrackGroupIndex(selections)
        releaseDisabledStreams(selections, mayRetainStreamFlags, streams)
        selectNewStreams(
            selections, streams, streamResetFlags, positionUs, streamIndexToTrackGroupIndex
        )

        // inform the server about when we changed the format
        val now = Instant.now().toEpochMilli()
        sabrClient.lastManualFormatSelectionMs = now
        sabrClient.lastActionMs = now

        val sampleStreamList: MutableList<ChunkSampleStream<SabrChunkSource?>> = mutableListOf();
        for (sampleStream in streams) {
            if (sampleStream is ChunkSampleStream<*>) {
                val stream =
                    sampleStream as ChunkSampleStream<SabrChunkSource?>
                sampleStreamList.add(stream)
            }
        }
        sampleStreams = sampleStreamList.toTypedArray()

        compositeSequenceableLoader =
            compositeSequenceableLoaderFactory.create(
                sampleStreams.toList(),
                sampleStreamList.map { listOf(it.primaryTrackType) })

        if (canReportInitialDiscontinuity) {
            canReportInitialDiscontinuity = false
            initialStartTimeUs = positionUs
        }
        return positionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        sampleStreams.map { it.discardBuffer(positionUs, toKeyframe) }
    }

    override fun reevaluateBuffer(positionUs: Long) {
        // Media3 1.3.1 adaptation: upstream also called
        // ChunkSampleStream.discardUpstreamSamplesForClippedDuration() here
        // to trim samples past the manifest duration. That method does not
        // exist in 1.3.1 (added later, alongside the initial-discontinuity
        // API) — see the file header. The composite loader's reevaluateBuffer
        // still propagates to the streams, and the period ends via the chunk
        // source's endOfStream + the timeline duration.
        compositeSequenceableLoader.reevaluateBuffer(positionUs)
    }

    override fun continueLoading(loadingInfo: LoadingInfo): Boolean =
        compositeSequenceableLoader.continueLoading(loadingInfo)

    override fun isLoading(): Boolean = compositeSequenceableLoader.isLoading

    override fun getNextLoadPositionUs(): Long = compositeSequenceableLoader.nextLoadPositionUs

    override fun readDiscontinuity(): Long {
        // Media3 1.3.1 adaptation: upstream asked each sample stream
        // ChunkSampleStream.consumeInitialDiscontinuity() and returned
        // initialStartTimeUs when one reported a discontinuity. That method
        // does not exist in 1.3.1 (added in 1.4.0), so there is no initial
        // discontinuity to report — return TIME_UNSET, as 1.3.1's own DASH
        // period does. The stamping in selectTracks is kept for a future
        // Media3 bump.
        return C.TIME_UNSET
    }

    override fun getBufferedPositionUs(): Long = compositeSequenceableLoader.bufferedPositionUs

    override fun seekToUs(positionUs: Long): Long {
        sampleStreams.forEach { it.seekToUs(positionUs) }
        return positionUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long {
        for (sampleStream in sampleStreams) {
            if (sampleStream.primaryTrackType == C.TRACK_TYPE_VIDEO) {
                return sampleStream.getAdjustedSeekPositionUs(positionUs, seekParameters)
            }
        }
        return positionUs
    }

    override fun onContinueLoadingRequested(sampleStream: ChunkSampleStream<SabrChunkSource>) {
        callback!!.onContinueLoadingRequested(this)
    }

    private fun getStreamIndexToTrackGroupIndex(selections: Array<ExoTrackSelection?>): IntArray {
        val streamIndexToTrackGroupIndex = IntArray(selections.size)
        for (i in selections.indices) {
            if (selections[i] != null) {
                streamIndexToTrackGroupIndex[i] =
                    trackGroups.indexOf(selections[i]!!.trackGroup)
            } else {
                streamIndexToTrackGroupIndex[i] = C.INDEX_UNSET
            }
        }
        return streamIndexToTrackGroupIndex
    }

    private fun releaseDisabledStreams(
        selections: Array<ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>
    ) {
        for (i in selections.indices) {
            if (selections[i] == null || !mayRetainStreamFlags[i]) {
                if (streams[i] is ChunkSampleStream<*>) {
                    val stream = streams[i] as ChunkSampleStream<SabrChunkSource?>
                    stream.release(null)
                }
                streams[i] = null
            }
        }
    }

    private fun selectNewStreams(
        selections: Array<ExoTrackSelection?>,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
        streamIndexToTrackGroupIndex: IntArray
    ) {
        // Create newly selected primary and event streams.
        for (i in selections.indices) {
            val selection = selections[i] ?: continue
            val trackGroupIndex = streamIndexToTrackGroupIndex[i]
            val trackGroupInfo = trackGroupInfos[trackGroupIndex]
            val representation =
                manifest.adaptationSets[trackGroupInfo.adaptationSetIndices[0]].representations[selection.getIndexInTrackGroup(0)]
            sabrClient.selectFormat(representation!!)

            if (streams[i] == null) {
                // Create new stream for selection.
                streamResetFlags[i] = true
                streams[i] = buildSampleStream(trackGroupInfo, selection, positionUs)
            } else if (streams[i] is ChunkSampleStream<*>) {
                // Update selection in existing stream.
                val stream = streams[i] as ChunkSampleStream<SabrChunkSource?>
                stream.getChunkSource().updateTrackSelection(selection)
            }
        }
    }

    private fun buildSampleStream(
        trackGroupInfo: TrackGroupInfo, selection: ExoTrackSelection, positionUs: Long
    ): ChunkSampleStream<SabrChunkSource?> {
        val chunkSource =
            chunkSourceFactory.createSabrChunkSource(
                manifest,
                sabrClient,
                trackGroupInfo.adaptationSetIndices,
                selection,
                trackGroupInfo.trackType,
                elapsedRealtimeOffsetMs,
                transferListener,
                playerId,
                cmcdConfiguration
            )
        val stream =
            ChunkSampleStream<SabrChunkSource?>(
                trackGroupInfo.trackType,
                null,
                null,
                chunkSource!!,
                this,
                allocator,
                positionUs,
                drmSessionManager,
                drmEventDispatcher,
                loadErrorHandlingPolicy,
                mediaSourceEventDispatcher,
                // Media3 1.3.1 adaptation: upstream (1.9.2) passes two more
                // args here — canReportInitialDiscontinuity (Boolean) and a
                // null ReleasableExecutor. The 1.3.1 constructor takes only
                // these 12 params; re-add both args if Media3 is bumped.
            )
        return stream
    }

    private data class TrackGroupInfo(
        val trackType: @TrackType Int,
        val adaptationSetIndices: IntArray,
        val primaryTrackGroupIndex: Int
    )

    companion object {
        // (v1.14.3 Stage V, item 58d) TAG for consistency with the
        // rest of the SABR layer. No log is added: the spec names no
        // log for this file, and no speculative logging is added in
        // this pass.
        private const val TAG = "SabrMediaPeriod"

        private fun buildTrackGroups(
            drmSessionManager: DrmSessionManager,
            chunkSourceFactory: SabrChunkSource.Factory,
            adaptationSets: List<AdaptationSet>
        ): Pair<TrackGroupArray, Array<TrackGroupInfo?>> {
            val groupedAdaptationSetIndices = getGroupedAdaptationSetIndices(adaptationSets)

            val primaryGroupCount = groupedAdaptationSetIndices.size
            val trackGroups = arrayOfNulls<TrackGroup>(primaryGroupCount)
            val trackGroupInfos = arrayOfNulls<TrackGroupInfo>(primaryGroupCount)

            buildPrimaryTrackGroupInfos(
                drmSessionManager,
                chunkSourceFactory,
                adaptationSets,
                groupedAdaptationSetIndices,
                primaryGroupCount,
                trackGroups,
                trackGroupInfos
            )

            return Pair.create(
                TrackGroupArray(*trackGroups as Array<out TrackGroup>),
                trackGroupInfos
            )
        }

        /**
         * Groups adaptation sets.
         *
         * SABR has no adaptation-set switching metadata (unlike DASH), so
         * every adaptation set is its own group.
         *
         * @param adaptationSets The adaptation sets to merge.
         *
         * @return An array of groups, where each group is an array of adaptation set indices.
         *
         */
        private fun getGroupedAdaptationSetIndices(adaptationSets: List<AdaptationSet>): Array<IntArray> =
            MutableList(adaptationSets.size) { mutableListOf(it) }.map { group ->
                group.sorted().toIntArray()
            }.toTypedArray()

        private fun buildPrimaryTrackGroupInfos(
            drmSessionManager: DrmSessionManager,
            chunkSourceFactory: SabrChunkSource.Factory,
            adaptationSets: List<AdaptationSet>,
            groupedAdaptationSetIndices: Array<IntArray>,
            primaryGroupCount: Int,
            trackGroups: Array<TrackGroup?>,
            trackGroupInfos: Array<TrackGroupInfo?>
        ): Int {
            var trackGroupCount = 0
            for (i in 0..<primaryGroupCount) {
                val adaptationSetIndices = groupedAdaptationSetIndices[i]
                val representations: MutableList<Representation?> = mutableListOf()
                for (adaptationSetIndex in adaptationSetIndices) {
                    representations.addAll(adaptationSets[adaptationSetIndex].representations)
                }
                val formats = arrayOfNulls<Format>(representations.size)
                for (j in formats.indices) {
                    val originalFormat = representations[j]!!.format
                    val updatedFormat =
                        originalFormat
                            .buildUpon()
                            .setCryptoType(drmSessionManager.getCryptoType(originalFormat))
                    formats[j] = updatedFormat.build()
                }

                val firstAdaptationSet = adaptationSets[adaptationSetIndices[0]]
                val trackGroupId = "unset:$i"
                val primaryTrackGroupIndex = trackGroupCount++

                maybeUpdateFormatsForParsedText(chunkSourceFactory, formats)
                trackGroups[primaryTrackGroupIndex] = TrackGroup(trackGroupId, *(formats.filterNotNull().toTypedArray()))
                trackGroupInfos[primaryTrackGroupIndex] =
                    TrackGroupInfo(
                        firstAdaptationSet.type,
                        adaptationSetIndices,
                        primaryTrackGroupIndex
                    )
            }
            return trackGroupCount
        }

        /**
         * Modifies the provided [Format] array if subtitle/caption parsing is configured to happen
         * during extraction.
         */
        private fun maybeUpdateFormatsForParsedText(
            chunkSourceFactory: SabrChunkSource.Factory, formats: Array<Format?>
        ) {
            for (i in formats.indices) {
                formats[i] = chunkSourceFactory.getOutputTextFormat(formats[i]!!)
            }
        }
    }
}
