package com.litetube.app

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.player.SabrMediaSource
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * (v1.15.6) Records the first bytes + HTTP status of every direct
 * stream ExoPlayer opens, and fails fast when they are provably not
 * video. The Guzarish 3003 on v1.15.5 proved the direct path had no
 * byte capture: a googlevideo URL answering an HTML error body (or
 * an empty body) with HTTP 200 sniffs as nothing → 3003 with no
 * evidence. The wrapper delegates everything — including transfer
 * listeners, so the bandwidth meter still hears the delegate
 * directly — and only inspects the first reads of each open; video
 * bytes pass through untouched. SABR never goes through here
 * (SabrDataSource), so the SABR diagnostics are untouched. Only
 * the FIRST open after a reset is recorded: a Merged source opens
 * video then audio, and subtitles ride the same factory — the
 * video's bytes are the ones that matter for a parse failure.
 * (v1.15.7) The first read can be as short as 3 bytes on a slow
 * connection (`<?x`) — enough to prove "text" but not to name the
 * document (MPD vs error). So the wrapper now accumulates up to 64
 * bytes across reads and, once the text verdict is conclusive,
 * pulls the rest of the snippet in a bounded read-ahead before
 * throwing, so the overlay can name the document.
 */
private class RecordingDataSource(
    private val delegate: DataSource
) : DataSource {

    private var firstReadDone = false

    /** (v1.15.7) Bytes accumulated for the diagnostic snippet —
     *  up to 64, across reads. Only this open's bytes: reset in
     *  [open]. */
    private var accCount = 0
    private val acc = ByteArray(64)
    /** (v1.15.7) True once this open was chosen as the recorded
     *  one (the first open after a reset — the video half of a
     *  Merged source). Later opens (audio, subtitles) pass through
     *  without recording, so audio bytes can never overwrite the
     *  video's evidence. */
    private var recordThisOpen = false
    /** (v1.15.7) True once the text verdict has been thrown for
     *  this open, so a second read cannot throw twice. */
    private var verdictDone = false

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        firstReadDone = false
        accCount = 0
        verdictDone = false
        val bytes = delegate.open(dataSpec)
        // Response facts first: the status + content type say more
        // than the URL does, and the overlay reads them from the
        // holder. Only the first open after a reset is kept.
        val http = delegate as? HttpDataSource
        val contentType = delegate.responseHeaders
            .entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.value?.firstOrNull()
        val host = dataSpec.uri.host ?: ""
        recordThisOpen = PlayerManager.recordDirectOpen(http?.responseCode, contentType, host)
        return bytes
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        val n = delegate.read(buffer, offset, readLength)
        if (!recordThisOpen || verdictDone) return n
        if (n > 0) {
            // Accumulate the first 64 bytes for the diagnostic
            // snippet; the holder keeps the longest seen, so the
            // hex/ascii only ever get more complete.
            val take = minOf(n, 64 - accCount)
            if (take > 0) {
                System.arraycopy(buffer, offset, acc, accCount, take)
                accCount += take
                val head = acc.copyOf(accCount)
                PlayerManager.recordDirectFirstBytes(
                    DirectStreamProbe.firstBytesHex(head)
                )
                PlayerManager.recordDirectFirstBytesAscii(
                    DirectStreamProbe.asciiSnippet(head)
                )
            }
            firstReadDone = true
            if (DirectStreamProbe.looksLikeText(acc.copyOf(accCount))) {
                // The first byte is '<' or '{': provably not video.
                // Pull the rest of the snippet in a bounded
                // read-ahead before throwing, so the overlay can
                // name the document instead of only "<?x".
                verdictDone = true
                throwNonVideoAfterFill()
            }
        } else if (n == C.RESULT_END_OF_INPUT) {
            verdictDone = true
            if (accCount == 0) {
                throw DirectNonVideoBytesException(
                    "direct stream returned empty response " +
                        "http=${PlayerManager.lastDirectHttpCode}"
                )
            }
            // Bytes arrived but the stream ended before any parse:
            // if they were text we already threw above; anything
            // else passes through (ExoPlayer reports the short read
            // itself, with the suffix carrying the bytes).
        }
        return n
    }

    /**
     * (v1.15.7) Reads ahead until the 64-byte snippet is full (or
     * the stream ends), then throws with the full diagnostic. The
     * text verdict is already conclusive from the first byte, so
     * the bytes consumed here would only have reached ExoPlayer to
     * fail its sniff — nothing playable is lost. Bounded: at most
     * 8 extra reads; a stalled connection returns end-of-input and
     * we throw with what we have.
     */
    private fun throwNonVideoAfterFill(): Nothing {
        val tmp = ByteArray(64)
        var attempts = 0
        while (accCount < 64 && attempts < 8) {
            attempts++
            val m = try {
                delegate.read(tmp, 0, minOf(64 - accCount, tmp.size))
            } catch (e: Exception) {
                break
            }
            if (m <= 0) break
            val take = minOf(m, 64 - accCount)
            System.arraycopy(tmp, 0, acc, accCount, take)
            accCount += take
        }
        val head = acc.copyOf(accCount)
        val hex = DirectStreamProbe.firstBytesHex(head)
        val snippet = DirectStreamProbe.asciiSnippet(head)
        PlayerManager.recordDirectFirstBytes(hex)
        PlayerManager.recordDirectFirstBytesAscii(snippet)
        Log.w(
            "PlayerManager",
            "direct stream non-video bytes: branch=${PlayerManager.lastDirectBranch} " +
                "host=${PlayerManager.lastDirectHost} http=${PlayerManager.lastDirectHttpCode} " +
                "ct=${PlayerManager.lastDirectContentType} firstBytes=$hex body=$snippet"
        )
        throw DirectNonVideoBytesException(
            "direct stream returned non-video bytes: firstBytes=$hex " +
                "http=${PlayerManager.lastDirectHttpCode}"
        )
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate.responseHeaders

    override fun close() {
        delegate.close()
    }
}

