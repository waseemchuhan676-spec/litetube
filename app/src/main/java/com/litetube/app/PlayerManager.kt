package com.litetube.app

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient

/**
 * Thin Media3 wrapper. The only tuning that matters on 1–2 GB TV boxes is
 * the buffer: small enough to never OOM, large enough to survive slow
 * connections. 15s min / 30s max / 2.5s to start / 5s after a rebuffer is
 * the balance used here. Playback itself is hardware-accelerated
 * MediaCodec rendering via ExoPlayer — no WebView anywhere in the app.
 */
class PlayerManager(context: Context, okHttpClient: OkHttpClient) {

    val player: ExoPlayer = createPlayer(context, okHttpClient)

    /** One shared player factory (v1.13.0, §1): the Activity player
     *  and the background service must sound identical, so both build
     *  their ExoPlayer here — same buffer tuning, same browser headers.
     *  Two players never run together (see MainActivity.playAsMusic /
     *  PlaybackService). */
    companion object {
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
                    /* bufferForPlaybackMs = */ 2_500,
                    /* bufferForPlaybackAfterRebufferMs = */ 5_000
                )
                .build()
            val builder = ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            if (trackSelector != null) builder.setTrackSelector(trackSelector)
            return builder.build()
        }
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
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setSubtitleConfigurations(subtitles)
            .build()
        player.setMediaItem(mediaItem)
        player.prepare()
        player.play()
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
