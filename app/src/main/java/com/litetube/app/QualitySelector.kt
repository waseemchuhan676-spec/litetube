package com.litetube.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.VideoStream

enum class DownloadQuality {
    /** Best progressive stream available, whatever its height. */
    BEST, P1080, P720, P480, P360, P144, AUDIO,
    /**
     * DASH (video-only + audio-only) muxed into one MP4: real 1080p /
     * 1440p. Unlike the progressive values these are NOT single
     * streams — QualitySelector.selectDash() resolves the pair and
     * DownloadEngine.downloadDash() downloads + muxes it. (v1.13.10)
     * DASH_2160 covers the rare AVC 2160p stream (360° videos only —
     * normal videos ship 2160p as VP9, i.e. DASH_WEBM_2160).
     */
    DASH_144, DASH_240, DASH_360, DASH_480, DASH_720,
    DASH_1080, DASH_1440, DASH_2160,
    /**
     * DASH (video-only + audio-only) muxed into one WebM (v1.13.10):
     * VP9 video + Opus audio — the only 1080p/1440p/2160p download
     * path on VP9-only videos, where YouTube ships no AVC stream to
     * mux into MP4. Resolved by selectDashWebm(), muxed by
     * DashMuxer with MUXER_OUTPUT_WEBM. The file plays in LiteTube,
     * VLC and MX Player; some stock galleries thumbnail WebM less
     * nicely than MP4.
     */
    DASH_WEBM_144, DASH_WEBM_240, DASH_WEBM_360, DASH_WEBM_480,
    DASH_WEBM_720, DASH_WEBM_1080, DASH_WEBM_1440, DASH_WEBM_2160
}

/** A progressive (combined audio+video) stream plus the label to show. */
data class SelectedVideo(val stream: VideoStream, val actualLabel: String)

/**
 * Pure stream-picking logic, kept separate so it can be unit-tested without
 * Android. The honest rule that drives it:
 *
 * YouTube only ships combined (progressive) streams up to 720p for most
 * videos. 1080p is usually DASH-only (video and audio on separate streams),
 * which a single-file download cannot reproduce. So a request for 1080p
 * downloads the best progressive stream at or below 1080p and reports the
 * ACTUAL quality in the UI — never a silent 1080p file that is really 720p,
 * and never a silent video-only file.
 */
object QualitySelector {

    // (v1.13.13) "1080p60" used to parse as 108060 (all digits kept),
    // silently excluding every 60fps stream. Take only the leading digits.
    private fun heightOf(stream: VideoStream): Int =
        stream.resolution.takeWhile { it.isDigit() }.toIntOrNull() ?: 0

    /** (v1.15.36) True when the stream is H.264, or its codec is
     *  unknown (older extractor rows carry no codec — those keep
     *  the old container-only behaviour instead of vanishing).
     *  An MP4 download row must be H.264: an AV1 stream in an MP4
     *  container used to pass the extension check and win on
     *  bitrate, then lag in players without AV1 hardware decode. */
    fun isAvcOrUnknown(stream: VideoStream): Boolean {
        val codec = stream.codec?.lowercase()?.trim().orEmpty()
        return codec.isEmpty() || codec.startsWith("avc1") ||
            codec.startsWith("avc")
    }

    /** (v1.15.36) True when the stream is VP9, or codec unknown.
     *  The WebM row is labelled VP9, so AV1 must never fill it —
     *  the label would lie and AV1 lags on most phones. */
    fun isVp9OrUnknown(stream: VideoStream): Boolean {
        val codec = stream.codec?.lowercase()?.trim().orEmpty()
        return codec.isEmpty() || codec.startsWith("vp9") ||
            codec.startsWith("vp09")
    }

