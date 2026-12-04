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
            queue.update(item.id) { it.copy(status = QueueStatus.DOWNLOADING) }
            downloadOne(queue, repository, settings, okHttpClient, item)
        }
    }

    private suspend fun downloadOne(
        queue: DownloadQueue,
        repository: YoutubeRepository,
        settings: AppSettings,
        okHttpClient: OkHttpClient,
        item: QueueItem
    ) {
        val streams = repository.resolveStream(item.pageUrl)
        if (streams == null) {
            queue.update(item.id) {
                it.copy(status = QueueStatus.FAILED, error = "Could not load video")
            }
            return
        }

        // Resolve the stream for the queued quality (fresh URLs).
        val isAudio = item.quality == DownloadQuality.AUDIO
        val isDash = item.quality == DownloadQuality.DASH_1080 ||
            item.quality == DownloadQuality.DASH_1440 ||
            item.quality == DownloadQuality.DASH_2160 ||
            item.quality == DownloadQuality.DASH_WEBM_1080 ||
            item.quality == DownloadQuality.DASH_WEBM_1440 ||
            item.quality == DownloadQuality.DASH_WEBM_2160
        val isWebm = item.quality == DownloadQuality.DASH_WEBM_1080 ||
            item.quality == DownloadQuality.DASH_WEBM_1440 ||
            item.quality == DownloadQuality.DASH_WEBM_2160
        val url: String?
        val extension: String
        val mimeType: String
        val estimatedBytes: Long
        // DASH pair, resolved here so the engine call below can use it.
        var dashAudioUrl: String? = null
        if (isAudio) {
            val audio = QualitySelector.selectAudio(streams.audioStreams)
            url = audio?.url
            extension = if (audio != null) QualitySelector.audioExtension(audio) else "m4a"
            mimeType = QualitySelector.audioMimeType(extension)
            estimatedBytes = if (audio != null) {
                QualitySelector.estimateAudioSizeBytes(audio, streams.durationSeconds)
            } else {
                -1L
            }
        } else if (isDash) {
            // DASH pair (v1.13.2): real 1080p/1440p MP4, or (v1.13.10)
            // 1080p/1440p/2160p WebM — VP9 video + Opus audio, the only
            // HD+ download path on VP9-only videos. Either half
            // missing means no honest download at this height.
            val wantedHeight = when (item.quality) {
                DownloadQuality.DASH_1440 -> 1440
                DownloadQuality.DASH_2160 -> 2160
                DownloadQuality.DASH_WEBM_1080 -> 1080
                DownloadQuality.DASH_WEBM_1440 -> 1440
                DownloadQuality.DASH_WEBM_2160 -> 2160
                else -> 1080
            }
            val dash = if (isWebm) {
                QualitySelector.selectDashWebm(
                    streams.videoStreams, streams.audioStreams, wantedHeight
                )
            } else {
                QualitySelector.selectDash(
                    streams.videoStreams, streams.audioStreams, wantedHeight
                )
            }
            url = dash?.video?.url
            dashAudioUrl = dash?.audio?.url
            extension = if (isWebm) "webm" else "mp4"
            mimeType = if (isWebm) "video/webm" else "video/mp4"
            estimatedBytes = if (dash != null) {
                QualitySelector.estimateDashSizeBytes(
                    dash.video, dash.audio, streams.durationSeconds
                )
            } else {
                -1L
            }
        } else {
            val video = QualitySelector.selectVideo(streams.videoStreams, item.quality)
            url = video?.stream?.url
            extension = if (video != null) {
                QualitySelector.videoExtension(video.stream)
            } else {
                "mp4"
            }
            mimeType = QualitySelector.videoMimeType(extension)
            estimatedBytes = if (video != null) {
                QualitySelector.estimateVideoSizeBytes(video.stream, streams.durationSeconds)
            } else {
                -1L
            }
        }
        if (url.isNullOrBlank() || (isDash && dashAudioUrl.isNullOrBlank())) {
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

        val fileName = QualitySelector.fileNameFor(streams.title, null, extension)
        queue.update(item.id) { it.copy(fileName = fileName) }

        // Throttled progress writes: every ~2 s or 5% of the total,
        // so the SharedPreferences JSON is not rewritten per buffer.
        // Shared by both engine calls below (single file and DASH).
        var lastPersistedBytes = item.bytesDownloaded
        var lastPersistedAt = 0L
        val reportProgress: (downloaded: Long, total: Long) -> Unit =
            { downloaded, total ->
                val now = System.currentTimeMillis()
                val fivePercent = if (total > 0) total / 20 else Long.MAX_VALUE
                if (downloaded - lastPersistedBytes >= fivePercent ||
                    now - lastPersistedAt >= 2000
                ) {
                    lastPersistedBytes = downloaded
                    lastPersistedAt = now
                    queue.update(item.id) {
                        it.copy(bytesDownloaded = downloaded, totalBytes = total)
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
            if (isDash) {
                // DASH parts resume from the part files on disk, not
                // from the stored byte count — report from 0 so the
                // combined progress persists from the first buffer.
                lastPersistedBytes = 0L
                DownloadEngine.downloadDash(
                    context = applicationContext,
                    okHttpClient = okHttpClient,
                    videoUrl = url,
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
                    url = url,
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
                queue.update(item.id) {
                    it.copy(
                        status = QueueStatus.DONE,
                        bytesDownloaded = it.totalBytes.coerceAtLeast(it.bytesDownloaded),
                        error = null
                    )
                }
                // The finished file joins the local download index
                // (§2), so My Files and the index agree.
                DownloadIndex(applicationContext).record(
                    pageUrl = item.pageUrl,
                    title = streams.title,
                    fileName = fileName,
                    isAudio = isAudio
                )
            }
            is DownloadEngine.EngineResult.Cancelled -> {
                // Paused or removed mid-download: leave the row as the
                // user set it (PAUSED keeps its bytes for resume).
                queue.update(item.id) {
                    if (it.status == QueueStatus.DOWNLOADING) {
                        it.copy(status = QueueStatus.PAUSED)
                    } else {
                        it
                    }
                }
            }
            is DownloadEngine.EngineResult.Failed -> {
                queue.update(item.id) {
                    it.copy(status = QueueStatus.FAILED, error = result.reason)
                }
            }
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "litetube_download_queue"

        /** Starts the drain worker (KEEP: a running drain is left
         *  alone). The WiFi-only Settings gate is a constraint here,
         *  so the work waits for WiFi instead of failing on mobile. */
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
                ExistingWorkPolicy.KEEP,
                request
            ).enqueue()
        }
    }
}
