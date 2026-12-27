package com.litetube.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Sequential queue download engine (v1.13.0, §5): one file at a time,
 * OkHttp with Range resume, progress callback, publish to the public
 * MediaStore library on completion (same folders as a single download).
 *
 * The download goes to a temp file in the app cache ("<name>.part"):
 * on pause / failure the partial file stays, and the next attempt
 * resumes from its size when the server honours Range (206). When the
 * server ignores Range (200 to a ranged request) or answers 416, the
 * temp file is deleted and the download restarts from 0 — never a
 * corrupt file with a hole in the middle.
 *
 * Blocking I/O: the caller (DownloadWorker) runs this on
 * Dispatchers.IO. Progress is reported per buffer but throttled by the
 * caller; this engine just calls [onProgress] on every write.
 */
object DownloadEngine {

    sealed interface EngineResult {
        /** [fileName] is the name actually published — it can
         *  differ from the requested name when the muxer container
         *  fallback changed the extension (Phase 2). */
        data class Success(val fileName: String? = null) : EngineResult
        /** Paused or removed mid-download: the .part file stays for resume. */
        data object Cancelled : EngineResult
        data class Failed(val reason: String) : EngineResult
    }

    fun download(
        context: Context,
        okHttpClient: OkHttpClient,
        url: String,
        fileName: String,
        mimeType: String,
        isAudio: Boolean,
        subfolder: String,
        alreadyDownloaded: Long,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean = { false }
    ): EngineResult {
        val tempFile = File(context.cacheDir, "$fileName.part")
        // Resume only when the partial file is exactly where the queue
        // thinks it is; any mismatch restarts clean.
        // (v1.15.25) Trust the partial file on disk: a retry with a
        // fresh URL resumes from its real length even when the
        // stored byte count is stale — never delete progress.
        val startAt = if (tempFile.exists()) tempFile.length() else 0L
        return when (val fetched = fetchToFile(
            okHttpClient, url, tempFile, startAt, onProgress, isCancelled
        )) {
            FetchResult.Success -> {
                // Publish the finished file to the public library.
                val published = GalleryDownloader(context, okHttpClient)
                    .publishTempFile(tempFile, fileName, mimeType, isAudio, subfolder)
                tempFile.delete()
                if (published) {
                    EngineResult.Success(fileName)
                } else {
                    EngineResult.Failed("Could not save file")
                }
            }
            FetchResult.Cancelled -> EngineResult.Cancelled
            is FetchResult.Failed -> EngineResult.Failed(fetched.reason)
        }
    }

