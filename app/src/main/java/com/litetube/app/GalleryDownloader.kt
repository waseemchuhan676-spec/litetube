package com.litetube.app

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Running(val percent: Int) : DownloadState
    data class Done(val fileName: String, val actualQuality: String) : DownloadState
    data class Failed(val reason: String) : DownloadState
}

/**
 * Downloads into the PUBLIC media library so the file shows up immediately
 * in the Gallery, VLC and other players — not into an encrypted app cache.
 *
 * Two storage paths, split exactly where Android split them:
 * - API 29+ (scoped storage): MediaStore insert with RELATIVE_PATH and the
 *   IS_PENDING flag, streamed through OkHttp. DownloadManager cannot target
 *   a MediaStore Uri, so OkHttp does the copy here. The file becomes
 *   visible the moment IS_PENDING is cleared — no MediaScanner call needed.
 * - API 21–28 (legacy): DownloadManager into the public Movies/Music
 *   directory, then MediaScannerConnection.scanFile() on completion so the
 *   file is indexed immediately.
 *
 * Download reliability (v1.7.0): the file request carries a browser-like
 * User-Agent + YouTube Referer (a bare OkHttp request is what Google's
 * servers abort mid-stream — "Software caused connection abort"), the
 * client allows slow networks (60 s read timeout instead of OkHttp's
 * 10 s default), and a failed download retries once automatically.
 */