    fun selectVideo(streams: List<VideoStream>, wanted: DownloadQuality): SelectedVideo? {
        val progressive = streams.filter { !it.isVideoOnly }
        if (progressive.isEmpty()) return null
        if (wanted == DownloadQuality.BEST) {
            // Best available: the tallest progressive stream, no cap.
            // (Progressive streams top out at 720p for most videos, 1080p
            // for some — BEST and P1080 are usually the same file.)
            // (v1.15.36) At the same height H.264 wins over VP9/AV1:
            // a downloaded file must play smoothly in other players
            // too, and AV1 is the codec most phones decode in
            // software (the reported HV Player lag).
            val chosen = progressive.sortedWith(
                compareByDescending<VideoStream> { heightOf(it) }
                    .thenByDescending { codecRank(it) }
                    .thenByDescending { it.bitrate }
            ).firstOrNull() ?: return null
            return SelectedVideo(chosen, chosen.resolution)
        }
        val wantedHeight = when (wanted) {
            DownloadQuality.P1080 -> 1080
            DownloadQuality.P720 -> 720
            DownloadQuality.P480 -> 480
            DownloadQuality.P360 -> 360
            DownloadQuality.P144 -> 144
            // DASH qualities are not progressive streams — use
            // selectDash() / selectDashWebm() for them.
            DownloadQuality.BEST, DownloadQuality.AUDIO,
            DownloadQuality.DASH_144, DownloadQuality.DASH_240,
            DownloadQuality.DASH_360, DownloadQuality.DASH_480,
            DownloadQuality.DASH_720, DownloadQuality.DASH_1080,
            DownloadQuality.DASH_1440, DownloadQuality.DASH_2160,
            DownloadQuality.DASH_WEBM_144, DownloadQuality.DASH_WEBM_240,
            DownloadQuality.DASH_WEBM_360, DownloadQuality.DASH_WEBM_480,
            DownloadQuality.DASH_WEBM_720, DownloadQuality.DASH_WEBM_1080,
            DownloadQuality.DASH_WEBM_1440,
            DownloadQuality.DASH_WEBM_2160 -> return null
        }
        val fitting = progressive.filter { heightOf(it) <= wantedHeight }
        // (v1.15.36) Same-height codec preference as BEST above.
        val chosen = fitting.sortedWith(
            compareByDescending<VideoStream> { heightOf(it) }
                .thenByDescending { codecRank(it) }
                .thenByDescending { it.bitrate }
        ).firstOrNull()
            ?: progressive.minByOrNull { heightOf(it) }
            ?: return null
        return SelectedVideo(chosen, chosen.resolution)
    }

    fun selectAudio(streams: List<AudioStream>): AudioStream? =
        streams.maxByOrNull { it.averageBitrate }

    /**
     * One DASH pair for a real 1080p / 1440p MP4 (v1.13.2): a
     * video-only stream at exactly [wantedHeight] plus the best AAC
     * audio stream, muxed into one MP4 by DashMuxer. Returns null
     * when either half is missing — the caller then simply does not
     * offer that height, never a lower height under its name.
     *
     * Honest by construction: the video half must be AVC in an MP4
     * container (suffix "mp4") — VP9/WebM video-only streams cannot
     * be muxed into MP4 by Android's MediaMuxer, so they are never
     * offered as "1080p MP4". The audio half must be AAC (suffix
     * "m4a") for the same reason — Opus cannot go into an MP4
     * container. Among matching video streams the highest bitrate
     * wins (e.g. 60 fps over 30 fps at the same height).
     */
    data class DashSelection(
        val video: VideoStream,
        val audio: AudioStream,
        val actualLabel: String
    )

    fun selectDash(
        videoStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        wantedHeight: Int
    ): DashSelection? {
        // (Phase 2) Direct pair only: a SABR stream has no URL to
        // fetch — selectSabrDash() is its path. Picking one here
        // made the sheet drop the row / the worker fail with
        // "No stream for this quality".
        val video = videoStreams
            .filter {
                it.isVideoOnly && heightOf(it) == wantedHeight &&
                    videoExtension(it) == "mp4" && !it.url.isNullOrBlank() &&
                    // (v1.15.36) MP4 row = H.264 only, never AV1.
                    isAvcOrUnknown(it)
            }
            .maxByOrNull { it.bitrate } ?: return null
        val audio = audioStreams
            .filter { audioExtension(it) == "m4a" && !it.url.isNullOrBlank() }
            .maxByOrNull { it.averageBitrate } ?: return null
        return DashSelection(video, audio, video.resolution)
    }