    /**
     * Two-part DASH download (v1.13.2): the video-only and audio-only
     * streams for a 1080p/1440p MP4, muxed into one file. (v1.13.10:
     * [outputFormat] selects the container — MUXER_OUTPUT_MPEG_4 for
     * AVC+AAC, MUXER_OUTPUT_WEBM for VP9+Opus — so the same download
     * path serves real 1080p/1440p/2160p WebM on VP9-only videos.)
     *
     * Parts live in the app cache: "<name>.video.part" / ".done" and
     * "<name>.audio.part" / ".done". A finished part is renamed to
     * ".done", so a paused download resumes only the unfinished half
     * — the queue worker re-enters here with the same file name. On
     * any FAILURE the parts and the muxed temp are deleted (never a
     * half-combined file); on CANCEL (pause/remove) they stay for
     * resume. There is no alreadyDownloaded parameter: the part
     * files on disk are the source of truth for resume.
     *
     * Progress is combined across both parts: downloaded = video
     * bytes + audio bytes. The total is the sum of both HEAD-probed
     * lengths when both answer (1.5 s timeout each), else -1 until
     * the audio phase, when both lengths are known from the fetches.
     * Blocking I/O: the caller runs this on Dispatchers.IO.
     */
    suspend fun downloadDash(
        context: Context,
        okHttpClient: OkHttpClient,
        videoUrl: String,
        audioUrl: String,
        fileName: String,
        mimeType: String,
        subfolder: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean = { false },
        outputFormat: Int = android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
    ): EngineResult {
        val videoPart = File(context.cacheDir, "$fileName.video.part")
        val videoDone = File(context.cacheDir, "$fileName.video.done")
        val audioPart = File(context.cacheDir, "$fileName.audio.part")
        val audioDone = File(context.cacheDir, "$fileName.audio.done")
        val muxed = File(context.cacheDir, "$fileName.muxed.part")
        fun cleanup() {
            videoPart.delete()
            videoDone.delete()
            audioPart.delete()
            audioDone.delete()
            muxed.delete()
        }
        // Combined total up front when both servers answer HEAD
        // (short timeouts — a silent server just means unknown).
        val knownTotal = probeDashTotal(videoUrl, audioUrl)
        var videoBytes = if (videoDone.exists()) videoDone.length() else 0L
        if (!videoDone.exists()) {
            val startAt = if (videoPart.exists()) videoPart.length() else 0L
            when (val fetched = fetchToFile(
                okHttpClient, videoUrl, videoPart, startAt,
                { downloaded, _ -> onProgress(downloaded, knownTotal) },
                isCancelled
            )) {
                FetchResult.Success -> {
                    videoBytes = videoPart.length()
                    if (!videoPart.renameTo(videoDone)) {
                        return EngineResult.Failed("Could not stage video part")
                    }
                }
                FetchResult.Cancelled -> return EngineResult.Cancelled
                is FetchResult.Failed -> {
                    // (v1.15.25) Keep parts: fresh-URL retry resumes.
                    return EngineResult.Failed(fetched.reason)
                }
            }
        }
        var audioBytes = if (audioDone.exists()) audioDone.length() else 0L
        if (!audioDone.exists()) {
            val startAt = if (audioPart.exists()) audioPart.length() else 0L
            when (val fetched = fetchToFile(
                okHttpClient, audioUrl, audioPart, startAt,
                { downloaded, audioTotal ->
                    audioBytes = downloaded
                    val combinedTotal = if (knownTotal > 0) {
                        knownTotal
                    } else if (audioTotal > 0) {
                        videoBytes + audioTotal
                    } else {
                        -1L
                    }
                    onProgress(videoBytes + audioBytes, combinedTotal)
                },
                isCancelled
            )) {
                FetchResult.Success -> {
                    audioBytes = audioPart.length()
                    if (!audioPart.renameTo(audioDone)) {
                        return EngineResult.Failed("Could not stage audio part")
                    }
                }
                FetchResult.Cancelled -> return EngineResult.Cancelled
                is FetchResult.Failed -> {
                    return EngineResult.Failed(fetched.reason)
                }
            }
        }
        // Both halves are staged: combine into one file (MP4 for
        // AVC+AAC, WebM for VP9+Opus — see [outputFormat]).
        if (isCancelled()) return EngineResult.Cancelled
        var finalFileName = fileName
        var finalMimeType = mimeType
        when (val muxedResult = DashMuxer.mux(videoDone, audioDone, muxed, outputFormat)) {
            is DashMuxer.MuxResult.Success -> {
                // (Phase 2) Container fallback: publish under the
                // extension/MIME actually written, never a lie.
                val isWebm = muxedResult.outputFormat ==
                    android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                val lower = fileName.lowercase()
                when {
                    isWebm && lower.endsWith(".mp4") -> {
                        finalFileName = fileName.dropLast(4) + ".webm"
                        finalMimeType = "video/webm"
                    }
                    !isWebm && lower.endsWith(".webm") -> {
                        finalFileName = fileName.dropLast(5) + ".mp4"
                        finalMimeType = "video/mp4"
                    }
                }
            }
            is DashMuxer.MuxResult.Failed -> {
                // Keep staged parts so a retry only re-muxes.
                muxed.delete()
                return EngineResult.Failed(muxedResult.reason)
            }
        }
        val published = GalleryDownloader(context, okHttpClient)
            .publishTempFile(muxed, finalFileName, finalMimeType, isAudio = false, subfolder)
        if (published) cleanup() else muxed.delete()
        return if (published) {
            EngineResult.Success(finalFileName)
        } else {
            EngineResult.Failed("Could not save file")
        }
    }

    /** Combined Content-Length for a DASH pair via two short-timeout
     *  HEADs, in parallel. Returns -1 when either half does not
     *  answer with a length — the download still proceeds, with an
     *  unknown total. */
    private suspend fun probeDashTotal(videoUrl: String, audioUrl: String): Long {
        return try {
            val probeClient = OkHttpClient.Builder()
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
            coroutineScope {
                val video = async(Dispatchers.IO) {
                    QualitySelector.probeContentLength(probeClient, videoUrl)
                }
                val audio = async(Dispatchers.IO) {
                    QualitySelector.probeContentLength(probeClient, audioUrl)
                }
                val v = video.await()
                val a = audio.await()
                if (v > 0 && a > 0) v + a else -1L
            }
        } catch (e: Exception) {
            -1L
        }
    }

    /** One URL into one temp file, with Range resume. The shared
     *  fetch behind both download() and downloadDash(): at most one
     *  restart-from-zero when the server refuses Range, one retry on
     *  a fresh (non-resumed) failure (v1.7.0 rule). Never publishes
     *  anything — the caller decides what happens to the file. */
    private sealed interface FetchResult {
        data object Success : FetchResult
        /** Paused or removed mid-download: the temp file stays. */
        data object Cancelled : FetchResult
        data class Failed(val reason: String) : FetchResult
    }

