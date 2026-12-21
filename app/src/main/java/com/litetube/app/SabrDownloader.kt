package com.litetube.app

import android.content.Context
import android.media.MediaMuxer
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.litetube.app.sabr.manifest.Representation
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.PlaybackRequest
import com.litetube.app.sabr.parser.SabrClient
import java.io.File
import java.io.FileOutputStream

/**
 * SABR segment downloader (Phase 2, v1.15.16): the download path
 * for SABR-only videos, whose streams carry no URL — the old code
 * rejected them with "No stream for this quality". Reuses the
 * playback [SabrClient] + [SabrManifest]: select the video/audio
 * representations, fetch the init segment then media segments
 * sequentially (seq 1..endSegmentNumber) into temp part files,
 * then mux with [DashMuxer] and publish exactly like a direct
 * DASH download.
 *
 * Resumable: after every segment a small state file records
 * itag / next sequence / position / bytes written next to the
 * part file. Pause (cancel) or a fetch failure keeps part + state,
 * and the next attempt with the same file name appends from the
 * next segment instead of restarting — the fresh SABR session is
 * asked for that segment at its position, the same seek semantics
 * the player uses. A state/part mismatch (different itag, part
 * length != recorded bytes) restarts that part cleanly, never
 * appends onto a corrupt file.
 *
 * Blocking I/O (SabrClient.getNextSegment runBlocks internally):
 * callers run this on Dispatchers.IO. One format at a time,
 * sequential — a 1–2 GB TV box never holds two segment streams.
 */
@OptIn(UnstableApi::class)
object SabrDownloader {

    private const val TAG = "SabrDownloader"

    private class CancelledException : Exception("cancelled")

