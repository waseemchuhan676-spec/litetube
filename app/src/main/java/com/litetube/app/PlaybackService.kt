package com.litetube.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.player.SabrMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    /** (v1.14.0) Scope for the SABR audio resolve: the service
     *  re-resolves the page URL on Dispatchers.IO and touches the
     *  player on the main thread. Cancelled in onDestroy so a
     *  late resolve cannot play into a dead service. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** (v1.14.3 Stage IV, items 53–54) The SABR audio session
     *  currently playing (or being resolved): the page URL the
     *  service resolved itself, its title and start position, so
     *  onPlayerError can attempt one re-resolve/rebuild of the SAME
     *  track. Reset when a different track starts. */
    private var currentSabrPageUrl: String? = null
    private var currentSabrTitle: String = ""
    private var currentSabrStartPositionMs: Long = 0L

    /** (v1.14.3 Stage IV, item 53) One service-side SABR
     *  re-resolve per track, same budget as the Activity's
     *  playerTriedSabrRefresh. Reset when a different track starts. */
    private var serviceTriedSabrRefresh = false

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

        /** (v1.14.3 Stage IV, item 53) A SABR audio session that
         *  errors gets ONE re-resolve/rebuild (same budget as the
         *  Activity: fresh poToken, same track, current position);
         *  after that — or for a non-SABR source, which has no
         *  service-side resolve to retry — the service stops itself
         *  and posts a failure notification. It must never idle
         *  foreground with no audio. */
        override fun onPlayerError(error: PlaybackException) {
            Log.e(
                TAG,
                "PlaybackService onPlayerError: code=${error.errorCode} (${PlaybackException.getErrorCodeName(error.errorCode)}) causeChain=${causeChain(error)}",
                error
            )
            val pageUrl = currentSabrPageUrl
            if (pageUrl != null && !serviceTriedSabrRefresh) {
                serviceTriedSabrRefresh = true
                Log.i(TAG, "PlaybackService onPlayerError: SABR refresh — re-resolving with fresh poToken")
                PoTokenGenerator.invalidateCachedToken()
                playSabrAudio(
                    pageUrl, currentSabrTitle,
                    player?.currentPosition ?: currentSabrStartPositionMs
                )
                return
            }
            Log.i(TAG, "PlaybackService onPlayerError: showing error notification (budget spent)")
            if (pageUrl != null) sabrAudioFailedPageUrl = pageUrl
            postSabrAudioFailureNotification(currentSabrTitle)
            stopSelf()
        }
    }

    /** (v1.14.3 Stage IV, item 52) The full cause chain, outermost
     *  first, for logs. Same shape as MainActivity.causeChain. */
    private fun causeChain(error: Throwable): String {
        val parts = mutableListOf<String>()
        var cause: Throwable? = error
        while (cause != null && parts.size < 8) {
            parts += "${cause.javaClass.simpleName}: ${cause.message ?: ""}"
            cause = cause.cause
        }
        return parts.joinToString(" <- ")
    }

    override fun onCreate() {
        super.onCreate()
        // (v1.15.0, signed config) Same launch hook as MainActivity:
        // cached config before the first YoutubeRepository is created
        // (playSabrAudio below), remote fetch in the background.
        // Idempotent — a no-op when MainActivity already started it.
        RemoteConfig.start(applicationContext)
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
        // (v1.14.0) SABR-only audio: no URL exists to play, so the
        // service resolves the page URL itself and builds its own
        // SABR source. The player here is already audio-only (the
        // video renderer is disabled in onCreate), so only the audio
        // adaptation set gets a sample stream — the same
        // SabrMediaSource the Activity plays video with, track
        // selection doing the audio-only part (LibreTube pattern).
        // A failed resolve stops the service instead of idling
        // foreground with no audio.
        val sabrPageUrl = intent?.getStringExtra(EXTRA_SABR_PAGE_URL)
        if (audioUrl.isNullOrBlank() && !sabrPageUrl.isNullOrBlank()) {
            currentTitle = title
            val startPositionMs = intent?.getLongExtra(EXTRA_POSITION_MS, 0L) ?: 0L
            currentPositionMs = startPositionMs
            playSabrAudio(sabrPageUrl, title, startPositionMs)
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /** (v1.14.0) Resolves [pageUrl] and plays its SABR audio. The
     *  manifest is built from the resolved StreamInfo, not shipped
     *  in the intent (YoutubeSabrInfo is not Parcelable). */
    @OptIn(UnstableApi::class)
    private fun playSabrAudio(pageUrl: String, title: String, startPositionMs: Long) {
        // (v1.14.3 Stage IV, item 53) A different track resets the
        // one-re-resolve budget; a retry of the same track (from
        // onPlayerError) keeps it spent. A fresh attempt also clears
        // any recorded failure for this track.
        if (pageUrl != currentSabrPageUrl) {
            serviceTriedSabrRefresh = false
            currentSabrPageUrl = pageUrl
            currentSabrTitle = title
            currentSabrStartPositionMs = startPositionMs
            if (sabrAudioFailedPageUrl == pageUrl) sabrAudioFailedPageUrl = null
        }
        serviceScope.launch {
            val streams = try {
                withContext(Dispatchers.IO) { YoutubeRepository().resolveStream(pageUrl) }
            } catch (e: Exception) {
                Log.e(TAG, "playSabrAudio: resolve failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
                null
            }
            val manifest = try {
                // (v1.14.3 Stage II, item 27) SABR-only set whose
                // resolve-time token was missing: do not start a
                // SABR audio session that cannot authenticate — stop
                // like the no-SABR-streams path below instead of
                // idling foreground with no audio.
                if (streams?.sabrTokenMissing == true) {
                    failSabrAudio(pageUrl, title, "SABR-only set with missing poToken")
                    return@launch
                }
                val streamInfo = streams?.streamInfo
                val sabrInfo = streams?.let { sabrInfoOf(it) }
                if (streamInfo == null || sabrInfo == null) null
                else SabrManifest(sabrInfo.videoId, streamInfo)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "playSabrAudio: cannot build SabrManifest: ${e.message}")
                null
            }
            if (manifest == null) {
                failSabrAudio(pageUrl, title, "no SABR streams")
                return@launch
            }
            // (v1.14.3 Stage III, item 33) A manifest that built but
            // holds no audio representations — every audio stream
            // skipped in pairing, or every rendition dropped by
            // decoder filtering — is not an audio session: stop like
            // the no-SABR-streams path instead of starting a player
            // on an empty adaptation set.
            if (!manifest.hasAudioRepresentations) {
                failSabrAudio(pageUrl, title, "manifest has no SABR audio representations")
                return@launch
            }
            val mediaItem = MediaItem.Builder()
                .setUri("https://www.youtube.com/watch?v=${manifest.videoId}")
                .setMediaMetadata(
                    MediaMetadata.Builder().setTitle(title).build()
                )
                .build()
            val sabrSource = SabrMediaSource.Factory(manifest).createMediaSource(mediaItem)
            player?.setMediaSource(sabrSource)
            player?.seekTo(startPositionMs)
            player?.prepare()
            player?.play()
        }
    }

    /** (v1.14.3 Stage IV, item 54) A service-side SABR audio
     *  failure is USER-VISIBLE, not silent: log it, record the page
     *  URL so MainActivity.onResume's handover-return does not
     *  resume the dead track as if playing, post a failure
     *  notification on the existing playback channel, and stop the
     *  service instead of idling foreground with no audio. The
     *  Activity does NOT re-resolve from its side — the service
     *  owns its resolve (a rebuild here would need a live session
     *  transfer, which is out of scope for this pass). */
    private fun failSabrAudio(pageUrl: String, title: String, reason: String) {
        Log.w(TAG, "playSabrAudio: $reason for $pageUrl, stopping")
        sabrAudioFailedPageUrl = pageUrl
        postSabrAudioFailureNotification(title)
        stopSelf()
    }

    /** (v1.14.3 Stage IV, items 53–54) The failure notification for
     *  a dead background-audio session: same channel and icon as the
     *  playback notification, plain English. Posted on the shared
     *  notification id — the service is stopping, so media3's media
     *  notification is not coming back to replace it. */
    private fun postSabrAudioFailureNotification(title: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle(title.takeIf { it.isNotBlank() } ?: getString(R.string.app_name))
            .setContentText("Background audio stopped — this video couldn't be played.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, notification)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped away from recents: stop the audio, don't linger.
        player?.stop()
        isPlaying = false
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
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

        /** (v1.14.0) SABR-only audio: the page URL to resolve in the
         *  service (EXTRA_AUDIO_URL cannot carry a SABR source — it
         *  has no URL). EXTRA_PAGE_URL is still sent alongside for
         *  the handover return in MainActivity.onResume. */
        const val EXTRA_SABR_PAGE_URL = "sabr_page_url"

        private const val TAG = "PlaybackService"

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

        /** (v1.14.3 Stage IV, item 54) Page URL whose service-side
         *  SABR audio session failed (resolve / manifest / playback
         *  error). MainActivity.onResume reads this before its
         *  handover-return and skips resuming the dead track;
         *  whoever consumes it clears it. Plain var (not private
         *  set) so the Activity can clear it. Null when no service
         *  SABR failure is outstanding. */
        @Volatile
        var sabrAudioFailedPageUrl: String? = null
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
