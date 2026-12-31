package com.litetube.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The queue drain worker (v1.13.0, §5): ONE worker for the whole
 * queue, started with ExistingWorkPolicy.KEEP — enqueueing more items
 * while it runs adds nothing, and a second drain never starts.
 *
 * It loops: take the next QUEUED item, resolve its streams fresh
 * (stream URLs expire, so the queue stores the page URL), download it
 * with Range resume, mark DONE, repeat until no QUEUED item is left.
 * Sequential by construction — one file at a time, never in parallel,
 * so a 1–2 GB box never downloads two files at once.
 *
 * Pause = set the item PAUSED: the engine checks the status between
 * buffer writes and aborts, keeping the partial .part file; Resume
 * sets it QUEUED again and restarts the drain. Remove deletes the
 * row, which the engine also sees as a cancel. A failed item is
 * marked FAILED with its reason and the drain moves on — one bad
 * video never blocks the other 19.
 */
class DownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val queue = DownloadQueue(applicationContext)
        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        val repository = YoutubeRepository()
        val settings = AppSettings(applicationContext)

        while (true) {
            val item = queue.load().firstOrNull { it.status == QueueStatus.QUEUED }
                ?: return Result.success()
            queue.update(item.id) { it.copy(status = QueueStatus.DOWNLOADING, speedBytesPerSec = 0) }
            // (v1.15.32) Notification-bar progress from the start.
            queue.load().firstOrNull { it.id == item.id }?.let {
                DownloadNotifications.showProgress(applicationContext, it)
            }
            // (v1.15.25) Failed attempt retries with a fresh resolve
            // from the next ladder client; parts on disk resume.
            for (attempt in 0..2) {
                if (attempt > 0) {
                    queue.update(item.id) {
                        it.copy(status = QueueStatus.DOWNLOADING, error = null, speedBytesPerSec = 0)
                    }
                }
                downloadOne(queue, repository, settings, okHttpClient, item, attempt)
                val after = queue.load().firstOrNull { it.id == item.id }
                if (after == null || after.status != QueueStatus.FAILED) break
                val err = after.error.orEmpty()
                if (err.contains("limit") || err.contains("No stream")) break
            }
            // (v1.15.32) Final failure (retries exhausted) gets a
            // notification with Resume; per-attempt failures don't.
            queue.load().firstOrNull { it.id == item.id }?.let {
                if (it.status == QueueStatus.FAILED) {
                    DownloadNotifications.showFailed(applicationContext, it)
                }
            }
        }
    }

    private suspend fun downloadOne(
        queue: DownloadQueue,
        repository: YoutubeRepository,
        settings: AppSettings,
        okHttpClient: OkHttpClient,
        item: QueueItem,
        attempt: Int = 0
    ) {
        val streams = if (attempt == 0) {
            repository.resolveStream(item.pageUrl)
        } else {
            repository.resolveStreamFresh(item.pageUrl, attempt)
        }
        if (streams == null) {
            queue.update(item.id) {
                it.copy(status = QueueStatus.FAILED, error = "Could not load video")
            }
            return
        }

        // Resolve the stream for the queued quality (fresh URLs).
        // (Phase 2) Downloads pick from progressive + direct
        // video-only + SABR streams (downloadableVideoStreams);
        // when no direct URL exists for the queued quality, the
        // SABR segment downloader takes over instead of failing
        // with "No stream for this quality".
        val downloadable = streams.downloadableVideoStreams()
        val isAudio = item.quality == DownloadQuality.AUDIO
        val isDash = item.quality.name.startsWith("DASH_")
        var isWebm = item.quality.name.startsWith("DASH_WEBM_")
        var url: String? = null
        var extension = "mp4"
        var mimeType = "video/mp4"
        var estimatedBytes = -1L
        // DASH pair, resolved here so the engine call below can use it.
        var dashAudioUrl: String? = null
        // SABR fallback state (Phase 2).
        var sabrHeight = 0
        var sabrVideoItag: Int? = null
        var sabrAudioItag: Int? = null
        var isSabrDash = false
        var isSabrAudio = false

        fun useSabrDash(
            pair: QualitySelector.DashSelection,
            height: Int,
            webm: Boolean
        ) {
            isSabrDash = true
            isWebm = webm
            sabrHeight = height
            sabrVideoItag = pair.video.itag
            sabrAudioItag = pair.audio.itag
            extension = if (webm) "webm" else "mp4"
            mimeType = if (webm) "video/webm" else "video/mp4"
            estimatedBytes = QualitySelector.estimateDashSizeBytes(
                pair.video, pair.audio, streams.durationSeconds
            )
        }

        if (isAudio) {
            // (v1.15.29) The exact audio row the user picked in the
            // sheet wins; best-audio is the fallback (playlist
            // rows carry audioItag -1).
            val audio = streams.audioStreams.firstOrNull {
                it.itag == item.audioItag && !it.url.isNullOrBlank()
            } ?: QualitySelector.selectAudio(
                streams.audioStreams.filter { !it.url.isNullOrBlank() }
            )
            if (audio != null) {
                url = audio.url
                extension = QualitySelector.audioExtension(audio)
                mimeType = QualitySelector.audioMimeType(extension)
                estimatedBytes = QualitySelector.estimateAudioSizeBytes(
                    audio, streams.durationSeconds
                )
            } else {
                val sabrAudio = streams.audioStreams.firstOrNull {
                    it.itag == item.audioItag
                } ?: QualitySelector.selectSabrAudio(
                    streams.audioStreams
                )
                if (sabrAudio != null) {
                    isSabrAudio = true
                    sabrAudioItag = sabrAudio.itag
                    extension = QualitySelector.audioExtension(sabrAudio)
                    mimeType = QualitySelector.audioMimeType(extension)
                    estimatedBytes = QualitySelector.estimateAudioSizeBytes(
                        sabrAudio, streams.durationSeconds
                    )
                }
            }
        } else if (isDash) {
            // DASH pair (v1.13.2): real 1080p/1440p MP4, or (v1.13.10)
            // 1080p/1440p/2160p WebM — VP9 video + Opus audio, the only
            // HD+ download path on VP9-only videos.
            val wantedHeight =
                item.quality.name.substringAfterLast('_').toIntOrNull() ?: 1080
            val dash = if (isWebm) {
                QualitySelector.selectDashWebm(
                    downloadable, streams.audioStreams, wantedHeight
                )
            } else {
                QualitySelector.selectDash(
                    downloadable, streams.audioStreams, wantedHeight
                )
            }
            if (dash != null) {
                url = dash.video.url
                dashAudioUrl = dash.audio.url
                extension = if (isWebm) "webm" else "mp4"
                mimeType = if (isWebm) "video/webm" else "video/mp4"
                estimatedBytes = QualitySelector.estimateDashSizeBytes(
                    dash.video, dash.audio, streams.durationSeconds
                )
            } else {
                // No direct pair: SABR pair at the same height,
                // requested container family first.
                val sabr = QualitySelector.selectSabrDash(
                    downloadable, streams.audioStreams, wantedHeight, isWebm
                )?.let { it to isWebm }
                    ?: QualitySelector.selectSabrDash(
                        downloadable, streams.audioStreams, wantedHeight, !isWebm
                    )?.let { it to !isWebm }
                if (sabr != null) {
                    useSabrDash(sabr.first, wantedHeight, sabr.second)
                }
            }
        } else {
            val video = QualitySelector.selectVideo(
                streams.videoStreams, item.quality
            )
            if (video?.stream?.url.isNullOrBlank()) {
                // SABR-only video queued at a progressive quality
                // (e.g. playlist BEST): take the best SABR pair at
                // or below the requested cap instead of failing.
                val cap = when (item.quality) {
                    DownloadQuality.P1080 -> 1080
                    DownloadQuality.P720 -> 720
                    DownloadQuality.P480 -> 480
                    DownloadQuality.P360 -> 360
                    DownloadQuality.P144 -> 144
                    else -> 2160
                }
                for (height in listOf(2160, 1440, 1080, 720, 480, 360)) {
                    if (height > cap) continue
                    val sabr = QualitySelector.selectSabrDash(
                        downloadable, streams.audioStreams, height, webm = false
                    )?.let { it to false }
                        ?: QualitySelector.selectSabrDash(
                            downloadable, streams.audioStreams, height, webm = true
                        )?.let { it to true }
                    if (sabr != null) {
                        useSabrDash(sabr.first, height, sabr.second)
                        break
                    }
                }
            } else {
                url = video!!.stream.url
                extension = QualitySelector.videoExtension(video.stream)
                mimeType = QualitySelector.videoMimeType(extension)
                estimatedBytes = QualitySelector.estimateVideoSizeBytes(
                    video.stream, streams.durationSeconds
                )
            }
        }
        val hasDirect = !url.isNullOrBlank() &&
            (!isDash || !dashAudioUrl.isNullOrBlank())
        if (!hasDirect && !isSabrDash && !isSabrAudio) {
            queue.update(item.id) {
                it.copy(
                    status = QueueStatus.FAILED,
                    error = "No stream for this quality"
                )
            }
            return
        }
        // Per-item size gate (§5): the same Settings limit a single
        // download obeys (WiFi-only is a WorkManager constraint at
        // enqueue time; the size limit needs the estimate, so it is
        // checked here). An unknown size never blocks.
        when (val gate = settings.checkDownload(
            estimatedBytes, settings.currentNetworkType()
        )) {
            is DownloadGate.BlockedSizeLimit -> {
                queue.update(item.id) {
                    it.copy(
                        status = QueueStatus.FAILED,
                        error = "Over the ${gate.limitBytes / (1024L * 1024L)} MB limit"
                    )
                }
                return
            }
            else -> Unit // Allowed (or WiFi-only, already constrained)
        }

        // (v1.15.29) Sheet rename rides the queue row; blank = title.
        val fileName = QualitySelector.fileNameFor(
            streams.title, item.fileNameOverride.ifBlank { null }, extension
        )
        queue.update(item.id) { it.copy(fileName = fileName) }

        // Throttled progress writes: every ~2 s or 5% of the total,
        // so the SharedPreferences JSON is not rewritten per buffer.
        // Shared by both engine calls below (single file and DASH).
        var lastPersistedBytes = item.bytesDownloaded
        var lastPersistedAt = 0L
        // (v1.15.29) Speed sample state: previous persisted point +
        // EMA-smoothed bytes/sec, written in the same throttled
        // queue update (no extra JSON write). The first sample is
        // skipped — resumed .part bytes would spike it — and a
        // sample needs >=1s so the 5% throttle on a fast network
        // cannot produce a wild reading.
        var speedPrevBytes = -1L
        var speedPrevAt = 0L
        var speedEma = 0L
        val reportProgress: (downloaded: Long, total: Long) -> Unit =
            { downloaded, total ->
                val now = System.currentTimeMillis()
                val fivePercent = if (total > 0) total / 20 else Long.MAX_VALUE
                // (v1.15.30) 1 s cadence so the speed reading
                // appears quickly and tracks the network; the
                // screenshot's 0 B/s was the first sample only.
                if (downloaded - lastPersistedBytes >= fivePercent ||
                    now - lastPersistedAt >= 1000
                ) {
                    lastPersistedBytes = downloaded
                    lastPersistedAt = now
                    if (speedPrevBytes >= 0 && now - speedPrevAt >= 500) {
                        val instant = ((downloaded - speedPrevBytes) * 1000 /
                            (now - speedPrevAt)).coerceAtLeast(0)
                        speedEma = if (speedEma == 0L) instant
                        else (speedEma + instant) / 2
                    }
                    speedPrevBytes = downloaded
                    speedPrevAt = now
                    val speed = speedEma
                    queue.update(item.id) {
                        it.copy(
                            bytesDownloaded = downloaded,
                            totalBytes = total,
                            speedBytesPerSec = speed
                        )
                    }
                    // (v1.15.32) Same 1 s cadence updates the
                    // notification bar. Only while still
                    // DOWNLOADING — a just-tapped Pause must not
                    // be overwritten by a progress notification.
                    queue.load().firstOrNull { it.id == item.id }?.let {
                        if (it.status == QueueStatus.DOWNLOADING) {
                            DownloadNotifications.showProgress(
                                applicationContext, it
                            )
                        }
                    }
                }
            }
        // Pause / remove while downloading: the row's status changes
        // (or the row disappears), and the engine aborts at the next
        // buffer, keeping the .part file.
        val isCancelled: () -> Boolean = {
            val current = queue.load().firstOrNull { it.id == item.id }
            current == null || current.status != QueueStatus.DOWNLOADING
        }
        val result = withContext(Dispatchers.IO) {
            if (isSabrDash) {
                lastPersistedBytes = 0L
                SabrDownloader.downloadDash(
                    context = applicationContext,
                    streams = streams,
                    wantedHeight = sabrHeight,
                    webm = isWebm,
                    videoItag = sabrVideoItag,
                    audioItag = sabrAudioItag,
                    fileName = fileName,
                    mimeType = mimeType,
                    subfolder = item.subfolder,
                    estimatedBytes = estimatedBytes,
                    onProgress = reportProgress,
                    isCancelled = isCancelled
                )
            } else if (isSabrAudio) {
                lastPersistedBytes = 0L
                SabrDownloader.downloadAudio(
                    context = applicationContext,
                    streams = streams,
                    audioItag = sabrAudioItag,
                    fileName = fileName,
                    mimeType = mimeType,
                    subfolder = item.subfolder,
                    estimatedBytes = estimatedBytes,
                    onProgress = reportProgress,
                    isCancelled = isCancelled
                )
            } else if (isDash) {
                // DASH parts resume from the part files on disk, not
                // from the stored byte count — report from 0 so the
                // combined progress persists from the first buffer.
                lastPersistedBytes = 0L
                DownloadEngine.downloadDash(
                    context = applicationContext,
                    okHttpClient = okHttpClient,
                    videoUrl = url!!,
                    audioUrl = dashAudioUrl!!,
                    fileName = fileName,
                    mimeType = mimeType,
                    subfolder = item.subfolder,
                    onProgress = reportProgress,
                    isCancelled = isCancelled,
                    outputFormat = if (isWebm) {
                        android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                    } else {
                        android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                    }
                )
            } else {
                DownloadEngine.download(
                    context = applicationContext,
                    okHttpClient = okHttpClient,
                    url = url!!,
                    fileName = fileName,
                    mimeType = mimeType,
                    isAudio = isAudio,
                    subfolder = item.subfolder,
                    alreadyDownloaded = item.bytesDownloaded,
                    onProgress = reportProgress,
                    isCancelled = isCancelled
                )
            }
        }

        when (result) {
            is DownloadEngine.EngineResult.Success -> {
                // Actual published name (container fallback may
                // have changed the extension — Phase 2).
                val actualFileName = result.fileName ?: fileName
                queue.update(item.id) {
                    it.copy(
                        status = QueueStatus.DONE,
                        fileName = actualFileName,
                        bytesDownloaded = it.totalBytes.coerceAtLeast(it.bytesDownloaded),
                        error = null,
                        speedBytesPerSec = 0
                    )
                }
                // The finished file joins the local download index
                // (§2), so My Files and the index agree.
                queue.load().firstOrNull { it.id == item.id }?.let {
                    DownloadNotifications.showComplete(applicationContext, it)
                }
                DownloadIndex(applicationContext).record(
                    pageUrl = item.pageUrl,
                    title = streams.title,
                    fileName = actualFileName,
                    isAudio = isAudio
                )
            }
            is DownloadEngine.EngineResult.Cancelled -> {
                // Paused or removed mid-download: leave the row as the
                // user set it (PAUSED keeps its bytes for resume).
                queue.update(item.id) {
                    if (it.status == QueueStatus.DOWNLOADING) {
                        it.copy(status = QueueStatus.PAUSED, speedBytesPerSec = 0)
                    } else {
                        it.copy(speedBytesPerSec = 0)
                    }
                }
                // (v1.15.32) Paused stays in the notification bar
                // with Resume; removed row = no notification.
                val current = queue.load().firstOrNull { it.id == item.id }
                if (current != null && current.status == QueueStatus.PAUSED) {
                    DownloadNotifications.showProgress(
                        applicationContext, current
                    )
                } else if (current == null) {
                    DownloadNotifications.cancel(applicationContext, item.id)
                }
            }
            is DownloadEngine.EngineResult.Failed -> {
                // Error names the quality tried (v1.15.22).
                val qualityLabel = when {
                    isAudio -> "Audio"
                    isDash -> item.quality.name.substringAfterLast('_') + "p" +
                        if (isWebm) " WebM" else " MP4"
                    else -> item.quality.name
                }
                queue.update(item.id) {
                    it.copy(
                        status = QueueStatus.FAILED,
                        error = "$qualityLabel: ${result.reason}",
                        speedBytesPerSec = 0
                    )
                }
            }
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "litetube_download_queue"

        /** Starts the drain worker. (v1.15.32) APPEND_OR_REPLACE,
         *  not KEEP: with KEEP, a Resume tapped in the moment the
         *  old drain had finished its loop but WorkManager had not
         *  marked it complete was silently discarded and the item
         *  stayed QUEUED forever. Appended work runs after the
         *  current drain, so downloads stay sequential; a chained
         *  run that finds nothing QUEUED exits at once. The
         *  WiFi-only Settings gate is a constraint here, so the
         *  work waits for WiFi instead of failing on mobile. */
        fun enqueueDrainWork(context: Context, wifiOnly: Boolean) {
            val constraints = androidx.work.Constraints.Builder().apply {
                if (wifiOnly) {
                    setRequiredNetworkType(androidx.work.NetworkType.UNMETERED)
                }
            }.build()
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).beginUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            ).enqueue()
        }
    }
}