    /**
     * One DASH pair for a real 1080p / 1440p / 2160p WebM (v1.13.10):
     * a VP9 video-only stream at exactly [wantedHeight] (format
     * suffix "webm") plus the best Opus audio stream (suffix "webm"),
     * muxed into one .webm by DashMuxer with MUXER_OUTPUT_WEBM.
     * Returns null when either half is missing — the caller then
     * simply does not offer that height, never a lower height under
     * its name.
     *
     * Why WebM, not MP4: Android's MediaMuxer accepts only AVC+AAC
     * for MP4 output, and YouTube ships 1080p+ as VP9-only DASH on
     * most videos — so no MP4 can be made from those streams at all.
     * WebM is the platform's native VP9+Opus container (API 21+),
     * so this is the only download path that works there. Opus is
     * required (not AAC): MediaMuxer cannot put AAC into WebM.
     * Among matching video streams the highest bitrate wins (e.g.
     * 60 fps over 30 fps at the same height).
     */
    fun selectDashWebm(
        videoStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        wantedHeight: Int
    ): DashSelection? {
        val video = videoStreams
            .filter {
                it.isVideoOnly && heightOf(it) == wantedHeight &&
                    videoExtension(it) == "webm" && !it.url.isNullOrBlank() &&
                    // (v1.15.36) WebM row = VP9 only, never AV1.
                    isVp9OrUnknown(it)
            }
            .maxByOrNull { it.bitrate } ?: return null
        val audio = audioStreams
            .filter { audioExtension(it) == "webm" && !it.url.isNullOrBlank() }
            .maxByOrNull { it.averageBitrate } ?: return null
        return DashSelection(video, audio, video.resolution)
    }

    /**
     * (Phase 2, v1.15.16) SABR pair for a real height: a SABR
     * video-only stream at exactly [wantedHeight] plus the best SABR
     * audio stream in the matching container family — AVC+AAC for
     * MP4 ([webm] = false), VP9+Opus for WebM ([webm] = true), the
     * same container rules as the direct selectors, because the
     * downloaded segments are muxed by the same DashMuxer. Neither
     * half has a URL; SabrDownloader fetches init + media segments
     * through the SABR session. Returns null when either half is
     * missing — never a lower height under this height's name.
     */
    fun selectSabrDash(
        videoStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        wantedHeight: Int,
        webm: Boolean
    ): DashSelection? {
        val videoExt = if (webm) "webm" else "mp4"
        val audioExt = if (webm) "webm" else "m4a"
        val video = videoStreams
            .filter {
                it.isVideoOnly && it.deliveryMethod == DeliveryMethod.SABR &&
                    heightOf(it) == wantedHeight &&
                    videoExtension(it).lowercase() == videoExt &&
                    // (v1.15.36) Same codec rule as the direct pair:
                    // MP4 = H.264, WebM = VP9, AV1 never fills a row.
                    if (webm) isVp9OrUnknown(it) else isAvcOrUnknown(it)
            }
            .maxByOrNull { it.bitrate } ?: return null
        val audio = audioStreams
            .filter {
                it.deliveryMethod == DeliveryMethod.SABR &&
                    audioExtension(it).lowercase() == audioExt
            }
            .maxByOrNull { it.averageBitrate } ?: return null
        return DashSelection(video, audio, video.resolution)
    }

    /** Best SABR audio stream (Phase 2): the audio-only download
     *  path when YouTube gave no direct audio URL. AAC preferred
     *  (plays everywhere), then bitrate. Null when no SABR audio. */
    fun selectSabrAudio(streams: List<AudioStream>): AudioStream? =
        streams
            .filter { it.deliveryMethod == DeliveryMethod.SABR }
            .sortedWith(
                compareByDescending<AudioStream> {
                    audioExtension(it).lowercase() == "m4a"
                }.thenByDescending { it.averageBitrate }
            )
            .firstOrNull()

