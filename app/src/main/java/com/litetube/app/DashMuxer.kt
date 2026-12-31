package com.litetube.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Combines a DASH video-only file and an audio file into one file
 * (v1.13.2): no re-encoding — the video track and the audio track
 * are copied sample-by-sample into a new container.
 *
 * MP4 (default): the caller (DownloadEngine.downloadDash) only ever
 * hands it files that QualitySelector.selectDash() picked: AVC video
 * in an MP4 container + AAC audio. Those are the two codecs Android's
 * MediaMuxer accepts for MP4 output (API 18+; the app's minSdk is
 * 21). VP9/WebM video or Opus audio are never passed in for MP4 —
 * the selector filters them out, so a mux never silently produces a
 * file a player cannot open.
 *
 * WebM (v1.13.10, [outputFormat] = MUXER_OUTPUT_WEBM): VP9 video +
 * Opus audio, as picked by QualitySelector.selectDashWebm(). WebM is
 * the platform's native VP9+Opus container (API 21+), so this is the
 * only 1080p+ download path on VP9-only videos, where no AVC stream
 * exists to mux into MP4.
 *
 * Blocking file I/O: the caller runs this on Dispatchers.IO. On any
 * failure the (possibly partial) output file is left for the caller
 * to delete — this function never deletes anything itself.
 */
object DashMuxer {