class GalleryDownloader(
    private val context: Context,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
) {

    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    /** The user's download subfolder (Settings, v1.5.0): "LittleTube"
     *  by default, "Videos", or "" for no subfolder. The getter only
     *  ever returns one of those three, so the paths below are safe. */
    private val settings = AppSettings(context)

    suspend fun downloadVideo(
        title: String,
        streamUrl: String,
        actualLabel: String,
        extension: String,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null,
        refreshUrl: (suspend (Int) -> String?)? = null
    ) {
        val fileName = QualitySelector.fileNameFor(title, fileNameOverride, extension)
        val mime = QualitySelector.videoMimeType(extension)
        download(
            streamUrl = streamUrl,
            fileName = fileName,
            mimeType = mime,
            isAudio = false,
            actualQuality = actualLabel,
            subfolderOverride = subfolderOverride,
            refreshUrl = refreshUrl
        )
    }

    suspend fun downloadAudio(
        title: String,
        streamUrl: String,
        extension: String,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null,
        refreshUrl: (suspend (Int) -> String?)? = null
    ) {
        val fileName = QualitySelector.fileNameFor(title, fileNameOverride, extension)
        val mime = QualitySelector.audioMimeType(extension)
        download(
            streamUrl = streamUrl,
            fileName = fileName,
            mimeType = mime,
            isAudio = true,
            actualQuality = "Audio",
            subfolderOverride = subfolderOverride,
            refreshUrl = refreshUrl
        )
    }

    /** DASH download (v1.13.2): a 1080p/1440p MP4 — video-only +
     *  AAC audio, muxed into one file by DownloadEngine, then
     *  published the same way as a single download. (v1.13.10:
     *  [extension]/[mimeType]/[outputFormat] select the container —
     *  "mp4"/"video/mp4"/MPEG_4 for AVC+AAC, "webm"/"video/webm"/WEBM
     *  for VP9+Opus — so VP9-only videos get real 1080p/1440p/2160p
     *  downloads too.) The state flow mirrors download(): one
     *  automatic retry (the engine keeps finished parts across the
     *  retry, so it resumes instead of restarting), and only the last
     *  error is reported. */
    suspend fun downloadDashVideo(
        title: String,
        videoUrl: String,
        audioUrl: String,
        actualLabel: String,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null,
        extension: String = "mp4",
        mimeType: String = "video/mp4",
        outputFormat: Int = android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        refreshUrls: (suspend (Int) -> Pair<String, String>?)? = null
    ) {
        val fileName = QualitySelector.fileNameFor(title, fileNameOverride, extension)
        val sub = subfolderOverride ?: settings.downloadSubfolder
        _state.value = DownloadState.Running(0)
        var lastError: Exception? = null
        var currentVideoUrl = videoUrl
        var currentAudioUrl = audioUrl
        repeat(3) { attempt ->
            try {
                if (attempt > 0) {
                    // Fresh URLs from the next ladder client; parts
                    // on disk resume (v1.15.25).
                    refreshUrls?.invoke(attempt)?.let {
                        currentVideoUrl = it.first
                        currentAudioUrl = it.second
                    }
                }
                // (v1.15.27) IO dispatcher: this was the one download
                // path missing it — called from lifecycleScope (Main),
                // the engine's first OkHttp execute() threw
                // NetworkOnMainThreadException at 0.0 MB, so every
                // direct DASH (1080p+) download failed instantly.
                val result = withContext(Dispatchers.IO) {
                    DownloadEngine.downloadDash(
                        context = context,
                        okHttpClient = okHttpClient,
                        videoUrl = currentVideoUrl,
                        audioUrl = currentAudioUrl,
                        fileName = fileName,
                        mimeType = mimeType,
                        subfolder = sub,
                        onProgress = { downloaded, total ->
                            if (total > 0) {
                                _state.value = DownloadState.Running(
                                    (downloaded * 100 / total).toInt()
                                        .coerceIn(0, 100)
                                )
                            }
                        },
                        outputFormat = outputFormat
                    )
                }
                when (result) {
                    is DownloadEngine.EngineResult.Success -> {
                        _state.value = DownloadState.Done(fileName, actualLabel)
                        return
                    }
                    DownloadEngine.EngineResult.Cancelled -> {
                        // Single downloads have no pause: a cancel here
                        // means the activity went away mid-download.
                        _state.value = DownloadState.Failed("Download cancelled")
                        return
                    }
                    is DownloadEngine.EngineResult.Failed -> {
                        lastError = IllegalStateException(result.reason)
                        if (attempt < 2) _state.value = DownloadState.Running(0)
                    }
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) _state.value = DownloadState.Running(0)
            }
        }
        _state.value = DownloadState.Failed(lastError?.message ?: "Download failed")
    }

    /** SABR DASH download (Phase 2): same state-flow contract as
     *  [downloadDashVideo] — Running %, Done, Failed, one automatic
     *  retry — but the segments come from the SABR session
     *  (SabrDownloader) because the streams have no URL. The retry
     *  resumes from the saved segment state instead of restarting. */
    suspend fun downloadSabrDashVideo(
        streams: StreamSet,
        wantedHeight: Int,
        webm: Boolean,
        videoItag: Int?,
        audioItag: Int?,
        actualLabel: String,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null,
        extension: String = "mp4",
        mimeType: String = "video/mp4",
        estimatedBytes: Long = -1L,
        refreshStreams: (suspend (Int) -> StreamSet?)? = null
    ) {
        val fileName = QualitySelector.fileNameFor(
            streams.title, fileNameOverride, extension
        )
        val sub = subfolderOverride ?: settings.downloadSubfolder
        _state.value = DownloadState.Running(0)
        var lastError: Exception? = null
        var currentStreams = streams
        repeat(3) { attempt ->
            try {
                if (attempt > 0) {
                    refreshStreams?.invoke(attempt)?.let { currentStreams = it }
                }
                val result = withContext(Dispatchers.IO) {
                    SabrDownloader.downloadDash(
                        context = context,
                        streams = currentStreams,
                        wantedHeight = wantedHeight,
                        webm = webm,
                        videoItag = videoItag,
                        audioItag = audioItag,
                        fileName = fileName,
                        mimeType = mimeType,
                        subfolder = sub,
                        estimatedBytes = estimatedBytes,
                        onProgress = { downloaded, total ->
                            if (total > 0) {
                                _state.value = DownloadState.Running(
                                    (downloaded * 100 / total).toInt()
                                        .coerceIn(0, 100)
                                )
                            }
                        }
                    )
                }
                when (result) {
                    is DownloadEngine.EngineResult.Success -> {
                        _state.value = DownloadState.Done(
                            result.fileName ?: fileName, actualLabel
                        )
                        return
                    }
                    DownloadEngine.EngineResult.Cancelled -> {
                        _state.value = DownloadState.Failed("Download cancelled")
                        return
                    }
                    is DownloadEngine.EngineResult.Failed -> {
                        lastError = IllegalStateException(result.reason)
                        if (attempt < 2) _state.value = DownloadState.Running(0)
                    }
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) _state.value = DownloadState.Running(0)
            }
        }
        _state.value = DownloadState.Failed(lastError?.message ?: "Download failed")
    }

    /** SABR audio-only download (Phase 2): no direct audio URL
     *  exists, so segments come from the SABR session. Same
     *  state-flow contract and resume-on-retry as above. */
    suspend fun downloadSabrAudio(
        streams: StreamSet,
        audioItag: Int?,
        extension: String,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null,
        estimatedBytes: Long = -1L,
        refreshStreams: (suspend (Int) -> StreamSet?)? = null
    ) {
        val fileName = QualitySelector.fileNameFor(
            streams.title, fileNameOverride, extension
        )
        val sub = subfolderOverride ?: settings.downloadSubfolder
        _state.value = DownloadState.Running(0)
        var lastError: Exception? = null
        var currentStreams = streams
        repeat(3) { attempt ->
            try {
                if (attempt > 0) {
                    refreshStreams?.invoke(attempt)?.let { currentStreams = it }
                }
                val result = withContext(Dispatchers.IO) {
                    SabrDownloader.downloadAudio(
                        context = context,
                        streams = currentStreams,
                        audioItag = audioItag,
                        fileName = fileName,
                        mimeType = QualitySelector.audioMimeType(extension),
                        subfolder = sub,
                        estimatedBytes = estimatedBytes,
                        onProgress = { downloaded, total ->
                            if (total > 0) {
                                _state.value = DownloadState.Running(
                                    (downloaded * 100 / total).toInt()
                                        .coerceIn(0, 100)
                                )
                            }
                        }
                    )
                }
                when (result) {
                    is DownloadEngine.EngineResult.Success -> {
                        _state.value = DownloadState.Done(
                            result.fileName ?: fileName, "Audio"
                        )
                        return
                    }
                    DownloadEngine.EngineResult.Cancelled -> {
                        _state.value = DownloadState.Failed("Download cancelled")
                        return
                    }
                    is DownloadEngine.EngineResult.Failed -> {
                        lastError = IllegalStateException(result.reason)
                        if (attempt < 2) _state.value = DownloadState.Running(0)
                    }
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) _state.value = DownloadState.Running(0)
            }
        }
        _state.value = DownloadState.Failed(lastError?.message ?: "Download failed")
    }

    /** Publishes an already-downloaded temp file into the public
     *  library (v1.13.0, §5): the queue engine downloads to cache
     *  with Range resume, then hands the finished file here — the same
     *  MediaStore / public-dir paths a single download uses, so queued
     *  files land in exactly the same folders. Returns true on success.
     *  Does NOT touch the download state flow. */
    fun publishTempFile(
        tempFile: File,
        fileName: String,
        mimeType: String,
        isAudio: Boolean,
        subfolder: String
    ): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = if (isAudio) {
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                val baseDir = if (isAudio) {
                    Environment.DIRECTORY_MUSIC
                } else {
                    Environment.DIRECTORY_MOVIES
                }
                val relativePath = if (subfolder.isEmpty()) {
                    baseDir
                } else {
                    "$baseDir/$subfolder"
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: return false
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        tempFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: run {
                        resolver.delete(uri, null, null)
                        return false
                    }
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }.let { doneValues ->
                        resolver.update(uri, doneValues, null, null)
                    }
                    true
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    false
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        if (isAudio) {
                            Environment.DIRECTORY_MUSIC
                        } else {
                            Environment.DIRECTORY_MOVIES
                        }
                    ),
                    subfolder
                )
                if (!dir.exists()) dir.mkdirs()
                val dest = File(dir, fileName)
                tempFile.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(
                    context, arrayOf(dest.absolutePath), arrayOf(mimeType), null
                )
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Downloads a subtitle track next to the video (v1.13.0, §6b).
     *  Returns true only when the server returned real caption text:
     *  an empty or header-only file is a failure, never a "saved"
     *  subtitle (VidMate's own test saved an empty caption file —
     *  this must not). The file is "$title.$language.vtt" in the same
     *  folder as the video. Does NOT touch the shared download state
     *  flow — the caller reports the result with its own toast. */
    suspend fun downloadSubtitle(
        title: String,
        subtitleUrl: String,
        languageCode: String
    ): Boolean {
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(subtitleUrl)
                    .header("User-Agent", YoutubeHeaders.USER_AGENT)
                    .header("Origin", YoutubeHeaders.ORIGIN)
                    .header("Referer", YoutubeHeaders.REFERER)
                    .build()
                val text = okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext false
                    response.body?.string().orEmpty()
                }
                // Real captions carry timed cues ("-->"); an empty or
                // header-only file is not a subtitle.
                if (text.trim().length < 100 || !text.contains("-->")) return@withContext false
                val fileName =
                    "${QualitySelector.safeFileName(title)}.$languageCode.vtt"
                val sub = settings.downloadSubfolder
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val relativePath = if (sub.isEmpty()) {
                        Environment.DIRECTORY_MOVIES
                    } else {
                        "${Environment.DIRECTORY_MOVIES}/$sub"
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/vtt")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                    ) ?: return@withContext false
                    try {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(text.toByteArray(Charsets.UTF_8))
                        } ?: run {
                            context.contentResolver.delete(uri, null, null)
                            return@withContext false
                        }
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }.let { done ->
                            context.contentResolver.update(uri, done, null, null)
                        }
                        true
                    } catch (e: Exception) {
                        context.contentResolver.delete(uri, null, null)
                        false
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                        sub
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, fileName)
                    file.writeText(text, Charsets.UTF_8)
                    MediaScannerConnection.scanFile(
                        context, arrayOf(file.absolutePath), arrayOf("text/vtt"), null
                    )
                    true
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun download(
        streamUrl: String,
        fileName: String,
        mimeType: String,
        isAudio: Boolean,
        actualQuality: String,
        subfolderOverride: String? = null,
        refreshUrl: (suspend (Int) -> String?)? = null
    ) {
        _state.value = DownloadState.Running(0)
        // One automatic retry (v1.7.0): on a slow or flaky network the
        // first attempt can abort mid-stream ("Software caused connection
        // abort"). The failed attempt's partial file is already deleted
        // by the path below, so the retry starts clean. Two attempts
        // max — never an endless loop. Only the last error is reported.
        var lastError: Exception? = null
        // Per-download folder override (v1.13.0, §3): the sheet's choice
        // for this download only; null means the Settings value.
        val sub = subfolderOverride ?: settings.downloadSubfolder
        var currentUrl = streamUrl
        repeat(3) { attempt ->
            try {
                if (attempt > 0) {
                    refreshUrl?.invoke(attempt)?.let { currentUrl = it }
                }
                // (v1.15.19) Chunked engine path for single downloads
                // too: one long GET to googlevideo throttles/aborts,
                // so the sheet showed resolutions but no file arrived.
                val result = withContext(Dispatchers.IO) {
                    DownloadEngine.download(
                        context = context,
                        okHttpClient = okHttpClient,
                        url = currentUrl,
                        fileName = fileName,
                        mimeType = mimeType,
                        isAudio = isAudio,
                        subfolder = sub,
                        alreadyDownloaded = 0L,
                        onProgress = { downloaded, total ->
                            if (total > 0) {
                                _state.value = DownloadState.Running(
                                    (downloaded * 100 / total).toInt()
                                        .coerceIn(0, 100)
                                )
                            }
                        }
                    )
                }
                when (result) {
                    is DownloadEngine.EngineResult.Success -> {
                        _state.value = DownloadState.Done(fileName, actualQuality)
                        return
                    }
                    DownloadEngine.EngineResult.Cancelled ->
                        throw IllegalStateException("Download cancelled")
                    is DownloadEngine.EngineResult.Failed ->
                        throw IllegalStateException(result.reason)
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) _state.value = DownloadState.Running(0)
            }
        }
        _state.value = DownloadState.Failed(lastError?.message ?: "Download failed")
    }

    // ---- API 29+: MediaStore + OkHttp streaming copy ----

    private suspend fun downloadViaMediaStore(
        streamUrl: String,
        fileName: String,
        mimeType: String,
        isAudio: Boolean,
        subfolder: String
    ) {
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val collection = if (isAudio) {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val sub = subfolder
            val relativePath = if (isAudio) {
                if (sub.isEmpty()) {
                    Environment.DIRECTORY_MUSIC
                } else {
                    "${Environment.DIRECTORY_MUSIC}/$sub"
                }
            } else {
                if (sub.isEmpty()) {
                    Environment.DIRECTORY_MOVIES
                } else {
                    "${Environment.DIRECTORY_MOVIES}/$sub"
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            try {
                // Browser-like headers (v1.7.0): Google's servers abort
                // bare OkHttp file requests mid-stream; the same
                // User-Agent the thumbnails already use, plus Referer.
                val request = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", YoutubeHeaders.USER_AGENT)
                    .header("Origin", YoutubeHeaders.ORIGIN)
                    .header("Referer", YoutubeHeaders.REFERER)
                    .build()
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IllegalStateException("Empty response")
                    val total = body.contentLength()
                    resolver.openOutputStream(uri)?.use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    _state.value =
                                        DownloadState.Running((downloaded * 100 / total).toInt())
                                }
                            }
                        }
                    } ?: throw IllegalStateException("Cannot open output stream")
                }
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }.let { doneValues ->
                    resolver.update(uri, doneValues, null, null)
                }
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
    }

    // ---- API 21–28: DownloadManager + MediaScanner ----

    /**
     * (Phase 2) API 24–28 path, now honest: the old code emitted
     * Done immediately after enqueue() — before a single byte had
     * downloaded — never checked COLUMN_STATUS, and leaked the
     * receiver when the completion broadcast never matched. This
     * suspends until DownloadManager reports STATUS_SUCCESSFUL
     * (then MediaScanner indexes the file) or STATUS_FAILED (then
     * it throws with the failure reason, so download()'s one
     * automatic retry applies). The receiver is unregistered on
     * completion, failure AND coroutine cancellation.
     */
    private suspend fun downloadViaDownloadManager(
        streamUrl: String,
        fileName: String,
        mimeType: String,
        isAudio: Boolean,
        subfolder: String
    ) {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val publicDir = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val sub = subfolder
        val request = DownloadManager.Request(Uri.parse(streamUrl)).apply {
            setTitle(fileName)
            setDescription("LittleTube download")
            // Same browser-like headers as the MediaStore path (v1.7.0).
            addRequestHeader("User-Agent", YoutubeHeaders.USER_AGENT)
            addRequestHeader("Origin", YoutubeHeaders.ORIGIN)
            addRequestHeader("Referer", YoutubeHeaders.REFERER)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(
                publicDir,
                if (sub.isEmpty()) fileName else "$sub/$fileName"
            )
            setAllowedOverMetered(true)
            setAllowedOverRoaming(false)
        }
        val downloadId = manager.enqueue(request)
        suspendCancellableCoroutine { continuation ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val completedId =
                        intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                    if (completedId != downloadId) return
                    unregisterSafely(this)
                    if (!continuation.isActive) return
                    val (status, reason) = queryStatus(manager, downloadId)
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val path = queryLocalPath(manager, downloadId, isAudio, sub)
                            if (path != null) {
                                MediaScannerConnection.scanFile(
                                    context, arrayOf(path), arrayOf(mimeType), null
                                )
                            }
                            continuation.resume(Unit)
                        }
                        DownloadManager.STATUS_FAILED -> {
                            continuation.resumeWithException(
                                IllegalStateException(
                                    "Download failed (reason $reason)"
                                )
                            )
                        }
                        else -> {
                            // Broadcast fired but the row is not in a
                            // terminal state (some firmwares): treat
                            // as failure rather than hanging forever.
                            continuation.resumeWithException(
                                IllegalStateException(
                                    "Download ended in state $status"
                                )
                            )
                        }
                    }
                }
            }
            context.registerReceiver(
                receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            )
            continuation.invokeOnCancellation {
                unregisterSafely(receiver)
                // Best effort: stop the system download too, so a
                // cancelled coroutine does not leave a file
                // downloading behind the user's back.
                try {
                    manager.remove(downloadId)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun unregisterSafely(receiver: BroadcastReceiver) {
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered — completion and cancellation
            // can race; either way it is gone now.
        }
    }

    /** (status, reason) for a DownloadManager row; (-1, -1) when
     *  the row is gone. */
    private fun queryStatus(
        manager: DownloadManager,
        downloadId: Long
    ): Pair<Int, Int> {
        manager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
            if (cursor.moveToFirst()) {
                val status = cursor.getInt(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                )
                val reason = cursor.getInt(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                )
                return status to reason
            }
        }
        return -1 to -1
    }

    private fun queryLocalPath(
        manager: DownloadManager,
        downloadId: Long,
        isAudio: Boolean,
        subfolder: String
    ): String? {
        manager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
            if (cursor.moveToFirst()) {
                val uriString = cursor.getString(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
                )
                val uri = Uri.parse(uriString)
                if (uri.scheme == "file") return uri.path
                if (uri.scheme == "content") {
                    // On some firmwares DownloadManager returns a content Uri;
                    // fall back to the well-known public path (with the
                    // per-download subfolder, v1.13.0 §3, else Settings).
                    val publicDir =
                        if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                    return File(
                        Environment.getExternalStoragePublicDirectory(publicDir),
                        subfolder
                    ).absolutePath
                }
            }
        }
        return null
    }
}