/**
 * Thin Media3 wrapper. The only tuning that matters on 1–2 GB TV boxes is
 * the buffer: small enough to never OOM, large enough to survive slow
 * connections. 15s min / 30s max / 1s to start / 5s after a rebuffer is
 * the balance used here (v1.13.3: bufferForPlaybackMs cut from 2.5s so
 * the first frame arrives faster on a decent connection). Playback itself
 * is hardware-accelerated MediaCodec rendering via ExoPlayer — the only
 * WebView in the app is PoTokenWebView (Phase 1), which mints poTokens
 * headlessly and never renders video.
 */
class PlayerManager(context: Context, okHttpClient: OkHttpClient) {

    val player: ExoPlayer = createPlayer(context, okHttpClient)

    /** Media-source factory for merged playback (v1.13.11): the
     *  player built by createPlayer() keeps its own factory for
     *  setMediaItem() calls; merged sources are built here and handed
     *  to setMediaSource() directly, so the factory is never
     *  involved for them. Same OkHttp client + UA as the player.
     *  (v1.15.6) Both factories go through the recording wrapper, so
     *  a Single and a Merged direct source get the same first-bytes
     *  capture and non-video guard. */
    private val mediaSourceFactory = DefaultMediaSourceFactory(
        recordingDataSourceFactory(okHttpClient)
    )