    /**
     * Downloads a SABR video+audio pair at [wantedHeight] (or the
     * exact [videoItag]/[audioItag] when given) and muxes it into
     * one file. [webm] selects the VP9+Opus/WebM family instead of
     * AVC+AAC/MP4 — the same container rules as the direct DASH
     * selectors. [estimatedBytes] is only for progress reporting.
     */
    fun downloadDash(
        context: Context,
        streams: StreamSet,
        wantedHeight: Int,
        webm: Boolean,
        videoItag: Int? = null,
        audioItag: Int? = null,
        fileName: String,
        mimeType: String,
        subfolder: String,
        estimatedBytes: Long = -1L,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): DownloadEngine.EngineResult {
        val manifest = manifestFor(streams)
            ?: return DownloadEngine.EngineResult.Failed(
                "No SABR session for this video"
            )
        val videoRep = pickVideo(manifest, wantedHeight, webm, videoItag)
            ?: return DownloadEngine.EngineResult.Failed(
                "No SABR video stream for this quality"
            )
        val audioRep = pickAudio(manifest, webm, audioItag)
            ?: return DownloadEngine.EngineResult.Failed(
                "No SABR audio stream for this quality"
            )
        val videoPart = File(context.cacheDir, "$fileName.sabr-video.part")
        val audioPart = File(context.cacheDir, "$fileName.sabr-audio.part")
        val muxed = File(context.cacheDir, "$fileName.muxed.part")
        val client = SabrClient(manifest)
        client.selectFormat(videoRep)
        client.selectFormat(audioRep)
        var videoBytes = partBytes(videoPart)
        var audioBytes = 0L
        return try {
            videoBytes = downloadFormat(
                client, videoRep, videoPart, isCancelled
            ) { bytes ->
                videoBytes = bytes
                onProgress(videoBytes + audioBytes, estimatedBytes)
            }
            audioBytes = downloadFormat(
                client, audioRep, audioPart, isCancelled
            ) { bytes ->
                audioBytes = bytes
                onProgress(videoBytes + audioBytes, estimatedBytes)
            }
            if (isCancelled()) return DownloadEngine.EngineResult.Cancelled
            val outputFormat = if (webm) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }
            when (val muxResult = DashMuxer.mux(
                videoPart, audioPart, muxed, outputFormat
            )) {
                is DashMuxer.MuxResult.Success -> {
                    // Honest extension if the muxer fallback wrote
                    // the other container.
                    val (finalName, finalMime) = adjustContainer(
                        fileName, mimeType, muxResult.outputFormat
                    )
                    val published = GalleryDownloader(context)
                        .publishTempFile(
                            muxed, finalName, finalMime,
                            isAudio = false, subfolder
                        )
                    cleanup(videoPart, audioPart, muxed)
                    if (published) {
                        DownloadEngine.EngineResult.Success(finalName)
                    } else {
                        DownloadEngine.EngineResult.Failed("Could not save file")
                    }
                }
                is DashMuxer.MuxResult.Failed -> {
                    // A codec pair that cannot mux will never mux on
                    // retry — do not keep the parts.
                    cleanup(videoPart, audioPart, muxed)
                    DownloadEngine.EngineResult.Failed(muxResult.reason)
                }
            }
        } catch (e: CancelledException) {
            // Part + state stay for resume.
            DownloadEngine.EngineResult.Cancelled
        } catch (e: Exception) {
            // Part + state stay: a retry resumes from the next
            // segment instead of restarting a multi-hundred-MB file.
            Log.w(TAG, "SABR download failed: ${e.javaClass.simpleName}: ${e.message}")
            DownloadEngine.EngineResult.Failed(
                e.message ?: "SABR download failed"
            )
        }
    }

    /**
     * Downloads one SABR audio format (init + media segments
     * concatenated = a playable .m4a/.webm) when no direct audio
     * URL exists. Same resume contract as [downloadDash].
     */
    fun downloadAudio(
        context: Context,
        streams: StreamSet,
        audioItag: Int? = null,
        fileName: String,
        mimeType: String,
        subfolder: String,
        estimatedBytes: Long = -1L,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): DownloadEngine.EngineResult {
        val manifest = manifestFor(streams)
            ?: return DownloadEngine.EngineResult.Failed(
                "No SABR session for this video"
            )
        val webm = fileName.lowercase().endsWith(".webm") ||
            fileName.lowercase().endsWith(".opus")
        val audioRep = pickAudio(manifest, webm, audioItag)
            ?: pickAudio(manifest, !webm, audioItag)
            ?: return DownloadEngine.EngineResult.Failed(
                "No SABR audio stream for this quality"
            )
        val part = File(context.cacheDir, "$fileName.sabr-audio.part")
        val client = SabrClient(manifest)
        client.selectFormat(audioRep)
        return try {
            downloadFormat(client, audioRep, part, isCancelled) { bytes ->
                onProgress(bytes, estimatedBytes)
            }
            if (isCancelled()) return DownloadEngine.EngineResult.Cancelled
            val published = GalleryDownloader(context)
                .publishTempFile(part, fileName, mimeType, isAudio = true, subfolder)
            cleanup(part)
            if (published) {
                DownloadEngine.EngineResult.Success(fileName)
            } else {
                DownloadEngine.EngineResult.Failed("Could not save file")
            }
        } catch (e: CancelledException) {
            DownloadEngine.EngineResult.Cancelled
        } catch (e: Exception) {
            Log.w(TAG, "SABR audio download failed: ${e.javaClass.simpleName}: ${e.message}")
            DownloadEngine.EngineResult.Failed(
                e.message ?: "SABR download failed"
            )
        }
    }

    private fun manifestFor(streams: StreamSet): SabrManifest? {
        val streamInfo = streams.streamInfo ?: return null
        val sabrInfo = sabrInfoOf(streams) ?: return null
        return try {
            SabrManifest(sabrInfo.videoId, streamInfo)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "cannot build SabrManifest: ${e.message}")
            null
        }
    }

    private fun representations(
        manifest: SabrManifest,
        trackType: Int
    ): List<Representation> = manifest.adaptationSets
        .filter { it.type == trackType }
        .flatMap { it.representations }
        .filterNotNull()

    private fun pickVideo(
        manifest: SabrManifest,
        wantedHeight: Int,
        webm: Boolean,
        videoItag: Int?
    ): Representation? {
        val videos = representations(manifest, C.TRACK_TYPE_VIDEO)
        if (videoItag != null) {
            videos.firstOrNull { it.sabrFormat.itag == videoItag }
                ?.let { return it }
        }
        val container = if (webm) "video/webm" else "video/mp4"
        return videos
            .filter {
                it.format.height == wantedHeight &&
                    it.format.containerMimeType == container
            }
            .maxByOrNull { it.sabrFormat.bitrate }
    }

    private fun pickAudio(
        manifest: SabrManifest,
        webm: Boolean,
        audioItag: Int?
    ): Representation? {
        val audios = representations(manifest, C.TRACK_TYPE_AUDIO)
        if (audioItag != null) {
            audios.firstOrNull { it.sabrFormat.itag == audioItag }
                ?.let { return it }
        }
        val container = if (webm) "audio/webm" else "audio/mp4"
        return audios
            .filter { it.format.containerMimeType == container }
            .maxByOrNull { it.sabrFormat.bitrate }
    }

    private data class PartState(
        val itag: Int,
        val nextSeq: Long,
        val positionMs: Long,
        val bytes: Long,
        val endSeq: Long
    )

    private fun stateFile(part: File): File =
        File(part.parentFile, part.name + ".state")

    private fun partBytes(part: File): Long =
        if (part.exists()) part.length() else 0L

    private fun readState(part: File): PartState? {
        val file = stateFile(part)
        if (!file.exists()) return null
        return try {
            val values = file.readLines()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) null
                    else line.substring(0, idx) to line.substring(idx + 1)
                }
                .toMap()
            PartState(
                itag = values["itag"]?.toIntOrNull() ?: return null,
                nextSeq = values["nextSeq"]?.toLongOrNull() ?: return null,
                positionMs = values["positionMs"]?.toLongOrNull() ?: return null,
                bytes = values["bytes"]?.toLongOrNull() ?: return null,
                endSeq = values["endSeq"]?.toLongOrNull() ?: -1L
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun writeState(part: File, state: PartState) {
        try {
            stateFile(part).writeText(
                "itag=${state.itag}\nnextSeq=${state.nextSeq}\n" +
                    "positionMs=${state.positionMs}\nbytes=${state.bytes}\n" +
                    "endSeq=${state.endSeq}\n"
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not write SABR part state: ${e.message}")
        }
    }

    /**
     * Fetches init + media segments for one format into [part],
     * resuming from the state file when it matches. Returns the
     * total part size. Throws [CancelledException] on cancel
     * (state saved first), or the fetch failure (state saved).
     */
    private fun downloadFormat(
        client: SabrClient,
        representation: Representation,
        part: File,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): Long {
        val itag = representation.sabrFormat.itag
        val formatId = representation.formatId()
        val saved = readState(part)
        var seq: Long
        var positionMs: Long
        var bytes: Long
        var endSeq: Long
        if (saved != null && saved.itag == itag && saved.nextSeq >= 1 &&
            part.exists() && part.length() == saved.bytes && saved.bytes > 0
        ) {
            // Resume: init segment is already in the part file.
            seq = saved.nextSeq
            positionMs = saved.positionMs
            bytes = saved.bytes
            endSeq = saved.endSeq
            Log.i(TAG, "resuming SABR itag=$itag at seq=$seq bytes=$bytes")
        } else {
            part.delete()
            stateFile(part).delete()
            seq = 0L
            positionMs = 0L
            bytes = 0L
            endSeq = -1L
        }
        if (endSeq > 0 && seq > endSeq) {
            // Already complete from a previous attempt.
            onBytes(bytes)
            return bytes
        }
        val buffered = ArrayDeque<Long>()
        var bufferedSeq = maxOf(1L, seq - 50)
        while (bufferedSeq < seq) {
            buffered.addLast(bufferedSeq)
            bufferedSeq++
        }
        FileOutputStream(part, seq > 0).use { out ->
            while (true) {
                if (isCancelled()) {
                    writeState(part, PartState(itag, seq, positionMs, bytes, endSeq))
                    throw CancelledException()
                }
                val request = if (seq == 0L) {
                    PlaybackRequest.initRequest(formatId, 0L, 1f)
                } else {
                    PlaybackRequest(
                        formatId, positionMs, 1f, seq, positionMs,
                        buffered.toList()
                    )
                }
                val segment = try {
                    client.getNextSegment(request)
                } catch (e: Exception) {
                    writeState(part, PartState(itag, seq, positionMs, bytes, endSeq))
                    throw e
                }
                for (chunk in segment.data) {
                    out.write(chunk)
                    bytes += chunk.size
                }
                out.flush()
                if (endSeq <= 0) {
                    endSeq = client.getEndSegmentNumber(formatId) ?: -1L
                }
                if (seq == 0L) {
                    if (endSeq <= 0) {
                        writeState(
                            part, PartState(itag, 1L, 0L, bytes, endSeq)
                        )
                        throw IllegalStateException(
                            "SABR session gave no segment count for itag=$itag"
                        )
                    }
                    seq = 1L
                    positionMs = 0L
                } else {
                    positionMs += if (segment.duration > 0) {
                        segment.duration
                    } else {
                        // Header carried no duration: estimate from
                        // the segment's own start time when present.
                        val startMs = segment.header.startMs
                        if (startMs > positionMs) startMs - positionMs else 5_000L
                    }
                    buffered.addLast(seq)
                    while (buffered.size > 100) buffered.removeFirst()
                    seq++
                }
                writeState(part, PartState(itag, seq, positionMs, bytes, endSeq))
                onBytes(bytes)
                if (endSeq > 0 && seq > endSeq) break
            }
        }
        Log.i(TAG, "SABR itag=$itag complete: $bytes bytes, endSeq=$endSeq")
        return bytes
    }

    /** File name/MIME matching the container actually written. */
    private fun adjustContainer(
        fileName: String,
        mimeType: String,
        outputFormat: Int
    ): Pair<String, String> {
        val isWebm = outputFormat == MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        val lower = fileName.lowercase()
        return when {
            isWebm && lower.endsWith(".mp4") ->
                fileName.dropLast(4) + ".webm" to "video/webm"
            !isWebm && lower.endsWith(".webm") ->
                fileName.dropLast(5) + ".mp4" to "video/mp4"
            else -> fileName to mimeType
        }
    }

    private fun cleanup(vararg files: File) {
        for (file in files) {
            file.delete()
            stateFile(file).delete()
        }
    }
}