    /**
     * Best video-only + audio-only pair for merged playback
     * (v1.13.11): when YouTube ships no progressive stream at all,
     * ExoPlayer can still play a video-only stream TOGETHER with an
     * audio-only stream via MergingMediaSource — never a silent
     * video-only file. Video is capped at [maxHeight] (1080p: a phone
     * that cannot decode a 2160p stream can still play 1080p).
     * Video is ranked by codec after height — AVC > VP9 > AV1 — so
     * a stream the device cannot decode never wins on bitrate
     * alone; [avcOnly] restricts the video half to AVC streams
     * (decoder-error fallback). Audio prefers AAC (m4a) over Opus
     * (webm).
     * Returns null when either half is missing — the caller then
     * falls back to the DASH manifest or the lone video stream.
     *
     * (v1.14.0) [requireUrl]: SABR streams carry no URL — the SABR
     * session fetches their segments, so a SABR-aware caller passes
     * false and the `it.url != null` filters are bypassed for streams
     * whose delivery method is SABR (itag/codec/height are still
     * carried on them). Defaults to true so every existing caller
     * (downloads, URL fallbacks) keeps its old behaviour.
     */
    fun selectMergedPair(
        videoStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        maxHeight: Int = 1080,
        avcOnly: Boolean = false,
        requireUrl: Boolean = true
    ): DashSelection? {
        val video = videoStreams
            .filter { it.isVideoOnly && (it.url != null || (!requireUrl && it.deliveryMethod == DeliveryMethod.SABR)) && heightOf(it) in 1..maxHeight }
            .filter { !avcOnly || codecRank(it) == CODEC_RANK_AVC }
            .sortedWith(
                compareByDescending<VideoStream> { heightOf(it) }
                    .thenByDescending { codecRank(it) }
                    .thenByDescending { videoExtension(it).lowercase() == "mp4" }
                    .thenByDescending { it.bitrate }
            )
            .firstOrNull() ?: return null
        val audio = audioStreams
            .filter { it.url != null || (!requireUrl && it.deliveryMethod == DeliveryMethod.SABR) }
            .sortedWith(
                compareByDescending<AudioStream> { audioExtension(it).lowercase() == "m4a" }
                    .thenByDescending { it.averageBitrate }
            )
            .firstOrNull() ?: return null
        return DashSelection(video, audio, video.resolution)
    }

    /**
     * Decoder-compatibility rank of a video stream's codec
     * (v1.13.12): AVC decodes everywhere, VP9 almost everywhere,
     * AV1 only on newer hardware — so an AV1 1080p stream must not
     * outrank an AVC 1080p stream the way the old bitrate sort let
     * it. Unknown/null codec (no itag data) ranks lowest. Values
     * come from VideoStream.getCodec() (e.g. "avc1.640028", "vp9",
     * "av01.0.08M.08").
     */
    const val CODEC_RANK_AVC = 3

    private fun codecRank(stream: VideoStream): Int {
        val codec = stream.codec?.lowercase() ?: return 0
        return when {
            codec.startsWith("avc1") -> CODEC_RANK_AVC
            codec.startsWith("vp9") || codec.startsWith("vp09") -> 2
            codec.startsWith("av01") -> 1
            else -> 0
        }
    }

    /** True when a video-only stream exists at [height] in ANY codec
     *  (v1.13.10): the playback menu's DASH gate — the DASH manifest
     *  needs no muxing, so VP9/AV1 heights count here even though
     *  selectDash() (AVC-only, for MP4 downloads) would refuse them. */
    fun hasVideoOnlyAtHeight(
        videoStreams: List<VideoStream>,
        height: Int
    ): Boolean =
        videoStreams.any { it.isVideoOnly && heightOf(it) == height }

    /** Extensions of the video-only streams at [height] (v1.13.6,
     *  §4): tells the download sheet WHY a DASH height is missing
     *  — "webm" means YouTube only ships VP9 there, so no MP4 can
     *  be made from it. */
    fun videoOnlyExtensionsAtHeight(
        videoStreams: List<VideoStream>,
        height: Int
    ): Set<String> =
        videoStreams
            .filter { it.isVideoOnly && heightOf(it) == height }
            .map { videoExtension(it).lowercase() }
            .toSet()

    /** Combined estimate for a DASH pair (video + audio bitrates ×
     *  duration). Returns -1 only when neither half has a usable
     *  bitrate — the download gate never blocks on an unknown size. */
    fun estimateDashSizeBytes(
        video: VideoStream,
        audio: AudioStream,
        durationSeconds: Long
    ): Long {
        val v = estimateVideoSizeBytes(video, durationSeconds)
        val a = estimateAudioSizeBytes(audio, durationSeconds)
        if (v < 0 && a < 0) return -1L
        return (if (v < 0) 0 else v) + (if (a < 0) 0 else a)
    }

    /**
     * One row per distinct audio stream the extractor returned, best
     * bitrate first (v1.13.0, §3): the honest version of a bitrate
     * choice — native M4A/Opus streams as they are, never a fake
     * "MP3 128/256 kbps" row (the app has no transcoder, and labelling
     * an M4A file as MP3 would break the honest-label rule).
     * De-duplicated by URL.
     *
     * (v1.14.0) [requireUrl]: SABR audio streams carry no URL — a
     * SABR-aware caller passes false and they are listed too,
     * de-duplicated by itag instead of URL. Defaults to true so the
     * download sheet (which needs a URL to download) is unchanged.
     */
    fun selectAudioOptions(
        streams: List<AudioStream>,
        requireUrl: Boolean = true
    ): List<AudioStream> {
        val seenKeys = mutableSetOf<String>()
        return streams
            .filter { stream ->
                val key = stream.url
                    ?: if (!requireUrl && stream.deliveryMethod == DeliveryMethod.SABR) {
                        // SABR streams carry no URL: dedup by itag.
                        "sabr:${stream.itag}"
                    } else {
                        return@filter false
                    }
                seenKeys.add(key)
            }
            .sortedByDescending { it.averageBitrate }
    }

