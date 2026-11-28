package com.litetube.app

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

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
        data object Success : EngineResult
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
        var startAt = 0L
        if (alreadyDownloaded > 0 && tempFile.exists() &&
            tempFile.length() == alreadyDownloaded
        ) {
            startAt = alreadyDownloaded
        } else if (tempFile.exists()) {
            tempFile.delete()
        }
        // At most one restart-from-zero when the server refuses Range.
        repeat(2) { attempt ->
            try {
                val requestBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) LittleTube/1.0")
                    .header("Referer", "https://www.youtube.com/")
                if (startAt > 0) {
                    requestBuilder.header("Range", "bytes=$startAt-")
                }
                okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 416) {
                        // Range not satisfiable (file changed server-side):
                        // restart from 0 once.
                        if (attempt == 0) {
                            tempFile.delete()
                            startAt = 0
                            return@repeat
                        }
                        return EngineResult.Failed("Server refused resume")
                    }
                    if (!response.isSuccessful) {
                        return EngineResult.Failed("HTTP ${response.code}")
                    }
                    val body = response.body
                        ?: return EngineResult.Failed("Empty response")
                    if (startAt > 0 && response.code != 206) {
                        // Server ignored Range and sent the whole file:
                        // restart from 0 once, never append a full file
                        // onto a partial one.
                        if (attempt == 0) {
                            tempFile.delete()
                            startAt = 0
                            return@repeat
                        }
                        return EngineResult.Failed("Server ignored resume")
                    }
                    val total = if (body.contentLength() > 0) {
                        body.contentLength() + startAt
                    } else {
                        -1L
                    }
                    FileOutputStream(tempFile, startAt > 0).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = startAt
                            while (true) {
                                if (isCancelled()) return EngineResult.Cancelled
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                downloaded += read
                                onProgress(downloaded, total)
                            }
                        }
                    }
                }
                // Publish the finished file to the public library.
                val published = GalleryDownloader(context, okHttpClient)
                    .publishTempFile(tempFile, fileName, mimeType, isAudio, subfolder)
                tempFile.delete()
                return if (published) {
                    EngineResult.Success
                } else {
                    EngineResult.Failed("Could not save file")
                }
            } catch (e: Exception) {
                if (attempt == 0 && startAt == 0L) {
                    // One retry on a fresh (non-resumed) failure, same
                    // as a single download (v1.7.0 rule).
                    return@repeat
                }
                return EngineResult.Failed(e.message ?: "Download failed")
            }
        }
        return EngineResult.Failed("Download failed")
    }
}
