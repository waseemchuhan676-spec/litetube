package com.litetube.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Background audio (v1.13.0, §1): the ONLY place audio plays outside
 * the Activity. Started ONLY by an explicit "Play as Music" tap
 * (MainActivity.playAsMusic, or a row ⋮ menu entry) — normal playback
 * never touches it, and the P0-3 default (no audio under the feed,
 * onPause pauses, BACK/HOME stops) is unchanged.
 *
 * One ExoPlayer instance only: MainActivity stops its own player
 * before starting this service, and the service stops itself when
 * playback ends. The player is audio-only: the video renderer is
 * disabled in the track selector, so no video is ever decoded in the
 * background (saves battery and RAM on 1–2 GB boxes).
 *
 * No POST_NOTIFICATIONS permission is requested on purpose: a
 * foreground-service notification is exempt from it, and the service
 * posts its own placeholder synchronously in onStartCommand so the
 * 5-second foreground window is never missed on targetSdk 34+
 * (media3's own media notification then replaces it in the same
 * slot, id [NOTIFICATION_ID]).
 */
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null

    private val playbackListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                isPlaying = false
                stopSelf()
            }
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Audio-only: never decode video in the background.
        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters().setRendererDisabled(C.TRACK_TYPE_VIDEO, true)
            )
        }
        val exoPlayer = PlayerManager.createPlayer(
            this,
            // v1.13.9: explicit timeouts (connect 15 s, read/write 30 s)
            // for the background-audio player, instead of OkHttp's
            // 10 s defaults.
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build(),
            trackSelector
        )
        // Main thread here (Service.onCreate): apply the wake lock now
        // (v1.13.8). It must never run on a background thread, and the
        // screen-off audio handover depends on it — without it the CPU
        // sleeps and background audio stalls.
        exoPlayer.setWakeMode(C.WAKE_MODE_LOCAL)
        exoPlayer.addListener(playbackListener)
        player = exoPlayer
        mediaSession = MediaSession.Builder(this, exoPlayer).build()
        positionHandler.postDelayed(positionReporter, 2000)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Synchronous placeholder: guarantees a foreground notification
        // exists inside the 5 s window, before media3's media
        // notification is ready. Same id, so the media notification
        // replaces this one instead of stacking a second icon.
        startForeground(NOTIFICATION_ID, buildPlaceholderNotification(intent))
        val audioUrl = intent?.getStringExtra(EXTRA_AUDIO_URL)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: ""
        if (!audioUrl.isNullOrBlank()) {
            currentTitle = title
            val startPositionMs = intent?.getLongExtra(EXTRA_POSITION_MS, 0L) ?: 0L
            currentPositionMs = startPositionMs
            val mediaItem = MediaItem.Builder()
                .setUri(audioUrl)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(title)
                        .build()
                )
                .build()
            player?.setMediaItem(mediaItem)
            // Resume where the video was (v1.13.6, §1): the screen-off
            // handover passes its position; 0 for "Play as Music".
            player?.seekTo(startPositionMs)
            player?.prepare()
            player?.play()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped away from recents: stop the audio, don't linger.
        player?.stop()
        isPlaying = false
        stopSelf()
    }

    override fun onDestroy() {
        positionHandler.removeCallbacks(positionReporter)
        mediaSession?.release()
        mediaSession = null
        player?.removeListener(playbackListener)
        player?.release()
        player = null
        isPlaying = false
        currentTitle = ""
        currentPositionMs = 0L
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.background_audio_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildPlaceholderNotification(intent: Intent?): Notification {
        val title = intent?.getStringExtra(EXTRA_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle(title)
            .setContentText(getString(R.string.background_audio_playing))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val EXTRA_AUDIO_URL = "audio_url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_PAGE_URL = "page_url"

        /** Start position in ms (v1.13.6, §1): the screen-off
         *  handover passes where the video was; explicit "Play as
         *  Music" omits it and starts at 0. */
        const val EXTRA_POSITION_MS = "position_ms"

        /** Notification id shared with media3's DefaultMediaNotificationProvider. */
        const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "litetube_playback"

        /** True while the service's player is playing (volatile: read
         *  from MainActivity.onResume). */
        @Volatile
        var isPlaying = false
            private set

        /** Title of the track currently in the service, for the
         *  MainActivity indicator. Empty when nothing is playing. */
        @Volatile
        var currentTitle = ""
            private set

        /** Current playback position in ms (v1.13.6, §1): updated
         *  every 2 s while the service plays, so MainActivity can
         *  resume the video where the background audio left off. */
        @Volatile
        var currentPositionMs = 0L
            private set
    }

    /** Reports the service player's position to [currentPositionMs]
     *  every 2 s while the service lives (v1.13.6, §1). */
    private val positionHandler = Handler(Looper.getMainLooper())
    private val positionReporter = object : Runnable {
        override fun run() {
            currentPositionMs = player?.currentPosition ?: 0L
            positionHandler.postDelayed(this, 2000)
        }
    }
}