    /**
     * Exact file size for a stream URL via one HTTP HEAD (v1.13.0, §3):
     * Google usually returns Content-Length for progressive streams.
     * Returns -1 when the server gives no length, the request fails,
     * or the call times out — the caller keeps the "~" estimate then.
     * The caller MUST pass a short-timeout client (the sheet must never
     * wait on a slow HEAD); never use the shared client here.
     */
    suspend fun probeContentLength(client: OkHttpClient, url: String): Long {
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(url)
                    .head()
                    .header("User-Agent", YoutubeHeaders.USER_AGENT)
                    .header("Origin", YoutubeHeaders.ORIGIN)
                    .header("Referer", YoutubeHeaders.REFERER)
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext -1L
                    response.header("Content-Length")?.toLongOrNull()
                        ?.takeIf { it > 0 } ?: -1L
                }
            }
        } catch (e: Exception) {
            -1L
        }
    }

    /**
     * Estimated file size in bytes, from the stream's bitrate and the
     * video duration. The extractor reports NO content length
     * (org.schabi.newpipe.extractor.stream.Stream has no such field in
     * v0.26.5 — verified against the extractor source), so this is an
     * ESTIMATE, not an exact size: for progressive YouTube streams the
     * itag bitrate is the combined audio+video bitrate, which is what
     * the file actually contains. Returns -1 when the bitrate or the
     * duration is unknown — the download gate NEVER blocks on an
     * unknown size, it lets the download through.
     */
    fun estimateVideoSizeBytes(stream: VideoStream, durationSeconds: Long): Long {
        val bps = stream.bitrate
        if (bps <= 0 || durationSeconds <= 0) return -1L
        return bps.toLong() * durationSeconds / 8L
    }

    /** Same estimate for an audio stream (average bitrate). */
    fun estimateAudioSizeBytes(stream: AudioStream, durationSeconds: Long): Long {
        // Extractor reports some audio bitrates already in kbps
        // (128, not 128000) — normalise so size/kbps never read 0.
        val bps = if (stream.averageBitrate in 1..9999) {
            stream.averageBitrate * 1000
        } else {
            stream.averageBitrate
        }
        if (bps <= 0 || durationSeconds <= 0) return -1L
        return bps.toLong() * durationSeconds / 8L
    }

    fun videoExtension(stream: VideoStream): String =
        stream.format?.suffix?.takeIf { it.isNotBlank() } ?: "mp4"

    fun audioExtension(stream: AudioStream): String =
        stream.format?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"

    fun videoMimeType(extension: String): String = when (extension.lowercase()) {
        "webm" -> "video/webm"
        else -> "video/mp4"
    }

    fun audioMimeType(extension: String): String = when (extension.lowercase()) {
        "opus" -> "audio/opus"
        "webm" -> "audio/webm"
        else -> "audio/mp4"
    }

    /** File-safe title: strip characters the filesystem and MediaStore reject. */
    fun safeFileName(title: String): String {
        val cleaned = title.replace(Regex("[^A-Za-z0-9._\\- ]"), "_").trim()
        val trimmed = if (cleaned.length > 80) cleaned.substring(0, 80).trim() else cleaned
        return trimmed.ifBlank { "video" }
    }

    /** Final file name for a download: the per-download rename when
     *  given (v1.13.0, §3), else the title. A trailing extension the
     *  user typed is stripped so it is never doubled ("x.mp4.mp4"). */
    fun fileNameFor(title: String, override: String?, extension: String): String {
        val raw = override?.trim().orEmpty()
        val base = if (raw.isEmpty()) {
            safeFileName(title)
        } else {
            var cleaned = safeFileName(raw)
            val suffix = ".$extension"
            if (cleaned.lowercase().endsWith(suffix.lowercase())) {
                cleaned = cleaned.dropLast(suffix.length)
            }
            cleaned.ifBlank { safeFileName(title) }
        }
        return "$base.$extension"
    }
}