    private fun fetchToFile(
        okHttpClient: OkHttpClient,
        url: String,
        tempFile: File,
        startAt: Long,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean
    ): FetchResult {
        // (v1.15.19) Chunked Range download: googlevideo throttles /
        // aborts one long unchunked GET (resolution sheet showed fine
        // but the file never arrived), so fetch in 8 MB ranges like
        // yt-dlp, resume from the partial file, and only succeed when
        // every byte of the known total is on disk — a truncated file
        // is a failure, never a silent "Done".
        var downloaded = if (tempFile.exists()) tempFile.length() else 0L
        if (startAt > 0 && downloaded != startAt) downloaded = tempFile.length()
        var total = -1L
        var failures = 0
        var chunkBytes = CHUNK_BYTES
        var lastDetail = ""
        fun failDetail(): String {
            val mb = downloaded / (1024.0 * 1024.0)
            val totalMb = if (total > 0) {
                " / %.1f MB".format(total / (1024.0 * 1024.0))
            } else {
                ""
            }
            return "%.1f MB%s par ruka".format(mb, totalMb) +
                if (lastDetail.isNotEmpty()) " — $lastDetail" else ""
        }
        while (true) {
            if (isCancelled()) return FetchResult.Cancelled
            if (total > 0 && downloaded >= total) break
            // (v1.15.25) Clamp range to the known total: asking past
            // EOF earns a 416 and used to restart the whole file.
            val chunkStart = downloaded
            val end = if (total > 0) {
                minOf(downloaded + chunkBytes - 1, total - 1)
            } else {
                downloaded + chunkBytes - 1
            }
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", YoutubeHeaders.USER_AGENT)
                    .header("Origin", YoutubeHeaders.ORIGIN)
                    .header("Referer", YoutubeHeaders.REFERER)
                    .header("Range", "bytes=$downloaded-$end")
                    .build()
                okHttpClient.newCall(request).execute().use { response ->
                    if (response.code == 416) {
                        // Content-Range: bytes */total tells the real
                        // size: complete if we hold it all, else resume
                        // clamped — never delete progress (v1.15.25).
                        val parsed = response.header("Content-Range")
                            ?.substringAfter('/', "")?.toLongOrNull()
                        if (parsed != null && parsed > 0) total = parsed
                        if (total > 0 && downloaded >= total) {
                            return FetchResult.Success
                        }
                        if (total > 0 && downloaded < total &&
                            ++failures <= 3
                        ) {
                            return@use
                        }
                        lastDetail = "server HTTP 416"
                        return FetchResult.Failed(failDetail())
                    }
                    if (!response.isSuccessful) {
                        // 403/429/5xx are often transient on
                        // googlevideo: shrink the chunk and retry
                        // from the same offset before giving up.
                        lastDetail = "server HTTP ${response.code}"
                        if ((response.code == 403 || response.code == 429 ||
                                response.code >= 500) && ++failures <= 3
                        ) {
                            chunkBytes = (chunkBytes / 2).coerceAtLeast(1024L * 1024L)
                            Thread.sleep(700L * failures)
                            return@use
                        }
                        return FetchResult.Failed(failDetail())
                    }
                    val body = response.body ?: run {
                        lastDetail = "empty response"
                        return FetchResult.Failed(failDetail())
                    }
                    if (response.code == 200) {
                        // Server ignored Range: whole file in one go.
                        // Only safe from byte 0.
                        if (downloaded > 0) {
                            // Keep the partial: a fresh-URL retry can
                            // still resume it (v1.15.25).
                            lastDetail = "server ignored resume"
                            if (++failures > 3) {
                                return FetchResult.Failed(failDetail())
                            }
                            Thread.sleep(700L * failures)
                            return@use
                        }
                        total = body.contentLength()
                    } else {
                        // 206: Content-Range: bytes a-b/total
                        val range = response.header("Content-Range")
                        val parsedTotal = range?.substringAfter('/', "")
                            ?.toLongOrNull()
                        if (parsedTotal != null && parsedTotal > 0) {
                            total = parsedTotal
                        }
                    }
                    FileOutputStream(tempFile, downloaded > 0).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (isCancelled()) return FetchResult.Cancelled
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                downloaded += read
                                onProgress(downloaded, total)
                            }
                        }
                    }
                }
                if (downloaded == chunkStart) {
                    // 206 with no bytes: count it, never spin forever.
                    lastDetail = "empty chunk"
                    if (++failures > 3) {
                        return FetchResult.Failed(failDetail())
                    }
                    Thread.sleep(700L * failures)
                } else {
                    failures = 0
                }
                // No total known and a short chunk came back: EOF.
                if (total <= 0) break
            } catch (e: Exception) {
                if (isCancelled()) return FetchResult.Cancelled
                // Resume from whatever landed; two failures in a row
                // at the same offset give up honestly.
                val onDisk = if (tempFile.exists()) tempFile.length() else 0L
                if (onDisk > downloaded) downloaded = onDisk
                lastDetail = e.javaClass.simpleName +
                    (e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                chunkBytes = (chunkBytes / 2).coerceAtLeast(1024L * 1024L)
                if (++failures > 3) {
                    return FetchResult.Failed(failDetail())
                }
                Thread.sleep(700L * failures)
            }
        }
        if (total > 0 && downloaded < total) {
            lastDetail = "incomplete"
            return FetchResult.Failed(failDetail())
        }
        if (downloaded <= 0L) return FetchResult.Failed("Empty download")
        return FetchResult.Success
    }

    private const val CHUNK_BYTES = 8L * 1024 * 1024
}