    sealed interface MuxResult {
        /** [outputFormat] is the container actually written — it
         *  differs from the requested one when the codec fallback
         *  below kicked in, so the caller can fix the file
         *  extension/MIME instead of lying about the contents. */
        data class Success(val outputFormat: Int) : MuxResult
        data class Failed(val reason: String) : MuxResult
    }

    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        outputFormat: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
    ): MuxResult {
        if (!videoFile.exists() || videoFile.length() <= 0) {
            return MuxResult.Failed("Video part is missing")
        }
        if (!audioFile.exists() || audioFile.length() <= 0) {
            return MuxResult.Failed("Audio part is missing")
        }
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        try {
            videoExtractor = MediaExtractor().apply {
                setDataSource(videoFile.absolutePath)
            }
            audioExtractor = MediaExtractor().apply {
                setDataSource(audioFile.absolutePath)
            }
            val videoTrack = selectTrack(videoExtractor, "video/")
                ?: return MuxResult.Failed("No video track in video part")
            val audioTrack = selectTrack(audioExtractor, "audio/")
                ?: return MuxResult.Failed("No audio track in audio part")
            val videoMime = videoExtractor.getTrackFormat(videoTrack)
                .getString(MediaFormat.KEY_MIME).orEmpty()
            val audioMime = audioExtractor.getTrackFormat(audioTrack)
                .getString(MediaFormat.KEY_MIME).orEmpty()
            // (Phase 2) Codec/container fallback: VP9/VP8/Opus can
            // never go into MP4 and AVC/AAC can never go into WebM —
            // MediaMuxer.addTrack would throw a bare
            // IllegalArgumentException. Pick the container the
            // codecs actually fit (VP9+Opus / AV1+Opus -> WebM,
            // AVC/HEVC/AV1+AAC -> MP4) and report it in Success so
            // the caller renames the file honestly. A pair that
            // fits neither (e.g. AVC+Opus) fails with the codecs
            // named instead of a cryptic muxer error.
            val actualFormat = containerFor(videoMime, audioMime, outputFormat)
                ?: return MuxResult.Failed(
                    "Cannot combine $videoMime video with $audioMime audio " +
                        "into one file on this device"
                )
            val muxer = MediaMuxer(outputFile.absolutePath, actualFormat)
            try {
                val videoOut = muxer.addTrack(
                    videoExtractor.getTrackFormat(videoTrack)
                )
                val audioOut = muxer.addTrack(
                    audioExtractor.getTrackFormat(audioTrack)
                )
                muxer.start()
                // (v1.15.39) A/V sync: normalize both tracks to a
                // COMMON zero. The source video-only and audio-only
                // files do not start at the same timestamp (B-frame
                // reorder puts the first video frame's presentation
                // time a few frames in; AAC priming puts the first
                // audio sample slightly negative). Writing each
                // track's raw timestamps let players start the
                // later track late — video first, voice after.
                // Subtracting ONE shared offset (the earlier of the
                // two tracks' earliest presentation times) from
                // every sample of BOTH tracks starts both near zero
                // while keeping their real relative offset intact.
                val timeOffsetUs = commonOffsetUs(
                    earliestVideoTimeUs(videoExtractor, videoTrack),
                    earliestAudioTimeUs(audioExtractor, audioTrack)
                )
                copyTracksInterleaved(
                    videoExtractor, videoTrack, videoOut,
                    audioExtractor, audioTrack, audioOut,
                    muxer, timeOffsetUs
                )
                muxer.stop()
            } finally {
                try {
                    muxer.release()
                } catch (_: Exception) {
                }
            }
            if (!outputFile.exists() || outputFile.length() <= 0) {
                return MuxResult.Failed("Combined file is empty")
            }
            return MuxResult.Success(actualFormat)
        } catch (e: Exception) {
            return MuxResult.Failed(e.message ?: "Could not combine video and audio")
        } finally {
            try {
                videoExtractor?.release()
            } catch (_: Exception) {
            }
            try {
                audioExtractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * (Phase 2) The MediaMuxer container that can hold this codec
     * pair, preferring [requested] when it fits. MP4 takes
     * AVC/HEVC/AV1/MPEG-4 video + AAC audio; WebM takes VP8/VP9/AV1
     * video + Opus/Vorbis audio. Null when neither fits.
     */
    internal fun containerFor(
        videoMime: String,
        audioMime: String,
        requested: Int
    ): Int? {
        val mp4Video = videoMime in setOf(
            "video/avc", "video/hevc", "video/av01", "video/mp4v-es"
        )
        val mp4Audio = audioMime in setOf(
            "audio/mp4a-latm", "audio/3gpp", "audio/amr-wb", "audio/amr-nb"
        )
        val webmVideo = videoMime in setOf(
            "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "video/av01"
        )
        val webmAudio = audioMime in setOf("audio/opus", "audio/vorbis")
        val mp4Fits = mp4Video && mp4Audio
        val webmFits = webmVideo && webmAudio
        return when {
            requested == MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 && mp4Fits ->
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            requested == MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM && webmFits ->
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            mp4Fits -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            webmFits -> MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            else -> null
        }
    }

    /**
     * (v1.15.39) The single offset subtracted from every sample of
     * both tracks: the earlier of the two tracks' earliest
     * presentation times. One shared value (never one per track —
     * per-track normalization is exactly what breaks lip-sync),
     * so the audio/video gap the source files carry is preserved
     * and both tracks start at/near zero. Null (a track with no
     * readable first sample) is ignored; both null means no shift.
     */
    internal fun commonOffsetUs(
        videoEarliestUs: Long?,
        audioEarliestUs: Long?
    ): Long = listOfNotNull(videoEarliestUs, audioEarliestUs)
        .minOrNull() ?: 0L

    /** (v1.15.39) A raw source timestamp on the common timeline.
     *  Negative AAC priming samples land at/near zero instead of
     *  being dropped. The coerce is only a guard for a sample
     *  earlier than the scanned window — dropping the sample
     *  would hurt sync more than pinning it to zero. */
    internal fun shiftedTimeUs(rawTimeUs: Long, offsetUs: Long): Long =
        (rawTimeUs - offsetUs).coerceAtLeast(0L)

    /**
     * (v1.15.39) Earliest PRESENTATION time in the video track.
     * Samples arrive in decode order, so the first sample (an
     * I-frame) is not the earliest shown frame — the B-frames
     * after it present earlier. Scan the opening samples'
     * timestamps (reorder depth is a handful of frames; 120
     * samples / 1s past the minimum is far beyond it), then seek
     * back to the first sync sample so copying starts from the
     * beginning. Null when the track has no sample.
     */
    private fun earliestVideoTimeUs(
        extractor: MediaExtractor,
        trackIndex: Int
    ): Long? {
        extractor.selectTrack(trackIndex)
        if (extractor.sampleTrackIndex != trackIndex) return null
        val firstTimeUs = extractor.sampleTime
        var earliestUs = firstTimeUs
        var scanned = 0
        while (scanned < 120 && extractor.sampleTrackIndex == trackIndex) {
            val timeUs = extractor.sampleTime
            if (timeUs < earliestUs) earliestUs = timeUs
            scanned++
            if (scanned > 30 && timeUs > earliestUs + 1_000_000L) break
            if (!extractor.advance()) break
        }
        // Back to the start: previous sync at/before the first
        // frame is the first keyframe itself, in decode order.
        extractor.seekTo(firstTimeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        if (extractor.sampleTrackIndex != trackIndex ||
            extractor.sampleTime != firstTimeUs
        ) {
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        return earliestUs
    }

    /**
     * (v1.15.39) Earliest audio presentation time = the first
     * sample's timestamp (audio has no reorder; AAC priming makes
     * it slightly negative, which is real timeline information).
     * Only peeked, never advanced, so the copy still starts at
     * that priming sample. Null when the track has no sample.
     */
    private fun earliestAudioTimeUs(
        extractor: MediaExtractor,
        trackIndex: Int
    ): Long? {
        extractor.selectTrack(trackIndex)
        if (extractor.sampleTrackIndex != trackIndex) return null
        return extractor.sampleTime
    }

    /** First track whose MIME type starts with [mimePrefix]
     *  ("video/" or "audio/"), or null when there is none. */
    private fun selectTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i)
                .getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    /** One track being copied: holds its next (peeked) sample so
     *  the two tracks can be written in timestamp order. */
    private class TrackReader(
        private val extractor: MediaExtractor,
        private val trackIndex: Int,
        val outTrack: Int,
        private val timeOffsetUs: Long
    ) {
        private val buffer: ByteBuffer
        val info = MediaCodec.BufferInfo()
        var hasSample = false
            private set
        var sampleTimeUs = Long.MAX_VALUE
            private set
        private var lastWrittenTimeUs = -1L

        init {
            // Already selected by the earliest-time probe; selecting
            // again is harmless but guard anyway.
            try {
                extractor.selectTrack(trackIndex)
            } catch (_: Exception) {
            }
            // Buffer sized from KEY_MAX_INPUT_SIZE with a 4 MB floor
            // (4K keyframes overflow the old hardcoded 1 MB) and a
            // 16 MB cap for low-RAM boxes.
            val declaredMax = try {
                extractor.getTrackFormat(trackIndex)
                    .getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } catch (_: Exception) {
                0
            }
            buffer = ByteBuffer.allocate(
                declaredMax.coerceIn(4 * 1024 * 1024, 16 * 1024 * 1024)
            )
            loadNext()
        }

        /** Reads the next usable sample into the buffer.
         *  (v1.15.39) Negative raw timestamps are NOT skipped any
         *  more: AAC priming samples carry them, and dropping one
         *  pushed the whole audio track late. The common offset
         *  shifts them to at/near zero, where MediaMuxer accepts
         *  them, so they are written like any other sample. */
        fun loadNext() {
            hasSample = false
            sampleTimeUs = Long.MAX_VALUE
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return
                val timeUs = extractor.sampleTime
                if (size > 0) {
                    info.offset = 0
                    info.size = size
                    // Only the keyframe flag is meaningful for a
                    // copied sample; drop END_OF_STREAM / codec-config
                    // bits the extractor may report.
                    info.flags = extractor.sampleFlags and
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    sampleTimeUs = shiftedTimeUs(timeUs, timeOffsetUs)
                    hasSample = true
                    return
                }
                extractor.advance()
            }
        }

        /** Writes the peeked sample, then loads the next one.
         *  (v1.15.36) The sample keeps its REAL presentation time:
         *  H.264 B-frames arrive in decode order, so video
         *  timestamps legitimately step backwards, and clamping
         *  every one to last+1us (the old behaviour) shifted frame
         *  times and made playback judder in other players. The
         *  clamp now applies only when MediaMuxer itself rejects
         *  the real timestamp — a genuine error, not every
         *  B-frame — and then only by the minimum step
         *  (last+1us), so even that last-resort path moves one
         *  frame by microseconds-to-a-frame, never the whole
         *  track, and lip-sync survives. A rejection for any
         *  other reason (timestamp already ahead) is rethrown:
         *  the download fails honestly instead of writing a
         *  silently out-of-sync file. (v1.15.39) */
        fun writeAndAdvance(muxer: MediaMuxer) {
            buffer.position(0)
            info.presentationTimeUs = sampleTimeUs
            try {
                muxer.writeSampleData(outTrack, buffer, info)
                lastWrittenTimeUs = sampleTimeUs
            } catch (e: IllegalArgumentException) {
                if (sampleTimeUs > lastWrittenTimeUs) throw e
                val clamped = lastWrittenTimeUs + 1
                buffer.position(0)
                info.presentationTimeUs = clamped
                muxer.writeSampleData(outTrack, buffer, info)
                lastWrittenTimeUs = clamped
            }
            extractor.advance()
            loadNext()
        }

        fun close() {
            try {
                extractor.unselectTrack(trackIndex)
            } catch (_: Exception) {
            }
        }
    }

    /** (v1.15.36) Copies both tracks INTERLEAVED by timestamp.
     *  The old code wrote the whole video track first and the
     *  whole audio track after it, so in the finished file every
     *  audio sample sat at the end; a player had to seek across
     *  the file for each second of audio, which on a large
     *  1080p file is exactly the reported ruk-ruk playback in
     *  HV Player / stock players. Writing samples in time order
     *  (earlier next-sample first, video wins ties) keeps audio
     *  and video side by side the way a normal MP4 is laid out.
     *  Per-track decode order is untouched. */
    private fun copyTracksInterleaved(
        videoExtractor: MediaExtractor,
        videoTrack: Int,
        videoOut: Int,
        audioExtractor: MediaExtractor,
        audioTrack: Int,
        audioOut: Int,
        muxer: MediaMuxer,
        timeOffsetUs: Long
    ) {
        val video = TrackReader(videoExtractor, videoTrack, videoOut, timeOffsetUs)
        val audio = TrackReader(audioExtractor, audioTrack, audioOut, timeOffsetUs)
        try {
            while (video.hasSample || audio.hasSample) {
                val writeVideo = when {
                    !audio.hasSample -> true
                    !video.hasSample -> false
                    else -> video.sampleTimeUs <= audio.sampleTimeUs
                }
                if (writeVideo) {
                    video.writeAndAdvance(muxer)
                } else {
                    audio.writeAndAdvance(muxer)
                }
            }
        } finally {
            video.close()
            audio.close()
        }
    }
}
