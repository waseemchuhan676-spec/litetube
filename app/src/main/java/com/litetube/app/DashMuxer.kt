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
        data object Success : MuxResult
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
        var muxer: MediaMuxer? = null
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
            muxer = MediaMuxer(
                outputFile.absolutePath,
                outputFormat
            )
            val videoOut = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val audioOut = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            muxer.start()
            copyTrack(videoExtractor, videoTrack, muxer, videoOut)
            copyTrack(audioExtractor, audioTrack, muxer, audioOut)
            muxer.stop()
            if (!outputFile.exists() || outputFile.length() <= 0) {
                return MuxResult.Failed("Combined file is empty")
            }
            return MuxResult.Success
        } catch (e: Exception) {
            return MuxResult.Failed(e.message ?: "Could not combine video and audio")
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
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

    /** Copies one track's samples, in order, into the muxer. Each
     *  track's timestamps are its own and monotonically increasing,
     *  which is all MediaMuxer requires per track. */
    private fun copyTrack(
        extractor: MediaExtractor,
        trackIndex: Int,
        muxer: MediaMuxer,
        outTrack: Int
    ) {
        extractor.selectTrack(trackIndex)
        val buffer = ByteBuffer.allocate(1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(outTrack, buffer, info)
            extractor.advance()
        }
        extractor.unselectTrack(trackIndex)
    }
}