    /** One shared player factory (v1.13.0, §1): the Activity player
     *  and the background service must sound identical, so both build
     *  their ExoPlayer here — same buffer tuning, same browser headers.
     *  Two players never run together (see MainActivity.playAsMusic /
     *  PlaybackService). */
    companion object {
        // (v1.14.3 Stage V, item 58d) TAG for consistency with the
        // rest of the SABR layer (this file's only log, playSabr,
        // used the literal before).
        private const val TAG = "PlayerManager"

        /** (v1.15.6) Last direct-stream probe, written by
         *  [RecordingDataSource] on the first open/read after a
         *  reset and read by MainActivity's error detail line. The
         *  full URL is never stored (googlevideo URLs carry
         *  signatures) — only the host, the HTTP status, the
         *  content type and the first bytes. Volatile: the data
         *  source reads on ExoPlayer's loader threads while the
         *  overlay reads on the main thread. */
        @Volatile
        var lastDirectFirstBytes: String? = null
            private set
        /** (v1.15.7) Printable-ASCII snippet of the first bytes
         *  (up to 48), so the overlay can name the document. */
        @Volatile
        var lastDirectFirstBytesAscii: String? = null
            private set
        @Volatile
        var lastDirectHttpCode: Int? = null
            private set
        @Volatile
        var lastDirectContentType: String? = null
            private set
        @Volatile
        var lastDirectHost: String? = null
            private set
        /** (v1.15.7) Which direct branch selected the URL that was
         *  opened ("auto/progressive", "merged", "direct-video-only",
         *  "sabr", …) — set by the Activity in playSource, read by
         *  the overlay and the guard's log line. */
        @Volatile
        var lastDirectBranch: String? = null
            private set
        @Volatile
        private var directProbeRecorded = false

        /** (v1.15.6) Clear the probe before a new source attempt, so
         *  a later error can never show a previous video's bytes. */
        fun resetDirectProbe() {
            lastDirectFirstBytes = null
            lastDirectFirstBytesAscii = null
            lastDirectHttpCode = null
            lastDirectContentType = null
            lastDirectHost = null
            lastDirectBranch = null
            directProbeRecorded = false
        }

        /** (v1.15.6) Record the response facts of the first open
         *  after a reset; later opens (audio half, subtitles) are
         *  ignored — the video's bytes are the parse evidence.
         *  Returns true when this open is the recorded one. */
        fun recordDirectOpen(httpCode: Int?, contentType: String?, host: String?): Boolean {
            if (directProbeRecorded) return false
            directProbeRecorded = true
            lastDirectHttpCode = httpCode
            lastDirectContentType = contentType
            lastDirectHost = host?.takeIf { it.isNotBlank() }
            return true
        }

        /** (v1.15.6) Record the first bytes of the first read after
         *  a reset; later reads are ignored. (v1.15.7) Keeps the
         *  longest seen: the first read on a slow connection can be
         *  3 bytes, and the snippet only ever gets more complete. */
        fun recordDirectFirstBytes(hex: String?) {
            if (hex == null) return
            val cur = lastDirectFirstBytes
            if (cur == null || hex.length > cur.length) lastDirectFirstBytes = hex
        }

        /** (v1.15.7) Record the ASCII snippet; longest wins, same
         *  as the hex above. */
        fun recordDirectFirstBytesAscii(ascii: String?) {
            if (ascii == null) return
            val cur = lastDirectFirstBytesAscii
            if (cur == null || ascii.length > cur.length) lastDirectFirstBytesAscii = ascii
        }

        /** (v1.15.7) Record which direct branch selected the URL. */
        fun recordDirectBranch(branch: String?) {
            lastDirectBranch = branch
        }

        /** (v1.15.6) The direct tail of the error detail line, e.g.
         *  ` firstBytes=0000001866747970 http=200` — only the facts
         *  actually recorded, never invented. Empty when nothing
         *  was recorded (SABR sources never open here). (v1.15.7)
         *  Also the host, the branch and the body snippet, so the
         *  overlay names the document (MPD vs error). */
        fun directProbeSuffix(): String {
            val parts = StringBuilder()
            if (lastDirectFirstBytes != null) parts.append(" firstBytes=$lastDirectFirstBytes")
            if (lastDirectHttpCode != null) parts.append(" http=$lastDirectHttpCode")
            if (lastDirectContentType != null) parts.append(" ct=$lastDirectContentType")
            if (lastDirectHost != null) parts.append(" host=$lastDirectHost")
            if (lastDirectBranch != null) parts.append(" branch=$lastDirectBranch")
            if (lastDirectFirstBytesAscii != null) parts.append(" body=$lastDirectFirstBytesAscii")
            return parts.toString()
        }

        /** (v1.15.6) The recording wrapper around the OkHttp data
         *  source: same client + UA as before, plus the first-bytes
         *  capture and the non-video guard. */
        fun recordingDataSourceFactory(okHttpClient: OkHttpClient): DataSource.Factory =
            DataSource.Factory {
                RecordingDataSource(
                    OkHttpDataSource.Factory(okHttpClient)
                        .setUserAgent("Mozilla/5.0 (Linux; Android 10) LittleTube/1.0")
                        .createDataSource()
                )
            }

        /** [trackSelector] is only used by the background service
         *  (§1), which disables the video renderer for audio-only. */
        fun createPlayer(
            context: Context,
            okHttpClient: OkHttpClient,
            trackSelector: DefaultTrackSelector? = null
        ): ExoPlayer {
            // (v1.15.6) The player's own factory goes through the
            // recording wrapper too, so playUrl (Single) sources get
            // the same first-bytes capture and non-video guard as
            // merged sources.
            val dataSourceFactory = recordingDataSourceFactory(okHttpClient)
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 15_000,
                    /* maxBufferMs = */ 30_000,
                    /* bufferForPlaybackMs = */ 1_000,
                    /* bufferForPlaybackAfterRebufferMs = */ 5_000
                )
                .build()
            val builder = ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            if (trackSelector != null) builder.setTrackSelector(trackSelector)
            val player = builder.build()
            // No wake mode here (v1.13.8): setWakeMode must run on the
            // main thread, and this factory also runs on a background
            // thread during prewarm — calling it here threw
            // IllegalStateException off the application thread. Callers
            // apply it on the main thread instead: PlayerManager.
            // applyWakeMode() (Activity) or directly (PlaybackService).
            return player
        }
    }

    /** Applies the wake lock — MAIN THREAD ONLY (v1.13.8). Keep the
     *  CPU awake while playing: the screen-off handover plays in the
     *  background service, and without a wake lock the CPU sleeps and
     *  the audio stalls even though the service is foreground.
     *  Call this after the player is claimed on the main thread —
     *  never from a background thread (prewarm builds the player on
     *  Dispatchers.Default). */
    fun applyWakeMode() {
        player.setWakeMode(C.WAKE_MODE_LOCAL)
    }

    fun bind(view: PlayerView) {
        view.player = player
    }

    fun playUrl(url: String) {
        playUrl(url, emptyList())
    }

    /** Plays [url] with optional subtitle tracks (v1.13.0, §6b).
     *  VTT only (what the extractor returns); the first config is the
     *  default (C.SELECTION_FLAG_DEFAULT). */
    fun playUrl(url: String, subtitles: List<MediaItem.SubtitleConfiguration>) {
        playUrl(url, subtitles, positionMs = 0, playWhenReady = true)
    }

    /**
     * Same as [playUrl] but resumes at [positionMs] and keeps the
     * caller's play/pause state (v1.13.3): quality and subtitle
     * switches re-set the media item without restarting the video or
     * flipping a paused video back to playing. seekTo before prepare
     * is queued by ExoPlayer and applied on prepare.
     */
    fun playUrl(
        url: String,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long,
        playWhenReady: Boolean
    ) {
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setSubtitleConfigurations(subtitles)
            .build()
        player.setMediaItem(mediaItem)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    /**
     * Plays a video-only stream TOGETHER with an audio-only stream
     * (v1.13.11): ExoPlayer's MergingMediaSource plays both in sync,
     * so a video with no progressive stream still plays WITH sound —
     * a lone video-only URL is silent video. Explicit MIME types
     * (from the streams' containers) so ExoPlayer never has to sniff
     * a video-only URL. Subtitles ride on the video item, as with
     * playUrl(). Position / play-state behave exactly like playUrl().
     */
    fun playMerged(
        video: VideoStream,
        audio: AudioStream,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long = 0,
        playWhenReady: Boolean = true
    ) {
        val videoItem = MediaItem.Builder()
            .setUri(video.url)
            .setMimeType(QualitySelector.videoMimeType(QualitySelector.videoExtension(video)))
            .setSubtitleConfigurations(subtitles)
            .build()
        val audioItem = MediaItem.Builder()
            .setUri(audio.url)
            .setMimeType(QualitySelector.audioMimeType(QualitySelector.audioExtension(audio)))
            .build()
        val merged = MergingMediaSource(
            mediaSourceFactory.createMediaSource(videoItem),
            mediaSourceFactory.createMediaSource(audioItem)
        )
        player.setMediaSource(merged)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    /**
     * Plays a SABR (server adaptive-bitrate) stream (v1.14.0): the
     * manifest carries the video id, the SABR endpoint, the ustreamer
     * config and the adaptation sets; SabrMediaSource.Factory builds
     * one SabrClient per source, and ExoPlayer drives it through the
     * chunk-source machinery. Subtitles ride in a MergingMediaSource
     * the way playMerged() does (no reflection hack). Like
     * playMerged() this hands a MediaSource to setMediaSource() —
     * NOT setMediaItem — because the SABR source is custom. Same
     * load control (from createPlayer) and the same applyWakeMode()
     * main-thread contract as the other play methods; the caller
     * applies the wake mode. The media item's URI is the watch URL:
     * SabrMediaSource requires a local configuration, and the URI is
     * only an identity — no bytes are ever fetched from it.
     */
    @OptIn(UnstableApi::class)
    fun playSabr(
        manifest: SabrManifest,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long = 0,
        playWhenReady: Boolean = true,
        /** (v1.14.3 Stage IV, item 55) True when the caller disabled
         *  the video track (⋮ menu "Audio only" on a SABR video) —
         *  MainActivity passes PlaybackSource.Sabr.audioOnly. */
        audioOnly: Boolean = false
    ) {
        // (v1.14.3 Stage IV, item 55) One line per SABR start so a
        // phone test proves what the player was actually asked for.
        val videoFormats = manifest.adaptationSets
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .sumOf { it.representations.size }
        val audioFormats = manifest.adaptationSets
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .sumOf { it.representations.size }
        Log.i(
            TAG,
            "playSabr: videoId=${manifest.videoId} audioOnly=$audioOnly videoFormats=$videoFormats audioFormats=$audioFormats"
        )
        val mediaItem = MediaItem.Builder()
            .setUri("https://www.youtube.com/watch?v=${manifest.videoId}")
            .build()
        val sabrSource = SabrMediaSource.Factory(manifest).createMediaSource(mediaItem)
        val source: MediaSource = if (subtitles.isEmpty()) {
            sabrSource
        } else {
            val subtitleSources = subtitles.map { subtitle ->
                val subtitleItem = MediaItem.Builder()
                    .setUri(subtitle.uri)
                    .setMimeType(subtitle.mimeType)
                    .build()
                mediaSourceFactory.createMediaSource(subtitleItem)
            }
            MergingMediaSource(sabrSource, *subtitleSources.toTypedArray())
        }
        player.setMediaSource(source)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    fun pause() {
        player.pause()
    }

    /** Playback speed (v1.11.0, P0-2): Media3 keeps the speed across
     *  media items, so MainActivity resets it to 1x on every new video. */
    fun setPlaybackSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    /** Stops playback and unloads the media (v1.11.0, P0-3): BACK and
     *  the × button use this so no audio keeps playing under the feed. */
    fun stopPlayback() {
        player.stop()
        player.clearMediaItems()
    }

    fun release() {
        player.release()
    }
}
