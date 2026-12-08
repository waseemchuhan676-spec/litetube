package com.litetube.app

import android.content.Context
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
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
     *  involved for them. Same OkHttp client + UA as the player. */
    private val mediaSourceFactory = DefaultMediaSourceFactory(
        OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("Mozilla/5.0 (Linux; Android 10) LittleTube/1.0")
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

        /** [trackSelector] is only used by the background service
         *  (§1), which disables the video renderer for audio-only. */
        fun createPlayer(
            context: Context,
            okHttpClient: OkHttpClient,
            trackSelector: DefaultTrackSelector? = null
        ): ExoPlayer {
            val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
                .setUserAgent("Mozilla/5.0 (Linux; Android 10) LittleTube/1.0")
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
