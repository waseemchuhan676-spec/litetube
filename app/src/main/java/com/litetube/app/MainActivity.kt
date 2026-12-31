package com.litetube.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.media.AudioManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.work.WorkManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.PlaybackDiagnostics
import com.litetube.app.sabr.parser.SabrClient
import com.litetube.app.sabr.parser.SabrHttpException
import com.litetube.app.sabr.parser.SabrProbe
import com.litetube.app.sabr.parser.codecMimeFromCodecs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.SubtitlesStream
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Orchestrates everything, in this order:
 * search input -> repository (NewPipeExtractor) -> PlayerManager for
 * playback -> GalleryDownloader for the Download button.
 *
 * Search extras (v1.1.0): while typing, YouTube suggestions merged with
 * the user's own recent searches show under the search bar; after a video
 * loads, its title, uploader and the related-videos list show below
 * the player (v1.13.3: the list is back after its v1.12.0 removal).
 *
 * Voice search (v1.2.0): the mic button in the search bar listens with
 * SpeechRecognizer and searches what was heard, exactly like typed text.
 * The button is hidden on devices with no recognizer (common on TV boxes
 * without the Google app), and the mic permission is asked only when the
 * button is tapped, never at app start.
 *
 * Home feed (v1.4.0, personalized): on launch the app shows videos
 * related to the user's OWN recent searches (the most recent terms are
 * searched and merged, VidMate-style), with NO header/title on the home.
 * With no search history yet it falls back to the live kiosk feed so
 * the home is never empty. A search replaces the feed; clearing the
 * field restores the cached feed. Tapping any video auto-plays it
 * (playBestStream runs on every load). Every video row has a ⋮ button
 * opening a Download-only menu that opens the download quality sheet
 * for that video, and a small thumbnail on the left (ThumbnailLoader,
 * one 4 MB cache for both lists).
 *
 * Landing page (v1.4.0, VidMate-style): category chips under the search
 * bar (All restores the home feed, the others load a feed for that
 * category), a quick-access row (YouTube, WhatsApp, Facebook, Instagram,
 * Sites — each opens the app if installed, else its website), and a
 * bottom navigation bar (HOME / SHORTS / GAME / MY FILES / ME). The
 * player stays hidden until the first video loads, so the landing page
 * is the feed, not an empty black player. No ads, no sponsored cards.
 *
 * Download quality sheet (v1.12.0, VidMate-style): tapping any Download
 * control (the player's red arrow, a card's download icon, a row's ⋮
 * menu) opens a bottom sheet listing the qualities that actually exist
 * for that video; picking one starts the download. The old auto-shown
 * download popup and its quality spinner are gone.
 *
 * Settings (v1.5.0): the gear button opens SettingsActivity. The
 * Settings default quality pre-highlights its row in the download
 * quality sheet. Every download runs through the Settings gate first
 * (WiFi-only, size limits) — see downloadStreams().
 *
 * Home restyle (v1.6.0, VidMate reference, exact): grey search pill
 * (no red border, no separate SEARCH button — Enter searches), black
 * selected chip, round shortcut icons with one-line labels below and
 * no boxes, large 16:9 video cards with a download icon + ⋮ on the
 * meta line, floating rounded bottom nav (selected tab red). The
 * bottom quality + DOWNLOAD row is GONE: download lives in the
 * quality sheet (v1.12.0) opened from the player's download arrow and
 * from each card's download icon / ⋮ menu. The home feed fallback is
 * fixed too:
 * personalized feed -> live kiosk feed -> idle text, so a failed
 * personalized fetch can never leave the home blank.
 *
 * Update checks live in LiteTubeApp (Application scope), not here. This
 * activity only calls installPendingUpdate() on resume: after the user
 * returns from the "Install unknown apps" settings screen, the
 * already-downloaded APK installs at once instead of re-downloading.
 *
 * Player extras (v1.13.3): the related-videos list is back under the
 * player (it was removed in v1.12.0); fullscreen rotates to landscape
 * and survives rotation (configChanges + saved state); tapping a card
 * shows its thumbnail as a poster at once while streams resolve, the
 * player is pre-warmed after the home feed loads and the start buffer
 * is 1 s; the controller hides after 2 s and the first tap on a playing
 * video only reveals it; quality / subtitles / picture-in-picture live
 * in the bar's ⋮ menu; a Player.Listener shows an error overlay with
 * Retry (one automatic retry on transient network errors); volume and
 * brightness are vertical swipes on the right / left third of the
 * video; when a video ends, an end screen counts down 5 s to the next
 * related video (cancellable, never silent autoplay).
 */
class MainActivity : AppCompatActivity() {

    // v1.13.9: explicit timeouts (connect 15 s, read/write 30 s) for
    // the player data source, instead of OkHttp's 10 s defaults — a
    // slow read on a weak connection used to surface as an instant
    // "network error" with no retry.
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private lateinit var repository: YoutubeRepository
    private lateinit var playerManager: PlayerManager
    /** True once the ExoPlayer has been created (v1.13.2, Issue 1):
     *  the player is built lazily on the first video instead of in
     *  onCreate, so the first frame is not delayed by player setup. */
    private var playerReady = false
    /** The in-flight first-video resolve (loadVideo / process-death
     *  restore): cancelled by closePlayer() so a video closed while
     *  still resolving does not pop back open when the resolve lands
     *  (v1.15.2, P0-7). */
    private var loadStreamJob: Job? = null
    private lateinit var downloader: GalleryDownloader
    private lateinit var resultsAdapter: SearchResultsAdapter
    private lateinit var suggestionsAdapter: SuggestionAdapter
    private lateinit var searchHistory: SearchHistory
    /** User settings (v1.5.0): default quality, WiFi-only, size limits. */
    private lateinit var settings: AppSettings

    private var currentStreams: StreamSet? = null
    private var suggestionJob: Job? = null
    /** True while the results list shows the home feed (not search results). */
    private var showingHomeFeed = false
    /** True while the results list shows a search (v1.13.4): the chips
     *  and shortcuts stay hidden until the user clears the search
     *  (showHome) or picks a category (loadCategory), so search
     *  results keep the full screen. */
    private var searchMode = false
    /** Last successfully loaded feed, so clearing the search field can
     *  restore the home feed without another network call. */
    private var cachedFeedItems: List<VideoItem> = emptyList()
    /** True while the code itself sets the search text (picking a
     *  suggestion): the TextWatcher must not re-fire a suggestion fetch. */
    private var suppressSuggestionRefresh = false
    /** True once the user has tapped the search field themselves
     *  (v1.13.2, Issue 2): only then may a focus gain show the recent
     *  searches — a programmatic focus (e.g. at launch) must not. */
    private var searchFieldTapped = false
    /** Voice search state: the live recognizer, if one is listening. */
    private var speechRecognizer: SpeechRecognizer? = null
    private var listening = false

    private lateinit var searchInput: EditText
    private lateinit var voiceButton: ImageButton
    private lateinit var statusText: TextView
    /** Visible Retry action on the search-error state (v1.15.2, P0-3):
     *  re-runs the last query (doSearch reads the search box, which
     *  still holds the failed query). */
    private lateinit var searchRetryButton: Button
    private lateinit var loadingBar: ProgressBar
    /** Faint "LiteTube" wordmark in the empty results area (v1.13.4). */
    private lateinit var emptyWatermark: TextView
    private lateinit var playerView: PlayerView
    private lateinit var videoTitle: TextView
    private lateinit var videoMeta: TextView
    /** True while the home feed is loading (v1.6.0): the Idle state
     *  must not hide the loading bar mid-load (see observeStates). */
    private var feedLoading = false
    private lateinit var suggestionsHeaderRow: View
    private lateinit var suggestionsHeader: TextView
    private lateinit var clearHistory: TextView
    private lateinit var suggestionsList: RecyclerView
    /** One shared thumbnail loader (one 4 MB cache). */
    private lateinit var thumbnailLoader: ThumbnailLoader
    /** Download quality sheet (v1.12.0): the BottomSheetDialog opened by
     *  any Download control; null while closed. */
    private var qualitySheetDialog: BottomSheetDialog? = null
    /** Last home feed on disk (v1.13.2, Issue 1): shown instantly on
     *  launch while the fresh feed loads in the background. */
    private lateinit var homeFeedCache: HomeFeedCache
    /** Watch history (v1.13.0, §4): SharedPreferences, same pattern
     *  as SearchHistory. */
    private lateinit var watchHistory: WatchHistory
    /** Thumbnail of the currently loaded video, for the history entry
     *  (feed cards carry one; a pasted link has none). */
    private var currentThumbnailUrl = ""
    /** Periodic position save while a video plays (15 s, §4). */
    private var historySaveJob: Job? = null
    /** What the current single download is, so the Done observer can
     *  record it in the local download index (v1.13.0, §2). */
    private var pendingDownloadTitle = ""
    private var pendingDownloadPageUrl = ""
    private var pendingDownloadIsAudio = false
    /** Category chips (v1.4.0). */
    private lateinit var chipAll: TextView
    private lateinit var chipShorts: TextView
    private lateinit var chipMusic: TextView
    private lateinit var chipAction: TextView
    private lateinit var chipGaming: TextView
    private lateinit var chipIndianPop: TextView
    private lateinit var chipComedy: TextView
    private lateinit var downloadsBadge: TextView
    /** (v1.15.29) Badge/completion poll while resumed: single
     *  downloads run in the queue worker now, so the badge must
     *  fall and the Done toast must fire without a screen change. */
    private var downloadsPollJob: kotlinx.coroutines.Job? = null
    private var lastQueueStatuses: Map<String, QueueStatus> = emptyMap()
    private lateinit var playerAutoplayToggle: androidx.appcompat.widget.SwitchCompat
    private lateinit var playerCcButton: TextView
    private lateinit var playerQualityLabel: TextView
    /** Bottom-nav tabs (v1.4.0): labels + icons, same order. */
    private lateinit var bottomTabLabels: List<TextView>
    private lateinit var bottomTabIcons: List<ImageView>

    /** VidMate-style scroll hide (v1.8.0): the top section — search row,
     *  category chips and social shortcuts — that hides when the home
     *  feed scrolls down and comes back on scroll up. */
    private lateinit var topSearchRow: View
    private lateinit var chipsScroll: View
    private lateinit var shortcutsRow: View
    private var topSectionHidden = false
    /** (v1.15.24) Smooth header collapse: per-view height animator,
     *  generation token (a reversed animation must not apply the
     *  old end state) and the natural height/margin to restore. */
    /** (v1.15.25) Sliding header overlay blocks + feed content. */
    private lateinit var feedContent: View
    private lateinit var headerSearchBlock: View
    private lateinit var headerChromeBlock: View
    private var headerAnimator: ValueAnimator? = null
    private var headerAnimToken = 0
    /** Accumulated scroll in one direction; the header only reacts
     *  past a threshold, so tiny wobbles never flicker it. */
    private var scrollAccumDy = 0
    /** Endless scroll (v1.15.24): one load-more at a time per list,
     *  an exhausted flag so a dead end is not retried every scroll,
     *  and a page counter that rotates the home/related queries. */
    private var feedLoadMoreJob: Job? = null
    private var feedLoadMoreExhausted = false
    private var homeMorePage = 0
    /** Bumped on every fresh list; a load-more batch that lands
     *  after the user switched lists is discarded. */
    private var feedGeneration = 0
    private var relatedLoadMoreJob: Job? = null
    private var relatedLoadMoreExhausted = false
    private var relatedMorePage = 0

    /** Natural player controls (v1.9.0): double-tap seek feedback pills
     *  inside the controller layout, plus the centre play/pause icon
     *  (v1.12.0) that flashes after a tap toggle. One shared hide timer
     *  (~700ms) covers pills and icon. */
    private lateinit var seekBackLabel: TextView
    private lateinit var seekForwardLabel: TextView
    private lateinit var centerPlayPauseIcon: ImageView
    private lateinit var centerTransportRow: View
    private lateinit var centerPlayPauseButton: ImageButton
    private var seekAccumMs = 0L
    private var seekAccumAtMs = 0L
    private val hideSeekFeedbackRunnable = Runnable {
        seekBackLabel.visibility = View.GONE
        seekForwardLabel.visibility = View.GONE
        if (::centerPlayPauseIcon.isInitialized) centerPlayPauseIcon.visibility = View.GONE
    }

    /** Player state (v1.11.0, P0-1/P0-2/P0-3). */
    private lateinit var feedSection: ViewGroup
    private lateinit var playerSection: View
    private lateinit var playerFrame: View
    /** Scrollable content under the sticky player (v1.13.6, §3):
     *  title, meta and the related list — the player frame stays
     *  fixed above it. */
    private lateinit var playerScrollContent: View
    /** Screen-off handover (v1.13.6, §1): while the screen is off
     *  the audio lives in PlaybackService; these remember where to
     *  resume when the user comes back. */
    private var handedOverToService = false
    private var handedOverPageUrl: String? = null
    private var handedOverPositionMs = 0L
    private lateinit var bottomNav: View
    private lateinit var playerCloseButton: ImageButton
    private lateinit var playerSpeedButton: Button
    private lateinit var playerFullscreenButton: ImageButton
    private var isFullscreen = false
    /** Index into PLAYBACK_SPEEDS; 3 = 1.0x. */
    private var currentSpeedIndex = 3
    /** Custom speed from the long-press dialog (v1.13.0, §6a); null
     *  means "use PLAYBACK_SPEEDS[currentSpeedIndex]". */
    private var customSpeed: Float? = null
    /** Screen/controller lock (v1.13.0, §6a). */
    private var isControllerLocked = false
    private var currentIsLocalFile = false
    /** True on an Android TV / Fire TV box (UiModeManager): the lock
     *  button pins the controller there instead of the orientation. */
    private var isTelevision = false
    /** Related videos under the player (v1.13.3): the same cards as the
     *  feed, fed by the already-resolved streams.relatedItems. */
    private lateinit var relatedHeader: TextView
    private lateinit var relatedList: RecyclerView
    private lateinit var relatedAdapter: SearchResultsAdapter
    /** Instant poster (v1.13.3): the tapped card's thumbnail, shown
     *  while streams resolve; hidden on READY / first frame. */
    private lateinit var playerPoster: ImageView
    /** Playback error overlay + Retry (v1.13.3). */
    private lateinit var playerErrorOverlay: View
    private lateinit var playerErrorText: TextView
    /** (v1.14.3 Stage V, item 59) Hidden SABR debug line: a
     *  TextView built in code on top of the player (this working
     *  copy has no res/, so there is no layout to add it to),
     *  GONE until a long-press on the player toggles it. It shows
     *  the live SABR session facts — never a token value. */
    private var sabrDebugText: TextView? = null
    private var sabrDebugVisible = false
    /** End screen (v1.13.3): next related video + 5 s countdown. */
    private lateinit var endScreenOverlay: View
    private lateinit var upNextTitle: TextView
    private lateinit var upNextCountdown: TextView
    private var endScreenJob: Job? = null
    /** The video the end screen offers (v1.13.3). */
    private var pendingNextVideo: VideoItem? = null
    /** Volume/brightness swipe indicator (v1.13.3). */
    private lateinit var gestureIndicator: TextView
    private val hideGestureIndicatorRunnable = Runnable {
        if (::gestureIndicator.isInitialized) gestureIndicator.visibility = View.GONE
    }
    /** Current playback quality + subtitle choice (v1.13.3): the
     *  media item is rebuilt from these at the current position
     *  whenever either changes. */
    private var currentQuality: PlaybackQuality = PlaybackQuality.Auto
    private var currentSubtitle: MediaItem.SubtitleConfiguration? = null
    /** One automatic retry per VIDEO, on transient network errors
     *  only (v1.13.3); the budget is per video, not per load
     *  (v1.13.11) — a re-resolve of the same video must not reset
     *  it, or a persistently failing network would retry forever.
     *  playBestStream resets it only when the video changes. */
    private var playerAutoRetried = false
    /** (v1.13.11) One automatic 360p downgrade per video, on network
     *  errors — a 720p stream that stalls for 30 s often plays fine
     *  at 360p. Same per-video budget as playerAutoRetried. */
    private var playerTried360pFallback = false
    /** (v1.13.12) One automatic AVC-only retry per video, on decoder
     *  errors — the chosen pair used a codec this device cannot
     *  decode (usually AV1). Same per-video budget as the flags
     *  above; reset in playBestStream when the video changes. */
    private var playerTriedAvcFallback = false
    /** (v1.13.12) One automatic re-resolve per video, on HTTP 403 —
     *  googlevideo URLs expire, and a fresh resolve gives fresh URLs.
     *  Same per-video budget as the flags above. */
    private var playerTriedResolveOn403 = false
    /** (v1.14.0) One SABR session refresh per video, on attestation /
     *  reload-request / 403 failures — a fresh re-resolve mints a
     *  fresh poToken and builds a new SABR session + manifest. Same
     *  per-video budget as the flags above; reset in playBestStream
     *  when the video changes. */
    private var playerTriedSabrRefresh = false
    /** (v1.15.13) One direct-client (visionos) re-resolve per video
     *  when SABR attestation still fails after the refresh: visionos
     *  returns direct URLs with no PO token, so playback can proceed
     *  even while SABR attestation is refused. */
    private var playerTriedDirectClientFallback = false
    /** (v1.14.0) One SABR low-quality re-request per video, on other
     *  SABR load failures — a new SABR source at 480p (track pin) at
     *  the same position. Same per-video budget as above. */
    private var playerTriedSabrLowQuality = false
    /** (v1.15.3, P1-5) One SABR codec-exclusion rebuild per video, on
     *  decoder errors — rebuild the manifest without the failed
     *  codec before spending the refresh (a re-resolve would pick
     *  the same codec and fail the same way). Same per-video budget
     *  as the flags above; reset in playBestStream. */
    private var playerTriedSabrCodecFallback = false
    /** (v1.15.6) One SABR retry per video, after a DIRECT source
     *  failed to parse (3003) or returned non-video bytes: the
     *  direct URLs may be stale while SABR still works. Same
     *  per-video budget as the flags above; reset in playBestStream
     *  when the video changes. */
    private var playerTriedSabrAfterDirectFail = false
    /** (v1.15.12) One subtitle-off SABR retry per video: a merged
     *  subtitle source must never kill playback (Guzarish v1.15.11:
     *  subs=1, SABR probe empty, 3003 from the subtitle child's
     *  container sniffing). Same per-video budget as above. */
    private var playerTriedSabrNoSubtitles = false
    /** (v1.15.9) Per-video attempt trail: compact branch
     *  transitions + reasons, so the error overlay shows the WHOLE
     *  ladder — not only the last branch. On v1.15.8 Guzarish
     *  failed with code 3003 on branch=sabr and nothing said how
     *  the set got SABR streams at all (the direct path's guard
     *  2000, the re-resolve and the flip were invisible). Entries
     *  are appended in playBestStream (set facts), playSource
     *  (branch) and onPlayerError (failure + what it launches);
     *  the detail line shows the last 4, the full trail is logged
     *  on every error. Reset in playBestStream when the video
     *  changes; capped at 8 entries (oldest dropped). Format:
     *  `set:D<directVideo>/S<sabrVideo>+<sabrAudio>` for the set
     *  an attempt played from, `play:<branch>` for the source,
     *  `err:<code>:<source>` for each failure, and
     *  `direct>sabr|noSABR|resolve|alt|overlay` /
     *  `sabr:<kind>refresh|low480|direct|overlay` for the recovery
     *  each failure launches. */
    private val playbackAttemptTrail = mutableListOf<String>()
    /** (v1.15.7) One automatic re-resolve per video, when a direct
     *  URL returns non-video bytes and no SABR source exists in the
     *  set: the fork resolves SABR-or-direct, never both, so the
     *  SABR fallback cannot help a direct-only set — fresh URLs
     *  are the only remaining recovery (a fresh player response
     *  may also flip the resolve to the SABR branch). Same
     *  per-video budget as the flags above; reset in playBestStream
     *  when the video changes. */
    private var playerTriedResolveOnNonVideo = false
    /** (v1.15.8) One alternate-progressive-itag attempt per video,
     *  on the FINAL direct-parse failure (after the one-shot
     *  re-resolve): the Guzarish XML came back even from fresh
     *  URLs, so the fault may be itag-specific. Auto + Single
     *  only. Same per-video budget as the flags above; reset in
     *  playBestStream when the video changes. */
    private var playerTriedAltProgressiveItag = false
    /** (v1.15.7) Why the direct-parse SABR fallback missed, for
     *  the overlay: set when sabrSourceFor returns null on a
     *  direct parse failure, cleared on every fresh source
     *  attempt in playBestStream. */
    private var lastDirectSabrMissReason: String? = null
    /** (v1.15.6) The no-first-frame watchdog for the current source
     *  attempt: a stall with no error overlay (Goldmines shape) used
     *  to be invisible. Cancelled on first frame / error / close. */
    private var stallWatchdogJob: Job? = null
    /** (v1.15.3, P1-5) Sample mime types excluded from the SABR
     *  manifest after a decoder failure (e.g. "video/av01").
     *  Threaded into sabrSourceFor's manifest build; reset per video. */
    private val sabrExcludedCodecs = mutableSetOf<String>()
    /** (v1.15.3, P1-4) True while the first-play 720p cap on a SABR
     *  Auto source is active; lifted on the first rendered frame. */
    private var sabrInitialCapApplied = false
    /** (v1.15.3, P1-6) Why the last SABR source build failed, for the
     *  error overlay's detail line — null when the source built or
     *  no SABR source was attempted. Set by sabrSourceFor, read by
     *  playBestStream's no-source branch. */
    private var sabrSourceFailureReason: String? = null
    /** (v1.15.5) True when the source currently playing came from
     *  the direct-video-only fallback ([directVideoOnlyFallback]),
     *  so the error detail line and the debug line can name the path
     *  that actually played. Reset per video in playBestStream. */
    private var directVideoOnlyFallbackUsed = false
    /** (v1.14.3 Stage IV, item 47) True once the current playback
     *  attempt has rendered its first frame. A SABR LOAD failure
     *  before this is a start-up failure (re-resolve once with a
     *  fresh poToken); after it, a mid-playback failure (low-quality
     *  rebuild). Reset on every fresh attempt (new video in
     *  playBestStream, re-resolve in retryCurrentVideo) — NOT on a
     *  quality switch, which rebuilds mid-playback. There is no
     *  chunkIndex visible from the Activity; the first frame is the
     *  spec's proxy for "chunkIndex exists". */
    private var playerRenderedFirstFrame = false
    /** The page URL the retry flags belong to (v1.13.11). */
    private var lastPlayedPageUrl: String? = null
    /** The URL currently handed to ExoPlayer (v1.13.11): the 360p
     *  fallback is skipped when the failed URL already IS 360p. For
     *  a merged source this is the video URL. Set by playSource(). */
    private var currentPlaybackUrl: String? = null
    /** (v1.14.0) The source currently handed to ExoPlayer, as
     *  playSource() built it: onPlayerError and
     *  applyQualityTrackConstraints need to know whether it is SABR
     *  (no URL, quality chosen by the SABR request). For a SABR
     *  source currentPlaybackUrl is the "sabr:<videoId>" identity. */
    private var currentPlaybackSource: PlaybackSource? = null
    /** Player pre-warm job (v1.13.3, §3): building the ExoPlayer on a
     *  background thread after the home feed loads. */
    private var prewarmJob: Job? = null
    /** Position to seek to once the restored / retried video is Ready
     *  (v1.13.3): rotation restore and mid-playback retry share it. */
    private var pendingSeekMs: Long? = null
    /** True when a restored video was fullscreen (v1.13.3). */
    private var pendingRestoreFullscreen = false
    /** Volume/brightness swipe state (v1.13.3): which third the drag
     *  started in, and the values it started from. */
    private var swipeGesture = SwipeGesture.NONE
    private var swipePassedToParent = false
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeStartVolume = 0
    private var swipeStartBrightness = 0.5f
    private var audioManager: AudioManager? = null
    /** The Player.Listener (v1.13.3): first frame, end of video and
     *  playback errors. Attached once per player in
     *  attachPlayerListener(). */
    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // (v1.15.26) Video/song chal raha ho to screen off na ho;
            // pause/end par normal timeout wapas.
            if (isPlaying) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) hidePlayerPoster()
            if (playbackState == Player.STATE_ENDED) onVideoEnded()
        }

        override fun onRenderedFirstFrame() {
            playerRenderedFirstFrame = true
            // (v1.15.6) A frame rendered: the stall watchdog's job
            // is done for this attempt.
            stallWatchdogJob?.cancel()
            // (v1.15.3, P1-4) Lift the first-play 720p cap now that a
            // frame has rendered: Auto may climb from here. Only
            // while the quality is still Auto — a user-picked Dash
            // pin must survive its own first frame.
            if (sabrInitialCapApplied && currentQuality == PlaybackQuality.Auto) {
                sabrInitialCapApplied = false
                clearTrackSizeConstraints()
            }
            hidePlayerPoster()
        }

        override fun onPlayerError(error: PlaybackException) {
            // (v1.15.6) An error arrived: the stall watchdog's job
            // is done for this attempt.
            stallWatchdogJob?.cancel()
            // v1.13.9: log the real error code — the overlay only ever
            // showed the generic "Check your connection" string, so no
            // report was ever diagnosable. getErrorCodeName is Media3's
            // static human-readable form of the code.
            // (v1.14.3 Stage IV, item 52) Log the full cause chain
            // (and pass the throwable) — a bare cause hid which SABR
            // step actually failed.
            Log.e("MainActivity", "onPlayerError: code=${error.errorCode} (${PlaybackException.getErrorCodeName(error.errorCode)}) causeChain=${causeChain(error)}", error)
            // (v1.15.9) Trail every failure with the source that was
            // playing: the overlay's last branch alone cannot show
            // how the ladder got there.
            trail("err:${error.errorCode}:${if (currentPlaybackSource is PlaybackSource.Sabr) "sabr" else "direct"}")
            // (v1.15.10) Diagnostics: persist the error with the
            // trail, so the copy-diagnostics button reports this
            // failure even after the ladder rebuilds the source.
            // The cause message is capped: a 3003's is the same
            // generic extractor text every time.
            val causeMsg = error.cause?.message?.takeIf { it.isNotBlank() }?.take(120)
            PlaybackDiagnostics.recordError(
                error.errorCode,
                PlaybackException.getErrorCodeName(error.errorCode),
                (error.cause?.javaClass?.simpleName ?: "") +
                    (causeMsg?.let { ": $it" } ?: "")
            )
            // (v1.15.29) A local file (My Files) has no online
            // recovery: SABR, re-resolve and the 360p/merged
            // downgrades all need stream URLs this file does not
            // have. Show the overlay at once; Retry replays the
            // same content:// URI through the local data source.
            if (currentIsLocalFile) {
                trail("local>overlay")
                showPlayerError(
                    getString(R.string.player_error_playback),
                    playerErrorDetail(error)
                )
                return
            }
            // (v1.14.0) SABR session errors FIRST, before the URL
            // fallbacks: a SABR source has no URL, so every lookup
            // below returns null and the once-per-video URL flags
            // would be spent for nothing. Recovery ladder, one step
            // per video (v1.14.3 Stage IV, item 47):
            //  1. attestation / reload-request / 403 -> re-resolve
            //     once with a fresh poToken (retryCurrentVideo: a
            //     fresh resolve mints a fresh token through the
            //     resolver the real info reloader in
            //     YoutubeRepository uses, and builds a new SABR
            //     session + manifest from it);
            //  2. a SABR LOAD failure BEFORE the first frame rendered
            //     -> the same one re-resolve with a fresh poToken
            //     (same playerTriedSabrRefresh budget as step 1);
            //  3. any other SABR load failure (mid-playback) -> one
            //     re-request at a lower quality (480p track pin) via
            //     a new SABR source at the same position;
            //  4. both budgets spent -> a direct-only source on the
            //     last resolved set (normally a no-op: direct was
            //     already tried when the SABR source was picked);
            //  5. budget spent -> the error overlay with the
            //     specific headline (item 50), never the URL
            //     fallbacks (they cannot help a SABR source).
            if (currentPlaybackSource is PlaybackSource.Sabr && playerReady) {
                val kind = sabrFailureKind(error)
                Log.w("MainActivity", "onPlayerError: SABR failure $kind (code=${error.errorCode}) causeChain=${causeChain(error)}")
                // (v1.15.3, P1-5) SABR decoder error: the chosen codec
                // failed (usually AV1 on a box without an AV1
                // decoder). Rebuild the manifest WITHOUT that codec
                // before spending the refresh — a re-resolve would
                // pick the same codec and fail the same way, and the
                // 480p pin below keeps the codec too.
                if (!playerTriedSabrCodecFallback && isSabrDecoderError(error)) {
                    val codec = failedSabrCodec(error)
                    if (codec != null && codec !in sabrExcludedCodecs) {
                        playerTriedSabrCodecFallback = true
                        sabrExcludedCodecs += codec
                        sabrInitialCapApplied = false
                        clearTrackSizeConstraints()
                        Log.w("MainActivity", "onPlayerError: SABR decoder failure, excluding codec $codec and rebuilding")
                        trail("sabr:${kind}>codec:$codec")
                        val streams = currentStreams
                        val rebuilt = streams?.let { playbackSourceFor(currentQuality, it) }
                        if (rebuilt != null) {
                            hidePlayerError()
                            val position = playerManager.player.currentPosition
                            val wasPlaying = playerManager.player.isPlaying
                            playSource(rebuilt, listOfNotNull(currentSubtitle), position, wasPlaying)
                            applyQualityTrackConstraints(currentQuality)
                        } else {
                            showPlayerError(sabrErrorHeadline(kind, error), playerErrorDetail(error))
                        }
                        return
                    }
                }
                // (v1.15.12) Subtitle child failure FIRST: when a
                // subtitle was merged and the SABR probe is empty
                // (chunk loading never started), the 3003 came from
                // the subtitle source, not SABR. Retry the same SABR
                // source without subtitles before spending refresh /
                // low-quality budgets on the wrong culprit.
                if (!playerTriedSabrNoSubtitles && currentSubtitle != null &&
                    !SabrProbe.chunkSourceCalled
                ) {
                    playerTriedSabrNoSubtitles = true
                    trail("sabr:${kind}>nosubs")
                    Log.i("MainActivity", "onPlayerError: SABR retry without subtitles (probe empty, subs merged)")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        currentPlaybackSource!!, emptyList(), position, wasPlaying
                    )
                    applyQualityTrackConstraints(currentQuality)
                    return
                }
                // (v1.15.14) Attestation refusal -> direct-client
                // (visionos) fallback FIRST, no SABR refresh: the
                // fresh-minter refresh was proven futile on-device
                // (v1.15.12 + v1.15.13, same trail), and Media3's
                // loader retries + track fallback (247 -> 278)
                // delayed the second error so long the fallback
                // behind the refresh never visibly fired. One SABR
                // try, then direct. If the visionos set is also
                // SABR-only, its attestation error falls through to
                // the refresh below (flag already spent), so the
                // ladder stays bounded: <=2 SABR tries + 1 direct.
                if (kind == SabrFailureKind.ATTESTATION &&
                    !playerTriedDirectClientFallback && currentStreams != null
                ) {
                    playerTriedDirectClientFallback = true
                    trail("sabr:${kind}>visionos")
                    Log.i("MainActivity", "onPlayerError: attestation refused, re-resolving via visionos direct client")
                    PoTokenGenerator.invalidateMinter()
                    showPlayerError(
                        sabrErrorHeadline(kind, error),
                        playerErrorDetail(error)
                    )
                    val url = currentStreams!!.pageUrl
                    if (playerReady) pendingSeekMs = playerManager.player.currentPosition
                    lifecycleScope.launch {
                        repository.loadStreamWithClient(url, "visionos")
                    }
                    return
                }
                if (!playerTriedSabrRefresh &&
                    (kind == SabrFailureKind.ATTESTATION ||
                        kind == SabrFailureKind.RELOAD ||
                        kind == SabrFailureKind.FORBIDDEN)
                ) {
                    playerTriedSabrRefresh = true
                    trail("sabr:${kind}>refresh")
                    Log.i("MainActivity", "onPlayerError: SABR refresh — re-resolving with fresh poToken")
                    // (v1.15.13) Attestation refusal poisons the
                    // whole minter: discard it, don't just clear
                    // the cached token.
                    PoTokenGenerator.invalidateMinter()
                    // (Stage IV, item 50) The 403 / reload headline
                    // says "Retrying…" — shown DURING the refresh,
                    // not only after it fails. retryCurrentVideo()
                    // hides the overlay when the re-resolve starts.
                    showPlayerError(
                        sabrErrorHeadline(kind, error),
                        playerErrorDetail(error)
                    )
                    lifecycleScope.launch {
                        delay(1500)
                        if (currentStreams != null && playerReady) retryCurrentVideo()
                    }
                    return
                }
                if (!playerTriedSabrRefresh && kind == SabrFailureKind.LOAD &&
                    !playerRenderedFirstFrame
                ) {
                    playerTriedSabrRefresh = true
                    trail("sabr:${kind}>refresh")
                    Log.i("MainActivity", "onPlayerError: SABR refresh — re-resolving with fresh poToken")
                    PoTokenGenerator.invalidateCachedToken()
                    showPlayerError(
                        sabrErrorHeadline(kind, error),
                        playerErrorDetail(error)
                    )
                    lifecycleScope.launch {
                        delay(1500)
                        if (currentStreams != null && playerReady) retryCurrentVideo()
                    }
                    return
                }
                if (!playerTriedSabrLowQuality && kind == SabrFailureKind.LOAD) {
                    playerTriedSabrLowQuality = true
                    trail("sabr:${kind}>low480")
                    Log.i("MainActivity", "onPlayerError: SABR low-quality pin 480p")
                    hidePlayerError()
                    currentQuality = PlaybackQuality.Dash(480)
                    // Pin the track selector so the new SABR source
                    // selects the 480p rendition: the period's track
                    // selection drives SabrClient.selectFormat, so the
                    // re-request carries the lower preferred format.
                    // applyQualityTrackConstraints() is a no-op for
                    // SABR Auto sources, so this pin survives reapply()
                    // (for a Dash quality it is re-applied there, item
                    // 48); playBestStream / reapply() clear it when the
                    // quality goes back to Auto.
                    pinTrackSize(480)
                    reapplyPlaybackAtCurrentPosition()
                    return
                }
                val directOnly = currentStreams?.let {
                    playbackSourceForDirectOnly(currentQuality, it)
                }
                if (directOnly != null) {
                    Log.i("MainActivity", "onPlayerError: SABR direct-only fallback")
                    trail("sabr:${kind}>direct")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        directOnly, listOfNotNull(currentSubtitle),
                        position, wasPlaying
                    )
                    applyQualityTrackConstraints(currentQuality)
                    return
                }
                // (v1.15.13) SABR budget spent (attestation still
                // refused after a fresh-minter refresh): one
                // re-resolve through the visionos client, which
                // returns direct URLs and needs no PO token. The
                // repository restores the configured client after.
                if (!playerTriedDirectClientFallback && currentStreams != null) {
                    playerTriedDirectClientFallback = true
                    trail("sabr:${kind}>visionos")
                    Log.i("MainActivity", "onPlayerError: SABR failed, re-resolving via visionos direct client")
                    showPlayerError(
                        sabrErrorHeadline(kind, error),
                        playerErrorDetail(error)
                    )
                    val url = currentStreams!!.pageUrl
                    if (playerReady) pendingSeekMs = playerManager.player.currentPosition
                    lifecycleScope.launch {
                        repository.loadStreamWithClient(url, "visionos")
                    }
                    return
                }
                Log.i("MainActivity", "onPlayerError: SABR showing error overlay (budget spent)")
                trail("sabr:${kind}>overlay")
                showPlayerError(
                    sabrErrorHeadline(kind, error),
                    playerErrorDetail(error)
                )
                return
            }
            // (v1.13.11) Slow-connection fallback FIRST, on any network
            // error (failed / timed out / bad HTTP status): retry once
            // at 360p progressive before giving up — a 720p stream
            // that stalls for 30 s often plays fine at 360p. Skipped
            // when the failed URL already IS 360p (same URL again
            // would just fail again), and only once per video.
            val networkError = error.errorCode ==
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode ==
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode ==
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
            val streams = currentStreams
            // (v1.15.6) A direct source that cannot be parsed (3003)
            // or returned non-video bytes: the direct URLs may be
            // stale while SABR still works — try a SABR source once
            // before the 360p / merged downgrades, which reuse the
            // same bad URLs. One attempt per video; when the set has
            // no SABR source, fall through to the downgrades below.
            val directParseFailure = error.errorCode ==
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                isDirectNonVideoError(error)
            if (directParseFailure && !playerTriedSabrAfterDirectFail &&
                streams != null && playerReady
            ) {
                val sabr = sabrSourceFor(streams)
                if (sabr != null) {
                    playerTriedSabrAfterDirectFail = true
                    Log.i(
                        "MainActivity",
                        "onPlayerError: direct parse failure, trying SABR once"
                    )
                    trail("direct>sabr")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        sabr, listOfNotNull(currentSubtitle),
                        position, wasPlaying
                    )
                    applyQualityTrackConstraints(currentQuality)
                    return
                }
                // (v1.15.7) No SABR source in this set — the fork
                // resolves SABR-or-direct, never both
                // (ensureStreamsAreCached), so a direct-only set
                // has no SABR streams by construction. Name the
                // miss instead of failing silently into the
                // downgrades, which reuse the same bad URLs.
                lastDirectSabrMissReason = sabrSourceFailureReason
                Log.w(
                    "MainActivity",
                    "onPlayerError: direct parse failure, no SABR source " +
                        "(${sabrSourceFailureReason ?: "?"}) " +
                        "sabrVideo=${streams.sabrVideoCount} " +
                        "sabrAudio=${streams.sabrAudioCount} " +
                        "streamType=${streams.streamType} for ${streams.pageUrl}"
                )
                trail("direct>noSABR")
            }
            // (v1.15.7) No SABR source in this set: fresh URLs are
            // the only remaining recovery — same one-shot re-resolve
            // as the 403 path. A fresh player response may also flip
            // the resolve to the SABR branch.
            if (directParseFailure && !playerTriedResolveOnNonVideo &&
                streams != null && playerReady
            ) {
                playerTriedResolveOnNonVideo = true
                trail("direct>resolve")
                Log.i(
                    "MainActivity",
                    "onPlayerError: direct non-video bytes, re-resolving once for fresh URLs"
                )
                lifecycleScope.launch {
                    delay(1500)
                    if (currentStreams != null && playerReady) retryCurrentVideo()
                }
                return
            }
            if (networkError && !playerTried360pFallback && streams != null && playerReady) {
                val fallback = QualitySelector.selectVideo(
                    streams.videoStreams, DownloadQuality.P360
                )?.stream?.url
                if (fallback != null && fallback != currentPlaybackUrl) {
                    playerTried360pFallback = true
                    Log.i("MainActivity", "onPlayerError: 360p fallback")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    // (Phase 1, v1.15.15) Through playSource so
                    // currentPlaybackSource/Url stay in sync for
                    // the next error's recovery + diagnostics
                    // (playSource also resets the direct probe).
                    playSource(
                        PlaybackSource.Single(fallback),
                        listOfNotNull(currentSubtitle),
                        position, wasPlaying
                    )
                    return
                }
                // (v1.13.12) Merged playback has no progressive stream
                // to fall back to — the P360 lookup above is always
                // null there. Retry the merged pair at a lower height
                // instead: a 1080p merged stream that stalls for 30 s
                // often plays at 480p. Only once per video, and never
                // the same pair again.
                val downgrade = QualitySelector.selectMergedPair(
                    streams.videoStreams, streams.audioStreams, maxHeight = 480
                )?.takeIf { it.video.url != currentPlaybackUrl }
                    ?: QualitySelector.selectMergedPair(
                        streams.videoStreams, streams.audioStreams, maxHeight = 360
                    )?.takeIf { it.video.url != currentPlaybackUrl }
                if (downgrade != null) {
                    playerTried360pFallback = true
                    Log.i("MainActivity", "onPlayerError: 360p fallback")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        PlaybackSource.Merged(downgrade.video, downgrade.audio),
                        listOfNotNull(currentSubtitle), position, wasPlaying
                    )
                    return
                }
            }
            // (v1.13.12) Decoder errors: the chosen pair uses a codec
            // this device cannot decode (usually AV1 on a TV/box
            // without AV1 hardware). Retry once with an AVC-only
            // merged pair instead of showing the overlay at once.
            val decoderError = error.errorCode ==
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode ==
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                error.errorCode ==
                PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
            if (decoderError && !playerTriedAvcFallback && streams != null && playerReady) {
                val avcPair = QualitySelector.selectMergedPair(
                    streams.videoStreams, streams.audioStreams, avcOnly = true
                )?.takeIf { it.video.url != currentPlaybackUrl }
                if (avcPair != null) {
                    playerTriedAvcFallback = true
                    Log.i("MainActivity", "onPlayerError: AVC fallback")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        PlaybackSource.Merged(avcPair.video, avcPair.audio),
                        listOfNotNull(currentSubtitle), position, wasPlaying
                    )
                    return
                }
            }
            // One automatic retry on a transient network error (a
            // dropped connection mid-video).
            val transient = error.errorCode ==
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode ==
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            if (transient && !playerAutoRetried && currentStreams != null) {
                playerAutoRetried = true
                lifecycleScope.launch {
                    delay(1500)
                    if (currentStreams != null && playerReady) retryCurrentVideo()
                }
            } else if (error.errorCode ==
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                !playerTriedResolveOn403 && currentStreams != null
            ) {
                // (v1.13.12) A 403 usually means the googlevideo URLs
                // expired — re-resolve once for fresh URLs instead of
                // showing the overlay at once. Anything else shows the
                // error overlay with Retry.
                playerTriedResolveOn403 = true
                lifecycleScope.launch {
                    delay(1500)
                    if (currentStreams != null && playerReady) retryCurrentVideo()
                }
            } else {
                // (v1.15.8) Last direct recovery, before the overlay:
                // one DIFFERENT progressive itag from the (fresh)
                // set. The Guzarish XML came back even after the
                // one-shot re-resolve, so a stale URL is not the
                // cause — but the fault may be itag-specific (the
                // fork's Reel fallback usually carries both itag 18
                // and 22). Auto + Single only, once per video.
                // A different CLIENT is deliberately not attempted
                // here: the client is global state set once in
                // YoutubeRepository, and the Reel fallback already
                // IS the alternate-client path — if both its itags
                // return XML, the overlay below names the document
                // (body=) so the next step is fork-side, with
                // evidence, instead of another blind retry.
                val altUrl = if (directParseFailure && !playerTriedAltProgressiveItag &&
                    streams != null && playerReady &&
                    currentPlaybackSource is PlaybackSource.Single &&
                    currentQuality == PlaybackQuality.Auto
                ) {
                    alternateProgressiveUrl(streams, currentPlaybackUrl)
                } else null
                if (altUrl != null) {
                    playerTriedAltProgressiveItag = true
                    trail("direct>alt")
                    Log.i("MainActivity", "onPlayerError: alternate progressive itag")
                    hidePlayerError()
                    val position = playerManager.player.currentPosition
                    val wasPlaying = playerManager.player.isPlaying
                    playSource(
                        PlaybackSource.Single(altUrl), listOfNotNull(currentSubtitle),
                        position, wasPlaying
                    )
                    PlayerManager.recordDirectBranch("auto/progressive-alt")
                    return
                }
                // (v1.15.9) Trail the final overlay: the detail line
                // is built here, so this entry is the last one it
                // shows.
                trail("direct>overlay")
                showPlayerError(
                    getString(R.string.player_error_playback),
                    playerErrorDetail(error)
                )
            }
        }
    }

    /** Playback quality choice (v1.13.3): Auto is the old behaviour
     *  (best progressive ≤1080p, DASH manifest, first stream); a
     *  Progressive height plays that exact combined stream; a Dash
     *  height plays the DASH manifest with the track selector pinned
     *  to that height. (v1.13.10) Dash heights now include 1440p and
     *  2160p, gated on "a video-only stream exists at that height in
     *  ANY codec + a DASH manifest URL" — NOT on the AVC-only
     *  selectDash() gate, because the manifest needs no muxing and
     *  ExoPlayer plays VP9/AV1 tracks from it natively; AudioOnly
     *  plays the best audio stream. (v1.13.11) Auto never plays a
     *  lone video-only stream any more: with no progressive stream it
     *  plays a video+audio pair merged by ExoPlayer (see
     *  PlaybackSource); the lone video-only URL survives only as the
     *  last resort when no audio stream exists at all. */
    private sealed interface PlaybackQuality {
        data object Auto : PlaybackQuality
        data class Progressive(val height: Int) : PlaybackQuality
        data class Dash(val height: Int) : PlaybackQuality
        data object AudioOnly : PlaybackQuality
    }

    /** Volume/brightness swipe zones (v1.13.3). */
    private enum class SwipeGesture { NONE, VOLUME, BRIGHTNESS }

    companion object {
        private const val LEGACY_STORAGE_REQUEST = 1001
        private const val VOICE_REQUEST = 1002
        /** Menu item id for the row ⋮ menu's only entry, Download. */
        private const val MENU_SHARE_ID = 1
        /** Row ⋮ menu: "Play as Music" (v1.13.0, §1). */
        private const val MENU_PLAY_AS_MUSIC_ID = 2
        private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        /** Wait after the last keystroke before asking YouTube for
         *  suggestions, so one request per pause instead of per letter. */
        private const val SUGGESTION_DEBOUNCE_MS = 300L
        /** Most keyword rows shown under the search bar at once. */
        private const val MAX_SUGGESTIONS = 8
        /** Bottom-nav tab indexes, matching selectBottomTab(). */
        private const val TAB_HOME = 0
        private const val TAB_SHORTS = 1
        private const val TAB_GAME = 2
        private const val TAB_FILES = 3
        private const val TAB_ME = 4
        /** Category-feed search terms (chips + bottom nav). These are
         *  navigation, not user searches: they are never saved to the
         *  search history. */
        private const val QUERY_SHORTS = "shorts videos"
        private const val QUERY_MUSIC = "music"
        private const val QUERY_ACTION = "action movie trailers"
        private const val QUERY_GAMING = "gaming videos"
        private const val QUERY_INDIAN_POP = "indian pop music"
        private const val QUERY_COMEDY = "comedy videos"
        /** Controller auto-hide (layout show_timeout="2000"). */
        private const val CONTROLLER_TIMEOUT_MS = 2000
        /** "More" (⋮) menu item ids (v1.13.3): quality, subtitles, PiP. */
        private const val MENU_QUALITY_AUTO = 101
        private const val MENU_QUALITY_1080 = 102
        private const val MENU_QUALITY_720 = 103
        private const val MENU_QUALITY_480 = 104
        private const val MENU_QUALITY_360 = 105
        private const val MENU_QUALITY_AUDIO = 106
        /** (v1.13.10) 1440p/2160p DASH menu ids — 107/108 are free
         *  (MENU_QUALITY_AUDIO is 106, subtitles start at 201). */
        private const val MENU_QUALITY_1440 = 107
        private const val MENU_QUALITY_2160 = 108
        private const val MENU_SUBTITLE_OFF = 201
        private const val MENU_SUBTITLE_BASE = 210
        private const val MENU_PIP = 301
        private const val MENU_PLAYER_MUSIC = 302
        private const val MENU_PLAYER_SHARE = 303
        /** End-screen countdown before the next video plays (v1.13.3). */
        private const val END_SCREEN_COUNTDOWN_SECONDS = 5
        /** Saved-state keys for the rotation / process-death restore
         *  (v1.13.3): the video URL + position + fullscreen flag. */
        private const val KEY_RESTORE_URL = "restore_url"
        private const val KEY_RESTORE_TITLE = "restore_title"
        private const val KEY_RESTORE_UPLOADER = "restore_uploader"
        private const val KEY_RESTORE_THUMBNAIL = "restore_thumbnail"
        private const val KEY_RESTORE_POSITION_MS = "restore_position_ms"
        private const val KEY_RESTORE_FULLSCREEN = "restore_fullscreen"
        /** "Continue watching" cards at the top of the home feed
         *  (v1.13.0, §4); the row is omitted when history is empty. */
        private const val MAX_CONTINUE_WATCHING = 5
        /** Rows from the end that trigger load-more (v1.15.24). */
        private const val LOAD_MORE_THRESHOLD = 6
        /** Intent extras FilesActivity sends when a local file is
         *  played (v1.13.0, §2): the content:// URI + display name. */
        const val EXTRA_LOCAL_URI = "local_uri"
        const val EXTRA_LOCAL_TITLE = "local_title"
        /** Player height in the player state (matches the layout). */
        private const val PLAYER_HEIGHT_DP = 220
        /** Speeds cycled by the controller's speed button (v1.11.0;
         *  extended to 0.25×–3× in v1.13.0, §6a — VidMate's range).
         *  Long-press opens the custom-speed dialog. */
        private val PLAYBACK_SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)
        /** Skeleton cards shown while the home feed loads with no
         *  disk-cached feed to show (v1.13.2, Issue 1). */
        private const val SKELETON_CARD_COUNT = 4
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // TV detection (v1.13.0, §6a): the lock button pins the
        // controller on a TV instead of the (meaningless) orientation.
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        isTelevision = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

        // BACK means "back" (v1.11.0, P0-3): fullscreen -> exit fullscreen;
        // playing video -> minimise to PiP on phones (v1.13.6, §3),
        // TV has no PiP window so it stops and returns to the feed;
        // clean feed -> exit the app. (Dialogs handle their own BACK
        // via their window, so this never swallows a dialog dismiss.)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // In picture-in-picture the system owns BACK (it
                    // expands or closes the PiP window); never close
                    // the player from here (v1.13.3).
                    Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                    isFullscreen -> setFullscreen(false)
                    // (v1.15.26) Back = wapis pichli screen (landing/
                    // previous page), saaf band ho kar. PiP minimise
                    // nahi — mini player latka nahi rehta.
                    isVideoLoaded() -> closePlayer()
                    // (v1.15.2, P0-7) Player section up but no
                    // streams yet = still resolving: close the player
                    // section (and cancel the load) instead of
                    // exiting the app.
                    playerSection.visibility == View.VISIBLE -> closePlayer()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        // (v1.15.0, signed config) BEFORE the first YoutubeRepository
        // is created: load the last verified cached config
        // synchronously (it decides the player client for the first
        // resolve) and fetch the signed remote config in the
        // background. Never blocks playback: no fetch =
        // cached/defaults, and no error is ever shown to the user.
        RemoteConfig.start(applicationContext)
        repository = YoutubeRepository()
        // PlayerManager is NOT created here anymore (v1.13.2, Issue 1):
        // ExoPlayer setup is heavy and used to run before the first
        // frame. It is built lazily by ensurePlayerManager() on the
        // first video instead (playBestStream / handleLocalFileIntent).
        playerView = findViewById(R.id.playerView)
        // Rebuffering shows the spinner while playing (v1.13.3): the
        // layout never configured show_buffering, so a stall looked
        // like a frozen player.
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        // (v1.14.3 Stage V, item 59) The hidden SABR debug line,
        // built in code (no res/ in this working copy): a small
        // overlay TextView on top of the player, GONE until a
        // long-press on the player toggles it (see
        // toggleSabrDebugLine, hooked into the GestureDetector
        // below — a setOnLongClickListener on playerView would never
        // fire, the OnTouchListener consumes the events).
        // (Local val first, then the field: addView needs a
        // non-null View, and the nullable var field does not
        // smart-cast — and this pass adds no new `!!`.)
        val sabrDebugView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(12, 6, 12, 6)
            visibility = View.GONE
        }
        sabrDebugText = sabrDebugView
        playerView.addView(
            sabrDebugView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        downloader = GalleryDownloader(this, okHttpClient)
        searchHistory = SearchHistory(this)
        watchHistory = WatchHistory(this)
        homeFeedCache = HomeFeedCache(this)
        settings = AppSettings(this)
        // One shared thumbnail loader (one 4 MB cache) for both lists.
        thumbnailLoader = ThumbnailLoader(okHttpClient, lifecycleScope)

        searchInput = findViewById(R.id.searchInput)
        statusText = findViewById(R.id.statusText)
        searchRetryButton = findViewById(R.id.searchRetryButton)
        searchRetryButton.setOnClickListener { doSearch() }
        loadingBar = findViewById(R.id.loadingBar)
        videoTitle = findViewById(R.id.videoTitle)
        videoMeta = findViewById(R.id.videoMeta)

        // Two-state layout (v1.11.0, P0-1): feed section vs player section.
        feedSection = findViewById(R.id.feedSection)
        playerSection = findViewById(R.id.playerSection)
        playerFrame = findViewById(R.id.playerFrame)
        playerScrollContent = findViewById(R.id.playerScrollContent)

        val resultsList = findViewById<RecyclerView>(R.id.resultsList)
        resultsList.layoutManager = LinearLayoutManager(this)
        // (v1.13.10) Fixed-size rows + a small view cache: the list
        // never re-measures its height while scrolling, and a few
        // off-screen rows stay bound instead of rebinding (and
        // re-fetching thumbnails) on every scroll-back.
        resultsList.setItemViewCacheSize(4)
        resultsAdapter = SearchResultsAdapter(
            onItemClick = { item -> loadVideo(item) },
            onMenuClick = { item, anchor -> showRowMenu(item, anchor) },
            onDownloadClick = { item -> downloadRowVideo(item) },
            thumbnailLoader = thumbnailLoader
        )
        resultsList.adapter = resultsAdapter

        // Related videos under the player (v1.13.3): the same cards as
        // the feed, fed by streams.relatedItems in the Ready branch.
        // A related tap is the same path as a feed tap (loadVideo).
        relatedHeader = findViewById(R.id.relatedHeader)
        relatedList = findViewById<RecyclerView>(R.id.relatedList)
        relatedList.layoutManager = LinearLayoutManager(this)
        relatedAdapter = SearchResultsAdapter(
            onItemClick = { item -> loadVideo(item) },
            onMenuClick = { item, anchor -> showRowMenu(item, anchor) },
            onDownloadClick = { item -> downloadRowVideo(item) },
            thumbnailLoader = thumbnailLoader
        )
        relatedList.adapter = relatedAdapter

        // Instant poster + overlays (v1.13.3) inside the player frame.
        playerPoster = findViewById(R.id.playerPoster)
        playerErrorOverlay = findViewById(R.id.playerErrorOverlay)
        playerErrorText = findViewById(R.id.playerErrorText)
        findViewById<Button>(R.id.playerRetryButton).setOnClickListener {
            // (v1.14.3 Stage IV, item 51) A MANUAL retry is a fresh
            // attempt: restore the whole per-video recovery budget
            // (SABR refresh + low-quality, and the URL-path flags on
            // the same reasoning) before retrying. The automatic path
            // keeps its per-video budget — only this button resets it.
            playerTriedSabrRefresh = false
            // (v1.15.14) Manual retry also restores the direct-
            // client fallback budget (was missing: a manual retry
            // after a spent visionos attempt could never fall
            // back again).
            playerTriedDirectClientFallback = false
            playerTriedSabrLowQuality = false
            playerAutoRetried = false
            playerTried360pFallback = false
            playerTriedAvcFallback = false
            playerTriedResolveOn403 = false
            // (v1.15.7) The manual retry restores the non-video
            // budgets too, on the same reasoning.
            playerTriedResolveOnNonVideo = false
            // (v1.15.8) The manual retry restores the alternate-itag
            // budget too, on the same reasoning.
            playerTriedAltProgressiveItag = false
            playerTriedSabrCodecFallback = false
            playerTriedSabrAfterDirectFail = false
            playerTriedSabrNoSubtitles = false
            sabrExcludedCodecs.clear()
            lastDirectSabrMissReason = null
            Log.i("MainActivity", "player Retry: recovery budgets reset")
            retryCurrentVideo()
        }
        // (v1.15.10) Copy diagnostics: the persisted snapshot for
        // this failure, copied + shared — same text as Settings.
        findViewById<Button>(R.id.playerDiagnosticsButton).setOnClickListener {
            sharePlaybackDiagnostics()
        }
        endScreenOverlay = findViewById(R.id.endScreenOverlay)
        upNextTitle = findViewById(R.id.upNextTitle)
        upNextCountdown = findViewById(R.id.upNextCountdown)
        endScreenOverlay.setOnClickListener {
            pendingNextVideo?.let { playRelatedVideo(it) }
        }
        findViewById<Button>(R.id.upNextPlayNowButton).setOnClickListener {
            pendingNextVideo?.let { playRelatedVideo(it) }
        }
        findViewById<Button>(R.id.upNextCancelButton).setOnClickListener {
            hideEndScreen()
        }
        gestureIndicator = findViewById(R.id.gestureIndicator)

        // VidMate-style scroll hide (v1.8.0): scrolling the home feed
        // down hides the search row, the category chips and the social
        // shortcuts so the videos get the full screen; scrolling up
        // brings them back. (v1.15.34) The bottom nav hides and
        // returns with them.
        emptyWatermark = findViewById(R.id.emptyWatermark)
        topSearchRow = findViewById(R.id.topSearchRow)
        chipsScroll = findViewById(R.id.chipsScroll)
        shortcutsRow = findViewById(R.id.shortcutsRow)
        feedContent = findViewById(R.id.feedContent)
        headerSearchBlock = findViewById(R.id.headerSearchBlock)
        headerChromeBlock = findViewById(R.id.headerChromeBlock)
        // Suggestions expand the search block: chrome + feed padding
        // follow its real height (only while header is shown).
        headerSearchBlock.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && headerAnimator == null &&
                !topSectionHidden
            ) {
                syncHeaderLayout()
            }
        }
        feedSection.post { syncHeaderLayout() }
        resultsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // (v1.15.24) Endless scroll: near the bottom, fetch
                // the next batch before the user reaches the end.
                maybeLoadMoreFeed(recyclerView)
                // Back at the first video: the search bar returns.
                if (!recyclerView.canScrollVertically(-1)) {
                    scrollAccumDy = 0
                    setTopSectionHidden(false)
                    return
                }
                if (dy == 0) return
                // Direction change resets the accumulator; the header
                // reacts only past a threshold in one direction, so
                // it never flickers or jhatka-khati on small wobbles.
                if ((dy > 0) != (scrollAccumDy > 0)) scrollAccumDy = 0
                scrollAccumDy += dy
                val threshold = (48 * resources.displayMetrics.density).toInt()
                if (scrollAccumDy > threshold) {
                    // Only hide when there is more content below to
                    // scroll into; a short list never hides the top.
                    if (recyclerView.canScrollVertically(1)) {
                        setTopSectionHidden(true)
                    }
                    scrollAccumDy = 0
                } else if (scrollAccumDy < -threshold) {
                    setTopSectionHidden(false)
                    scrollAccumDy = 0
                }
            }
        })
        // (v1.15.24) Related endless scroll: the player page scrolls
        // in a NestedScrollView (the related list itself does not),
        // so near-the-bottom is measured there.
        (playerScrollContent as? androidx.core.widget.NestedScrollView)
            ?.setOnScrollChangeListener { view, _, scrollY, _, _ ->
                val child = (view as androidx.core.widget.NestedScrollView)
                    .getChildAt(0) ?: return@setOnScrollChangeListener
                val remaining = child.height - (scrollY + view.height)
                if (remaining < view.height) maybeLoadMoreRelated()
            }

        suggestionsHeaderRow = findViewById(R.id.suggestionsHeaderRow)
        suggestionsHeader = findViewById(R.id.suggestionsHeader)
        clearHistory = findViewById(R.id.clearHistory)
        suggestionsList = findViewById<RecyclerView>(R.id.suggestionsList)
        suggestionsList.layoutManager = LinearLayoutManager(this)
        suggestionsAdapter = SuggestionAdapter { keyword -> pickSuggestion(keyword) }
        suggestionsList.adapter = suggestionsAdapter

        clearHistory.setOnClickListener {
            searchHistory.clear()
            refreshSuggestions()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressSuggestionRefresh) return
                refreshSuggestions()
                // Field cleared back to empty: bring the home feed back
                // from the cache (no network call). If the feed never
                // loaded, leave whatever results are showing. showHome()
                // also resets the selected chip to "All".
                if (s.isNullOrBlank() && !showingHomeFeed && cachedFeedItems.isNotEmpty()) {
                    showHome()
                }
            }
        })
        // A tap on the field (phones): marks the focus as user-initiated
        // (v1.13.2, Issue 2). The touch event is delivered before the
        // focus change, so the flag is set in time. Returning false lets
        // the event continue to the normal focus handling.
        searchInput.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) searchFieldTapped = true
            false
        }
        searchInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                // Phones: only show recent searches after the user
                // actually tapped the field (or typed); a programmatic
                // focus — e.g. at launch — must not pop them up. TV
                // keeps the old behaviour: the remote moves focus
                // without touch.
                if (isTelevision || searchFieldTapped) refreshSuggestions()
            } else {
                // Don't hide while the user moves focus into the suggestions
                // themselves (D-Pad DOWN from the field): the list must stay
                // up while its rows are being browsed.
                val next = currentFocus
                val browsingSuggestions = next === clearHistory ||
                    next === suggestionsList || suggestionsList.findFocus() != null
                if (!browsingSuggestions) hideSuggestions()
            }
        }

        // Settings (v1.5.0): gear button next to the search bar.
        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener { openSettings() }

        voiceButton = findViewById(R.id.voiceButton)
        voiceButton.setOnClickListener { onVoiceButtonClicked() }
        // No speech recognizer on this device (no Google app / no mic,
        // common on TV boxes): hide the mic entirely so the UI never
        // shows a dead button. GONE views are skipped by D-Pad focus.
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            voiceButton.visibility = View.GONE
        }
        // The search field's Enter key (IME_ACTION_SEARCH) runs the
        // search — there is no separate SEARCH button anymore (v1.6.0,
        // VidMate reference: the pill is the whole search row).
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch()
                true
            } else {
                false
            }
        }

        setupLandingPage()

        observeStates()
        ensureLegacyStoragePermission()
        // A downloaded file tapped in My Files (§2) plays immediately.
        handleLocalFileIntent(intent)
        statusText.text = getString(R.string.status_idle)
        handleSharedLinkIntent(intent)
        // TV first focus (v1.13.2, Issue 2 + 3 — TV only): the remote
        // starts on the search field. On a phone the field must stay
        // unfocused until the user taps it — auto-focus at launch used
        // to pop up recent searches AND bind the IME, which locked the
        // hero collapse (Issue 3) and pushed videos below the fold.
        if (isTelevision) searchInput.requestFocus()
        // Disk-cached feed (v1.13.2, Issue 1): show last time's videos
        // instantly; loadHomeFeed() refreshes them in the background.
        val diskCached = homeFeedCache.load()
        if (diskCached.isNotEmpty()) {
            cachedFeedItems = diskCached
            showHomeFeed(diskCached)
        }
        // Home feed: suggested videos on launch, YouTube/VidMate-style.
        loadHomeFeed()
        // Rotation / process-death restore (v1.13.3): the activity was
        // killed with a video loaded — show its poster at once and
        // re-resolve it; the Ready branch seeks to the saved position
        // and restores fullscreen.
        savedInstanceState?.getString(KEY_RESTORE_URL)?.let { url ->
            pendingSeekMs =
                savedInstanceState.getLong(KEY_RESTORE_POSITION_MS, 0)
                    .takeIf { it > 0 }
            pendingRestoreFullscreen =
                savedInstanceState.getBoolean(KEY_RESTORE_FULLSCREEN, false)
            currentThumbnailUrl =
                savedInstanceState.getString(KEY_RESTORE_THUMBNAIL).orEmpty()
            videoTitle.text = savedInstanceState.getString(KEY_RESTORE_TITLE).orEmpty()
            videoMeta.text = savedInstanceState.getString(KEY_RESTORE_UPLOADER).orEmpty()
            playerView.visibility = View.VISIBLE
            feedSection.visibility = View.GONE
            playerSection.visibility = View.VISIBLE
            showPlayerPoster(currentThumbnailUrl)
            // (v1.15.2, P0-7) Same tracking as loadVideo(): BACK / ×
            // while this re-resolve is in flight cancels it.
            loadStreamJob?.cancel()
            loadStreamJob = lifecycleScope.launch { repository.loadStream(url) }
        }
    }

    /** Saves the playing video across rotation / process death
     *  (v1.13.3): with configChanges the rotation itself no longer
     *  recreates the activity, but a killed process still needs the
     *  URL + position to resume the same video. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val streams = currentStreams ?: return
        outState.putString(KEY_RESTORE_URL, streams.pageUrl)
        outState.putString(KEY_RESTORE_TITLE, streams.title)
        outState.putString(KEY_RESTORE_UPLOADER, streams.uploader)
        outState.putString(KEY_RESTORE_THUMBNAIL, currentThumbnailUrl)
        if (playerReady) {
            outState.putLong(
                KEY_RESTORE_POSITION_MS,
                playerManager.player.currentPosition
            )
        }
        outState.putBoolean(KEY_RESTORE_FULLSCREEN, isFullscreen)
    }

    /** Rotation with configChanges (v1.13.3): the activity is NOT
     *  recreated, so playback survives — only the fullscreen frame
     *  height needs recomputing for the new screen size. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isFullscreen) {
            val metrics = resources.displayMetrics
            val screenHeightDp = (metrics.heightPixels / metrics.density).toInt()
            playerFrame.layoutParams.height =
                dpToPx((screenHeightDp - 32).coerceAtLeast(PLAYER_HEIGHT_DP))
            playerFrame.requestLayout()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // My Files (§2) brings the existing Activity forward with a
        // file URI instead of starting a second one.
        handleLocalFileIntent(intent)
        handleSharedLinkIntent(intent)
    }

    /**
     * Plays a downloaded file from FilesActivity (§2). The file is
     * local, so there is no StreamSet to resolve: a minimal one is
     * built so isVideoLoaded() / closePlayer() work, and the download
     * arrow is hidden while a local file plays — it is already on the
     * device, there is nothing to download. No-op for a normal launch.
     */
    private fun handleLocalFileIntent(intent: Intent) {
        val uriString = intent.getStringExtra(EXTRA_LOCAL_URI) ?: return
        // (v1.15.29) The intent title is the file name — strip the
        // extension so the player title does not end in ".mp4".
        val rawTitle = intent.getStringExtra(EXTRA_LOCAL_TITLE) ?: ""
        val title = rawTitle.replace(
            Regex("\\.(mp4|webm|mkv|m4a|mp3|opus|ogg)$", RegexOption.IGNORE_CASE), ""
        )
        // One player only (§1): stop the background service first.
        stopService(Intent(this, PlaybackService::class.java))
        currentStreams = StreamSet(
            title = title,
            uploader = "",
            durationSeconds = 0,
            pageUrl = uriString,
            dashMpdUrl = null,
            videoStreams = emptyList(),
            audioStreams = emptyList()
        )
        currentThumbnailUrl = ""
        currentIsLocalFile = true
        videoTitle.text = title
        videoMeta.text = ""
        statusText.text = ""
        // (v1.15.29) Local-file chrome: this path never called
        // updatePlayerChrome, so the previous online video's
        // channel row and like pill stayed on screen. A downloaded
        // file has no channel/likes — hide the row, and hide the
        // action items that make no sense for a file already on
        // the device (Save, Share, Download). Popup and Play Audio
        // stay. updatePlayerChrome restores everything online.
        findViewById<View>(R.id.playerChannelRow).visibility = View.GONE
        findViewById<View>(R.id.actionSave).visibility = View.GONE
        findViewById<View>(R.id.actionShare).visibility = View.GONE
        findViewById<View>(R.id.actionDownload).visibility = View.GONE
        if (::playerCcButton.isInitialized) {
            playerCcButton.visibility = View.GONE
        }
        if (::playerQualityLabel.isInitialized) {
            playerQualityLabel.text = ""
        }
        hideSuggestions()
        playerView.visibility = View.VISIBLE
        feedSection.visibility = View.GONE
        playerSection.visibility = View.VISIBLE
        hidePlayerPoster()
        hidePlayerError()
        hideEndScreen()
        hideRelatedSection()
        // First video: build the player now (v1.13.2, Issue 1).
        ensurePlayerManager()
        // (v1.15.8) Bypasses playSource: reset the probe here, so a
        // local file is guarded like any direct URL.
        PlayerManager.resetDirectProbe()
        playerManager.playUrl(uriString)
    }

    /** Remote-control the player (v1.11.0, P0-2). No video loaded: every
     *  key behaves exactly as before. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!isVideoLoaded()) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // A focused button/card/chip/tab/spinner/field handles
                // CENTER itself (its click runs) — only toggle when focus
                // is on nothing clickable (or nothing at all).
                if (shouldLetFocusedViewHandleCenter()) return super.dispatchKeyEvent(event)
                val willPlay = togglePlayPause()
                playerView.showController()
                focusPlayPauseButton(willPlay)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isHorizontalNavFocus()) return super.dispatchKeyEvent(event)
                seekBy(-10_000, seekBackLabel)
                playerView.showController()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isHorizontalNavFocus()) return super.dispatchKeyEvent(event)
                seekBy(10_000, seekForwardLabel)
                playerView.showController()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                val willPlay = togglePlayPause()
                playerView.showController()
                focusPlayPauseButton(willPlay)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                playerManager.player.play()
                playerView.showController()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                playerManager.player.pause()
                playerView.showController()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekBy(10_000, seekForwardLabel)
                playerView.showController()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekBy(-10_000, seekBackLabel)
                playerView.showController()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** True when the focused view must receive CENTER itself (a button,
     *  card, chip, tab, spinner or text field): its click/action runs and
     *  the key must NOT also toggle play/pause. */
    private fun shouldLetFocusedViewHandleCenter(): Boolean {
        val focused = currentFocus ?: return false
        if (focused is EditText) return true
        if (focused.isClickable) return true
        return false
    }

    /** True when the focused view uses LEFT/RIGHT itself (text-field
     *  cursor, spinner, the seek bar, bottom-nav tabs): the key must NOT
     *  also seek the video. */
    private fun isHorizontalNavFocus(): Boolean {
        val focused = currentFocus ?: return false
        if (focused is EditText || focused is Spinner) return true
        return when (focused.id) {
            androidx.media3.ui.R.id.exo_progress,
            R.id.bottomHome, R.id.bottomShorts, R.id.bottomGame,
            R.id.bottomFiles, R.id.bottomMe -> true
            else -> false
        }
    }

    /** True while a video is loaded and the player state is showing. */
    private fun isVideoLoaded(): Boolean =
        playerView.visibility == View.VISIBLE && currentStreams != null

    /** Puts D-pad focus on the play/pause button matching the new state
     *  (v1.11.0): after a CENTER toggle the remote user is on the control,
     *  and the focus listener (§5h) keeps the controller visible.
     *  Best-effort: on a touch device requestFocus() returns false and
     *  nothing changes. */
    private fun focusPlayPauseButton(willPlay: Boolean) {
        // Bottom exo_play/exo_pause removed in v1.15.20 — centre
        // button is the only play/pause control.
        if (::centerPlayPauseButton.isInitialized) {
            centerPlayPauseButton.requestFocus()
        }
    }

    /**
     * Fetches the home feed once, on launch: videos related to the user's
     * own recent searches when there is any history, otherwise the live
     * kiosk feed. No header is shown on the home (user choice) — the
     * videos just appear under the search bar.
     *
     * Fallback chain (v1.6.0 — this is the fix for the empty home):
     * personalized feed -> live kiosk feed -> idle text. The old code
     * tried ONLY the personalized feed when history existed, so a
     * failed personalized fetch (slow network, extractor hiccup) left
     * the home blank with just the idle text. Now an empty personalized
     * result ALWAYS falls back to the kiosk, and only a failed kiosk
     * too shows the idle text. The loading bar stays visible across
     * both attempts, and the Idle state never hides it mid-load
     * (feedLoading guard in observeStates).
     */
    private fun loadHomeFeed() {
        lifecycleScope.launch {
            feedLoading = true
            // A disk-cached feed is already on screen (shown in
            // onCreate): refresh it silently instead of flashing the
            // spinner over the videos. No cache: show skeleton cards
            // so the home reads as "videos loading", not empty.
            val hadCachedFeed = cachedFeedItems.isNotEmpty()
            if (!hadCachedFeed) {
                loadingBar.visibility = View.VISIBLE
                statusText.text = getString(R.string.status_loading)
                resultsAdapter.showSkeletons(SKELETON_CARD_COUNT)
            }
            val history = searchHistory.load()
            var items = if (history.isEmpty()) {
                repository.loadHomeFeed()
            } else {
                repository.loadPersonalizedFeed(history)
            }
            // Personalized came back empty (every term failed or found
            // nothing): fall back to the live kiosk so the home is
            // never blank while the network works.
            if (items.isEmpty() && history.isNotEmpty()) {
                items = repository.loadHomeFeed()
            }
            // Remember the feed even if it arrives too late to show: the
            // user may still clear the field later and restore it.
            // Also save it on disk so the next launch shows it instantly.
            if (items.isNotEmpty()) {
                cachedFeedItems = items
                homeFeedCache.save(items)
            }
            feedLoading = false
            // The user may have searched (or loaded a video) while the
            // feed was loading: never let the late feed overwrite search
            // results or a loaded video — only show it on a still-empty home.
            if (searchInput.text.isNullOrBlank() &&
                playerSection.visibility != View.VISIBLE
            ) {
                loadingBar.visibility = View.GONE
                if (items.isEmpty()) {
                    if (cachedFeedItems.isEmpty()) {
                        // Nothing arrived and nothing cached: clear the
                        // skeletons and show the idle text.
                        resultsAdapter.hideSkeletons()
                        statusText.text = getString(R.string.status_idle)
                        updateEmptyWatermark()
                    }
                    // Otherwise the cached feed stays on screen.
                } else {
                    showHomeFeed(items)
                }
            }
            // The feed is on screen: warm up the player in the
            // background, so the first tap does not pay the build cost
            // (v1.13.3).
            prewarmPlayer()
        }
    }

    /**
     * Build the ExoPlayer on first use (v1.13.2, Issue 1): player
     * setup is heavy and used to run in onCreate before the first
     * frame. All video paths go through here (playBestStream,
     * handleLocalFileIntent); every other playerManager use is behind
     * isVideoLoaded() or the lifecycle guards below, so the player
     * always exists by the time it is touched.
     */
    private fun ensurePlayerManager() {
        if (playerReady) return
        // A warm-up may be mid-build on its background thread: cancel
        // it and build synchronously instead. Its finally block releases
        // the half-built player when it never gets claimed, so nothing
        // leaks and exactly one player ever exists.
        prewarmJob?.cancel()
        prewarmJob = null
        playerManager = PlayerManager(this, okHttpClient)
        // (v1.15.3, P1-4) Prefer AVC over VP9/AV1 at equal height in
        // track selection: AVC decodes everywhere, VP9 almost
        // everywhere, AV1 only on newer hardware. The selector still
        // climbs by bandwidth; this only breaks ties between codecs.
        // It applies to SABR and DASH-manifest sources alike
        // (progressive URLs are single tracks, so it cannot change
        // them). The background service builds its own player and
        // disables the video renderer, so it is unaffected.
        val codecParams = playerManager.player.trackSelectionParameters.buildUpon()
        codecParams.setPreferredVideoMimeTypes("video/avc", "video/vp9", "video/av01")
        playerManager.player.trackSelectionParameters = codecParams.build()
        // Main thread here: apply the wake lock now (v1.13.8 — it must
        // never run on a background thread).
        playerManager.applyWakeMode()
        playerManager.bind(playerView)
        attachPlayerListener()
        playerReady = true
    }

    /**
     * Pre-builds the ExoPlayer on a background thread once the home
     * feed has loaded (v1.13.3): the lazy-init saving from v1.13.2 is
     * kept (nothing is built in onCreate), but the first tap no longer
     * pays the build cost. ExoPlayer creation is safe off the main
     * thread (it dispatches events on the main looper); only the bind
     * and the wake-mode call run on the main thread. A tap before the warm-up finishes goes
     * through ensurePlayerManager(), which cancels this job.
     */
    private fun prewarmPlayer() {
        if (playerReady || prewarmJob?.isActive == true) return
        prewarmJob = lifecycleScope.launch(Dispatchers.Default) {
            val pm = PlayerManager(this@MainActivity, okHttpClient)
            var claimed = false
            try {
                withContext(Dispatchers.Main) {
                    if (!playerReady) {
                        playerManager = pm
                        pm.bind(playerView)
                        // Main thread here: the wake lock must never be
                        // applied on the prewarm background thread
                        // (v1.13.8 — setWakeMode throws off the
                        // application thread).
                        pm.applyWakeMode()
                        attachPlayerListener()
                        playerReady = true
                        claimed = true
                    }
                }
            } finally {
                if (!claimed) pm.release()
            }
        }
    }

    /** Attaches the Player.Listener (first frame / end / errors,
     *  v1.13.3) to the one player, whichever path built it. */
    private fun attachPlayerListener() {
        playerManager.player.addListener(playerListener)
    }

    /** Shows [items] as the home feed and remembers them for restore. */
    private fun showHomeFeed(items: List<VideoItem>) {
        cachedFeedItems = items
        showingHomeFeed = true
        // "Continue watching" (v1.13.0, §4): the newest saved positions
        // head the feed under their own header, reusing the same cards.
        // Tapping one loads the video and resumes it (see Ready).
        val historyItems = watchHistory.load()
            .take(MAX_CONTINUE_WATCHING)
            .map { entry ->
                VideoItem(
                    title = entry.title,
                    uploader = entry.uploader,
                    durationSeconds = entry.durationSeconds,
                    url = entry.pageUrl,
                    thumbnailUrl = entry.thumbnailUrl
                )
            }
        // (v1.15.24) A Continue-watching video must not repeat in
        // the feed below it (the Guzarish-twice bug), and the feed
        // itself is deduped by video id.
        val historyIds = historyItems.mapTo(HashSet()) { videoIdOf(it.url) }
        val feedItems = dedupeVideos(items)
            .filter { videoIdOf(it.url) !in historyIds }
        if (historyItems.isNotEmpty()) {
            resultsAdapter.submitWithHeader(
                getString(R.string.history_continue_watching),
                historyItems,
                feedItems
            )
        } else {
            resultsAdapter.submit(feedItems)
        }
        statusText.text = ""
        updateEmptyWatermark()
    }

    // ---- Landing page (v1.4.0, VidMate-style) ----

    /**
     * Wires the chips, the quick-access shortcuts, the download popup
     * and the bottom navigation. Called once from onCreate. "All" starts
     * selected and HOME starts as the active tab.
     */
    private fun setupLandingPage() {
        chipAll = findViewById(R.id.chipAll)
        chipShorts = findViewById(R.id.chipShorts)
        chipMusic = findViewById(R.id.chipMusic)
        chipAction = findViewById(R.id.chipAction)
        chipGaming = findViewById(R.id.chipGaming)
        chipIndianPop = findViewById(R.id.chipIndianPop)
        chipComedy = findViewById(R.id.chipComedy)
        chipAll.setOnClickListener { showHome() }
        chipShorts.setOnClickListener { loadCategory(QUERY_SHORTS, chipShorts) }
        chipMusic.setOnClickListener { loadCategory(QUERY_MUSIC, chipMusic) }
        chipAction.setOnClickListener { loadCategory(QUERY_ACTION, chipAction) }
        chipGaming.setOnClickListener { loadCategory(QUERY_GAMING, chipGaming) }
        chipIndianPop.setOnClickListener { loadCategory(QUERY_INDIAN_POP, chipIndianPop) }
        chipComedy.setOnClickListener { loadCategory(QUERY_COMEDY, chipComedy) }
        selectChip(chipAll)
        downloadsBadge = findViewById(R.id.downloadsBadge)
        findViewById<View>(R.id.downloadsButton).setOnClickListener {
            openScreen(FilesActivity::class.java, "My Files")
        }
        refreshDownloadsBadge()

        findViewById<View>(R.id.shortcutYouTube).setOnClickListener {
            openService("https://www.youtube.com", "com.google.android.youtube")
        }
        findViewById<View>(R.id.shortcutWhatsApp).setOnClickListener {
            openService("https://www.whatsapp.com", "com.whatsapp", "com.whatsapp.w4b")
        }
        findViewById<View>(R.id.shortcutFacebook).setOnClickListener {
            openService("https://www.facebook.com", "com.facebook.katana", "com.facebook.lite")
        }
        findViewById<View>(R.id.shortcutInstagram).setOnClickListener {
            openService("https://www.instagram.com", "com.instagram.android")
        }
        findViewById<View>(R.id.shortcutSites).setOnClickListener {
            showSitesDialog()
        }

        // (v1.15.27) The v1.15.25 red download overlay FAB is gone
        // (user order): the action row's Download button is the one
        // download entry on the player.

        // Playback speed (v1.11.0, P0-2; 0.25×–3× + custom in v1.13.0,
        // §6a): tap cycles, long-press opens the custom-speed dialog.
        // Resets to 1× on every new video (see playBestStream).
        playerSpeedButton = findViewById(R.id.playerSpeedButton)
        playerSpeedButton.setOnClickListener { cyclePlaybackSpeed() }
        playerSpeedButton.setOnLongClickListener {
            showCustomSpeedDialog()
            true
        }
        updateSpeedButton()


        // Fullscreen (v1.11.0, P0-2): the button toggles; BACK exits first.
        playerFullscreenButton = findViewById(R.id.playerFullscreenButton)
        playerFullscreenButton.setOnClickListener { setFullscreen(!isFullscreen) }


        // Player close × (v1.11.0, P0-3): stops the video, back to the feed.
        playerCloseButton = findViewById(R.id.playerCloseButton)
        playerCloseButton.setOnClickListener { closePlayer() }

        // Bottom nav view (v1.11.0): fullscreen hides it.
        bottomNav = findViewById(R.id.bottomNav)

        // Keep the controller visible while a remote user is on it (P0-2).
        setupControllerFocusHandling()

        // Natural player gestures (v1.9.0, YouTube/VidMate style):
        // single tap on the video toggles play/pause; double-tap left
        // seeks -10s, double-tap right seeks +10s, double-tap middle
        // toggles play/pause. Every toggle also flashes the centre
        // play/pause icon (v1.12.0) so the user sees what just happened.
        // The controller bar (play/pause, seek bar, download, share) is
        // the only place buttons live; the centre icon and the seek pills
        // are feedback-only overlays, never focusable, never clickable.
        // Touches on the bar's own buttons never reach this listener
        // (Android dispatches them to the button first), so tapping
        // Download or Share can never pause the video by accident.
        // controller_hide_on_touch is false in the layout, so this
        // listener owns showing the controller after every tap.
        //
        // v1.13.3: the first tap on a PLAYING video whose controls are
        // hidden only reveals the controls (YouTube behaviour) — a tap
        // to check the time no longer pauses the video by accident; a
        // second tap then toggles. The D-Pad CENTER path is untouched
        // (it is the only "tap" on TV, so it still toggles).
        // Vertical swipes are volume (right third, AudioManager) and
        // brightness (left third, window attributes) with a transient
        // indicator; the middle third stays a page scroll. The drag is
        // claimed on DOWN (requestDisallowInterceptTouchEvent) so the
        // NestedScrollView cannot steal it, and handed back the moment
        // it turns out to be a page scroll instead.
        seekBackLabel = findViewById(R.id.seekBackLabel)
        seekForwardLabel = findViewById(R.id.seekForwardLabel)
        centerPlayPauseIcon = findViewById(R.id.centerPlayPauseIcon)
        centerTransportRow = findViewById(R.id.centerTransportRow)
        centerPlayPauseButton = findViewById(R.id.centerPlayPauseButton)
        centerPlayPauseButton.setOnClickListener {
            val willPlay = togglePlayPause()
            updateCenterPlayPauseButton(willPlay)
            playerView.showController()
        }
        // Player top bar + below-player actions (v1.15.21).
        findViewById<View>(R.id.playerMinimizeButton).setOnClickListener { closePlayer() }
        playerAutoplayToggle = findViewById(R.id.playerAutoplayToggle)
        updateAutoplayToggle()
        playerAutoplayToggle.setOnCheckedChangeListener { _, isChecked ->
            if (settings.autoplayNext == isChecked) return@setOnCheckedChangeListener
            settings.autoplayNext = isChecked
            Toast.makeText(
                this,
                if (settings.autoplayNext) R.string.autoplay_on else R.string.autoplay_off,
                Toast.LENGTH_SHORT
            ).show()
            playerView.showController()
        }
        playerCcButton = findViewById(R.id.playerCcButton)
        playerCcButton.setOnClickListener { showSubtitleMenu(it) }
        playerQualityLabel = findViewById(R.id.playerQualityLabel)
        playerQualityLabel.setOnClickListener { showQualityMenu(it) }
        findViewById<View>(R.id.playerBackgroundButton).setOnClickListener { playAsMusic() }
        findViewById<View>(R.id.centerNextButton).setOnClickListener {
            val next = currentStreams?.relatedItems?.firstOrNull()
            if (next != null) playRelatedVideo(next)
        }
        findViewById<View>(R.id.actionSave).setOnClickListener { saveCurrentToContinue() }
        findViewById<View>(R.id.actionPopup).setOnClickListener { enterPipMode() }
        findViewById<View>(R.id.actionPlayAudio).setOnClickListener { playAsMusic() }
        findViewById<View>(R.id.actionShare).setOnClickListener { shareCurrentVideo() }
        findViewById<View>(R.id.actionDownload).setOnClickListener {
            showDownloadQualitySheet()
        }
        // Centre row follows controller visibility (natural player).
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                centerTransportRow.visibility = visibility
                if (visibility == View.VISIBLE) {
                    if (::playerManager.isInitialized) {
                        updateCenterPlayPauseButton(playerManager.player.isPlaying)
                    }
                }
            }
        )
        val playerGestures = GestureDetector(this,
            object : GestureDetector.SimpleOnGestureListener() {
                // (v1.15.19) Instant tap, no double-tap timeout wait:
                // single tap shows/hides controls immediately (YouTube
                // behaviour); play/pause is the centre button, so a
                // tap never pauses by accident and never feels laggy.
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (!playerReady) return true
                    if (playerView.isControllerFullyVisible &&
                        playerManager.player.isPlaying
                    ) {
                        playerView.hideController()
                    } else {
                        playerView.showController()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!playerReady) return true
                    val width = playerView.width.toFloat()
                    when {
                        e.x < width / 3f -> seekBy(-10_000, seekBackLabel)
                        e.x > width * 2f / 3f -> seekBy(10_000, seekForwardLabel)
                        else -> {
                            val willPlay = togglePlayPause()
                            showCenterPlayPauseIcon(willPlay)
                        }
                    }
                    playerView.showController()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    // (v1.14.3 Stage V, item 59) Long-press on the
                    // player toggles the hidden SABR debug line.
                    // Hooked here, in the detector that already owns
                    // the player surface's touches: a
                    // setOnLongClickListener on playerView would never
                    // fire — the OnTouchListener below returns true
                    // for the gesture, so the view's own long-click
                    // handling never runs. The detector cancels the
                    // long-press once a swipe passes the touch slop,
                    // so a volume/brightness swipe never toggles it.
                    toggleSabrDebugLine()
                }
            })
        playerView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeGesture = SwipeGesture.NONE
                    swipePassedToParent = false
                    swipeStartX = event.x
                    swipeStartY = event.y
                    swipeStartVolume = audioManager
                        ?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                    val brightness = window.attributes.screenBrightness
                    swipeStartBrightness = if (brightness < 0) 0.5f else brightness
                    // Claim the gesture first: the NestedScrollView
                    // would otherwise steal every vertical drag before
                    // the swipe zones can claim it. Handed back below
                    // when the drag turns out to be a page scroll.
                    playerView.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swipePassedToParent) {
                        if (swipeGesture == SwipeGesture.NONE) {
                            val dx = event.x - swipeStartX
                            val dy = event.y - swipeStartY
                            val slop = ViewConfiguration.get(this).scaledTouchSlop
                            if (abs(dy) > slop || abs(dx) > slop) {
                                if (abs(dy) > abs(dx) * 1.5f) {
                                    val width = playerView.width.toFloat()
                                    swipeGesture = when {
                                        swipeStartX < width / 3f ->
                                            SwipeGesture.BRIGHTNESS
                                        swipeStartX > width * 2f / 3f ->
                                            SwipeGesture.VOLUME
                                        else -> SwipeGesture.NONE
                                    }
                                }
                                if (swipeGesture == SwipeGesture.NONE) {
                                    // Not a volume/brightness swipe:
                                    // hand the gesture back to the
                                    // scroll view.
                                    swipePassedToParent = true
                                    playerView.parent
                                        ?.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                        }
                        when (swipeGesture) {
                            SwipeGesture.VOLUME -> applyVolumeSwipe(event.y)
                            SwipeGesture.BRIGHTNESS -> applyBrightnessSwipe(event.y)
                            SwipeGesture.NONE -> Unit
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    swipeGesture = SwipeGesture.NONE
                    swipePassedToParent = false
                }
            }
            // A swipe owns the touch: the tap detector must not also
            // see the sequence as a tap. A handed-back scroll belongs
            // to the parent. Otherwise the gesture detector decides.
            when {
                swipeGesture != SwipeGesture.NONE -> true
                swipePassedToParent -> false
                else -> playerGestures.onTouchEvent(event)
            }
        }

        bottomTabLabels = listOf(
            findViewById(R.id.bottomHomeLabel),
            findViewById(R.id.bottomShortsLabel),
            findViewById(R.id.bottomGameLabel),
            findViewById(R.id.bottomFilesLabel),
            findViewById(R.id.bottomMeLabel)
        )
        bottomTabIcons = listOf(
            findViewById(R.id.bottomHomeIcon),
            findViewById(R.id.bottomShortsIcon),
            findViewById(R.id.bottomGameIcon),
            findViewById(R.id.bottomFilesIcon),
            findViewById(R.id.bottomMeIcon)
        )
        findViewById<View>(R.id.bottomHome).setOnClickListener {
            selectBottomTab(TAB_HOME)
            showTapStatus("Tap: HOME listener chala")
            showHome()
        }
        findViewById<View>(R.id.bottomShorts).setOnClickListener {
            selectBottomTab(TAB_SHORTS)
            showTapStatus("Tap: SHORTS listener chala")
            loadCategory(QUERY_SHORTS, chipShorts)
        }
        findViewById<View>(R.id.bottomGame).setOnClickListener {
            selectBottomTab(TAB_GAME)
            showTapStatus("Tap: GAME listener chala")
            loadCategory(QUERY_GAMING, chipGaming)
        }
        findViewById<View>(R.id.bottomFiles).setOnClickListener {
            selectBottomTab(TAB_FILES)
            // My Files (v1.13.0, §2): the in-app library screen. The
            // old system-Downloads intent survives as the fallback
            // inside FilesActivity (and openDownloadsFolder below).
            openScreen(FilesActivity::class.java, "My Files")
        }
        findViewById<View>(R.id.bottomMe).setOnClickListener {
            selectBottomTab(TAB_ME)
            // (v1.15.27) Real Me screen. The old dialog set both a
            // message and items; Android showed only the message
            // (version + Close), so the tab looked dead.
            openScreen(MeActivity::class.java, "Me")
        }
        selectBottomTab(TAB_HOME)
    }

    /** Keeps the controller visible while a remote user is on it
     *  (v1.11.0, P0-2): the 2-second timer only runs when no controller
     *  button holds focus. Media3: a show-timeout of 0 means never hide
     *  (verify against the 1.3.1 API at build time; fallback is a very
     *  large timeout). The currentFocus guard matters: when the controller
     *  hides, its buttons go GONE and lose focus — without the guard the
     *  loss would re-show the controller in a hide→reshow loop. */
    private fun setupControllerFocusHandling() {
        val controllerButtons = listOfNotNull(
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_play),
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_pause),
            playerView.findViewById<View>(R.id.playerFullscreenButton),
            playerView.findViewById<View>(R.id.playerSpeedButton),
            playerView.findViewById<View>(R.id.centerPlayPauseButton),
            playerView.findViewById<View>(R.id.centerNextButton)
        )
        val focusListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                playerView.setControllerShowTimeoutMs(0)
                playerView.showController()
            } else {
                val next = currentFocus
                // Focus moved to another control (not just lost because
                // the controller hid): restart the 2-second timer.
                if (next != null && controllerButtons.none { it === next || it.hasFocus() }) {
                    playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
                    playerView.showController()
                }
            }
        }
        controllerButtons.forEach { it.onFocusChangeListener = focusListener }
    }

    private fun cyclePlaybackSpeed() {
        // Cycling returns to the preset ladder; a custom speed only
        // lives until the next tap or the next video.
        customSpeed = null
        currentSpeedIndex = (currentSpeedIndex + 1) % PLAYBACK_SPEEDS.size
        applyPlaybackSpeed()
    }

    private fun applyPlaybackSpeed() {
        val speed = customSpeed ?: PLAYBACK_SPEEDS[currentSpeedIndex]
        playerManager.setPlaybackSpeed(speed)
        updateSpeedButton()
    }

    private fun updateSpeedButton() {
        val speed = customSpeed ?: PLAYBACK_SPEEDS[currentSpeedIndex]
        playerSpeedButton.text = formatSpeedLabel(speed)
    }

    /** "1×", "1.5×", "1.35×" — no trailing zeros. */
    private fun formatSpeedLabel(speed: Float): String {
        if (speed == speed.toInt().toFloat()) return "${speed.toInt()}×"
        val text = "%.2f".format(speed).trimEnd('0').trimEnd('.')
        return "${text}×"
    }

    private fun resetPlaybackSpeed() {
        customSpeed = null
        currentSpeedIndex = PLAYBACK_SPEEDS.indexOfFirst { it == 1f }
        playerManager.setPlaybackSpeed(1f)
        if (::playerSpeedButton.isInitialized) updateSpeedButton()
    }

    /** Custom speed (v1.13.0, §6a): long-press the speed button for a
     *  0.25–3.0 slider (0.05 steps). ExoPlayer accepts any float and
     *  preserves pitch by default. D-pad: LEFT/RIGHT moves the slider
     *  when it has focus; the dialog's buttons are the other stops. */
    private fun showCustomSpeedDialog() {
        val current = customSpeed ?: PLAYBACK_SPEEDS[currentSpeedIndex]
        val label = TextView(this).apply {
            text = formatSpeedLabel(current)
            textSize = 20f
            setPadding(0, 0, 0, 16)
        }
        val slider = SeekBar(this).apply {
            max = 275 // 0.25 + progress/100, in 0.05 steps: 25..300
            progress = ((current * 100).toInt() - 25).coerceIn(0, 275)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    label.text = formatSpeedLabel(0.25f + progress / 100f)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
            addView(label)
            addView(slider)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.speed_custom)
            .setMessage(R.string.speed_custom_hint)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                customSpeed = 0.25f + slider.progress / 100f
                applyPlaybackSpeed()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Screen / controller lock (v1.13.0, §6a). Phone: freezes the
     *  orientation at whatever it is now. TV: orientation is
     *  meaningless on a landscape TV, so the controller is pinned
     *  visible instead (timeout 0 = never hide). */
    @SuppressLint("SourceLockedOrientationActivity")
    private fun togglePlayerLock() {
        isControllerLocked = !isControllerLocked
        if (isControllerLocked) {
            if (!isTelevision) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            }
            playerView.setControllerShowTimeoutMs(0)
            playerView.showController()
            Toast.makeText(this, R.string.player_locked, Toast.LENGTH_SHORT).show()
        } else {
            // Unlocking while still fullscreen returns to the sensor
            // landscape the fullscreen button asked for (v1.13.3);
            // otherwise orientation goes back to free.
            requestedOrientation = if (isFullscreen && !isTelevision) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
            Toast.makeText(this, R.string.player_unlocked, Toast.LENGTH_SHORT).show()
        }
    }

    /** Quietly clears a lock (no toast): the player is closing, so the
     *  orientation must go back to free and the timeout to 2s. */
    private fun clearPlayerLockQuietly() {
        if (!isControllerLocked) return
        isControllerLocked = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
    }

    /** Watch history (v1.13.0, §4): writes the current position every
     *  15 s while a video plays. Positions < 5 s and positions within
     *  10 s of the end are dropped by WatchHistory.save (a finished
     *  video leaves the "Continue watching" row). */
    private fun startHistorySaving() {
        historySaveJob?.cancel()
        historySaveJob = lifecycleScope.launch {
            while (isActive) {
                delay(WatchHistory.HISTORY_SAVE_INTERVAL_MS)
                saveWatchPosition()
            }
        }
    }

    private fun stopHistorySaving() {
        historySaveJob?.cancel()
        historySaveJob = null
    }

    private fun saveWatchPosition() {
        val streams = currentStreams ?: return
        if (!isVideoLoaded()) return
        watchHistory.save(
            pageUrl = streams.pageUrl,
            title = streams.title,
            uploader = streams.uploader,
            thumbnailUrl = currentThumbnailUrl,
            durationSeconds = streams.durationSeconds,
            positionSeconds = playerManager.player.currentPosition / 1000
        )
    }

    /** Fullscreen player (v1.11.0, P0-2): the player fills the screen
     *  and every other control hides; BACK or the button again exits.
     *  The frame height is computed from the screen at runtime because
     *  a MATCH_PARENT child inside the scroll view would measure to its
     *  content height instead of the screen.
     *
     *  v1.13.3: entering fullscreen also rotates a phone to landscape
     *  (sensor) and exiting restores free orientation — rotation no
     *  longer kills playback (configChanges + onConfigurationChanged),
     *  and the TV layout-only path is kept (orientation is meaningless
     *  there, and a locked screen is never overridden). */
    @SuppressLint("SourceLockedOrientationActivity")
    private fun setFullscreen(fullscreen: Boolean) {
        isFullscreen = fullscreen
        if (fullscreen) {
            // A sheet open over the player would float above fullscreen:
            // close it (it is transient — the user re-opens it with one
            // tap on the download arrow). No restore on exit.
            dismissQualitySheet()
            videoTitle.visibility = View.GONE
            videoMeta.visibility = View.GONE
            hideRelatedSection()
            // Sticky player (v1.13.6, §3): the scroll content under
            // the fixed frame hides too, so nothing peeks in below it.
            playerScrollContent.visibility = View.GONE
            bottomNav.visibility = View.GONE
            val metrics = resources.displayMetrics
            val screenHeightDp = (metrics.heightPixels / metrics.density).toInt()
            playerFrame.layoutParams.height =
                dpToPx((screenHeightDp - 32).coerceAtLeast(PLAYER_HEIGHT_DP))
            playerFrame.requestLayout()
            playerFullscreenButton.setImageResource(R.drawable.ic_fullscreen_exit)
            if (!isTelevision && !isControllerLocked) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            hideSystemBars()
        } else {
            playerFrame.layoutParams.height = dpToPx(PLAYER_HEIGHT_DP)
            playerFrame.requestLayout()
            videoTitle.visibility = View.VISIBLE
            videoMeta.visibility = View.VISIBLE
            showRelatedSectionIfAny()
            playerScrollContent.visibility = View.VISIBLE
            bottomNav.visibility =
                if (bottomNavScrollHidden) View.GONE else View.VISIBLE
            playerFullscreenButton.setImageResource(R.drawable.ic_fullscreen)
            if (!isControllerLocked) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            showSystemBars()
        }
        playerView.showController()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView)
            .hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    /**
     * Marks [chip] as the selected category (BLACK pill, white text,
     * v1.6.0 reference) and returns the others to the plain white pill
     * style. Null clears the selection (used by GAME, which has no chip).
     */
    /**
     * Active-download badge on the top download icon (v1.15.21).
     * The queue file is read on IO (v1.15.34), never on the main
     * thread; only the badge update comes back to the UI.
     */
    private fun refreshDownloadsBadge() {
        if (!::downloadsBadge.isInitialized) return
        lifecycleScope.launch {
            val active = withContext(Dispatchers.IO) {
                try {
                    DownloadQueue(this@MainActivity).load()
                        .count { it.status != QueueStatus.DONE }
                } catch (e: Exception) { 0 }
            }
            updateDownloadsBadge(active)
        }
    }

    private fun updateDownloadsBadge(active: Int) {
        if (!::downloadsBadge.isInitialized) return
        downloadsBadge.text = if (active > 9) "9+" else active.toString()
        downloadsBadge.visibility = if (active > 0) View.VISIBLE else View.GONE
    }

    private fun selectChip(chip: TextView?) {
        val allChips = listOf(
            chipShorts, chipAll, chipMusic, chipGaming, chipIndianPop, chipAction, chipComedy
        )
        for (c in allChips) {
            if (c == chip) {
                c.setBackgroundResource(R.drawable.chip_selected)
                c.setTextColor(ContextCompat.getColor(this, R.color.lt_surface))
            } else {
                c.setBackgroundResource(R.drawable.chip_unselected)
                c.setTextColor(ContextCompat.getColor(this, R.color.lt_text_primary))
            }
        }
    }

    /**
     * Stops playback and returns to the clean feed (v1.11.0, P0-3).
     * Called by BACK, the player's × button, and HOME/category
     * navigation while a video is playing.
     */
    private fun closePlayer() {
        // (v1.15.2, P0-7) Cancel an in-flight resolve first: without
        // this the Ready branch would re-open the player when the
        // resolve lands after the user closed it.
        loadStreamJob?.cancel()
        loadStreamJob = null
        // (v1.15.6) The stall watchdog belongs to the closing
        // player, not to whatever plays next.
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        if (isFullscreen) setFullscreen(false)
        clearPlayerLockQuietly()
        dismissQualitySheet()
        hidePlayerPoster()
        hidePlayerError()
        hideEndScreen()
        hideRelatedSection()
        // Save the position before the player is stopped (§4).
        saveWatchPosition()
        stopHistorySaving()
        // (v1.15.2, P0-7) playerManager is lateinit and is only built
        // lazily (prewarm / first Ready): tapping × while the first
        // video is still resolving used to crash here.
        if (playerReady) playerManager.stopPlayback()
        currentStreams = null
        currentPlaybackSource = null
        currentPlaybackUrl = null
        currentThumbnailUrl = ""
        currentIsLocalFile = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playerView.visibility = View.GONE
        videoTitle.text = ""
        videoMeta.text = ""
        playerSection.visibility = View.GONE
        setTopSectionHidden(false)
        feedSection.visibility = View.VISIBLE
        // TV only (v1.13.2, Issue 2): the remote returns to the search
        // field. On a phone the field stays unfocused until tapped.
        if (isTelevision) searchInput.requestFocus()
    }

    /**
     * HOME (chip "All" or bottom nav): clear the search field and bring
     * the cached home feed back, or reload it when there is none yet.
     */
    private fun showHome() {
        // A video playing under the feed would keep its audio going
        // (v1.11.0, P0-3): stop it first.
        if (isVideoLoaded()) closePlayer()
        resetFeedLoadMore()
        searchMode = false
        setTopSectionHidden(false)
        suppressSuggestionRefresh = true
        searchInput.setText("")
        suppressSuggestionRefresh = false
        hideSuggestions()
        selectChip(chipAll)
        if (cachedFeedItems.isNotEmpty()) {
            showHomeFeed(cachedFeedItems)
        } else {
            loadHomeFeed()
        }
    }

    /**
     * A category feed (chip or bottom nav): show the query in the search
     * field and run it as a plain search. Deliberately NOT saved to the
     * search history — categories are navigation, not the user's own
     * searches. On failure the state observer shows the generic error
     * and the previous list stays as it was.
     */
    private fun loadCategory(query: String, chip: TextView?) {
        // A video playing under the feed would keep its audio going
        // (v1.11.0, P0-3): stop it first.
        if (isVideoLoaded()) closePlayer()
        resetFeedLoadMore()
        searchMode = false
        setTopSectionHidden(false)
        selectChip(chip)
        // (v1.15.21) Category is navigation: keep the search field
        // empty so the user never has to erase our query first.
        suppressSuggestionRefresh = true
        searchInput.setText("")
        suppressSuggestionRefresh = false
        hideSuggestions()
        lifecycleScope.launch { repository.search(query) }
    }

    /**
     * Social shortcut (v1.7.0): opens the service's own app when it is
     * installed, otherwise its official website in the browser.
     *
     * Login happens inside the service itself, never inside LittleTube:
     * in the app the user is already signed in (or signs in there);
     * on the website they sign in with their own account in the
     * browser. LittleTube never sees or stores any login.
     *
     * Why this exists: on Android 11+ PackageManager hides apps that
     * are not declared in the manifest's <queries> block, so the old
     * code's getLaunchIntentForPackage("com.whatsapp") returned null
     * even with WhatsApp installed, and the tap opened whatsapp.com
     * in the browser instead of the app. The <queries> block now
     * declares every package below, so the check sees the real
     * installed apps. WhatsApp Business and Facebook Lite are tried
     * as fallbacks. Nothing installed at all (no browser either):
     * the generic error status, never a crash.
     */
    private fun openService(webUrl: String, vararg packages: String) {
        for (packageName in packages) {
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            if (launch != null) {
                try {
                    startActivity(launch)
                    return
                } catch (e: ActivityNotFoundException) {
                    // Try the next package in the list.
                }
            }
        }
        // No app installed: the official site in the browser, where the
        // user logs in with their own account. Say so, so the tap never
        // looks dead.
        Toast.makeText(this, R.string.opening_in_browser, Toast.LENGTH_SHORT).show()
        openWeb(webUrl)
    }

    /** Plain browser open, with the same never-crash fallback. */
    private fun openWeb(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            statusText.text = getString(R.string.status_error)
        }
    }

    /** "Sites" shortcut: a few more sites in a simple D-Pad list. */
    private fun showSitesDialog() {
        val sites = arrayOf("Google", "TikTok", "Dailymotion", "Vimeo")
        val urls = arrayOf(
            "https://www.google.com",
            "https://www.tiktok.com",
            "https://www.dailymotion.com",
            "https://vimeo.com"
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.sites_title)
            .setItems(sites) { _, which -> openWeb(urls[which]) }
            .setNegativeButton(R.string.me_close, null)
            .show()
    }

    /** Opens the professional Settings screen (v1.5.0). */
    private fun openSettings() {
        openScreen(SettingsActivity::class.java, "Settings")
    }

    /**
     * Opens an in-app screen with a visible failure (v1.15.34): if
     * the launch ever fails, the user sees why in a toast instead
     * of a tap that silently does nothing.
     */
    // (v1.15.35) Tap diagnostics: the user reports taps only click
    // and no command follows, on every screen. The tab colour
    // changing proved the listener runs, so each step now shows on
    // screen: listener chala -> khol raha hai -> wapas home aaya.
    // One screenshot then shows exactly where the tap stops.
    private var tapStatusView: TextView? = null
    private var lastTapStep: String = ""

    fun showTapStatus(step: String) {
        lastTapStep = step
        val root = findViewById<ViewGroup>(android.R.id.content)
        val view = tapStatusView ?: TextView(this).also { tv ->
            tv.setBackgroundColor(0xCC000000.toInt())
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.textSize = 13f
            tv.setPadding(24, 12, 24, 12)
            tv.isClickable = false
            tv.isFocusable = false
            val params = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.gravity = android.view.Gravity.TOP or
                android.view.Gravity.CENTER_HORIZONTAL
            params.topMargin = dpToPx(90)
            root.addView(tv, params)
            tapStatusView = tv
        }
        view.text = step
        view.visibility = View.VISIBLE
        view.bringToFront()
        view.removeCallbacks(null)
        view.postDelayed({ view.visibility = View.GONE }, 6000)
    }

    private fun openScreen(cls: Class<*>, name: String) {
        showTapStatus("Tap: $name listener chala, khol raha hai...")
        try {
            startActivity(Intent(this, cls))
            showTapStatus("Tap: $name kholne bhej diya")
        } catch (e: Exception) {
            showTapStatus(
                "Tap: $name nahi khula: " +
                    (e.message ?: e.javaClass.simpleName)
            )
            Toast.makeText(
                this,
                name + " could not open: " + (e.message ?: e.javaClass.simpleName),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * MY FILES (pre-v1.13.0 behaviour): open the system's Downloads
     * folder, where the Gallery downloads land. Kept as the fallback —
     * FilesActivity's overflow uses the same intent, and this stays for
     * any future caller. On a device with no Downloads UI (rare, some
     * TV boxes) the status line says so instead of crashing.
     */
    private fun openDownloadsFolder() {
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (e: ActivityNotFoundException) {
            statusText.text = getString(R.string.status_no_file_manager)
        }
    }

    /** Highlights bottom tab [index] (red icon + label) and greys the rest. */
    /**
     * VidMate-style scroll hide (v1.8.0, fixed v1.12.0): hides or shows
     * the top section (search row + category chips + social shortcuts)
     * as one block. The results list has weight 1, so hiding the top
     * gives the videos the freed space. Never hides while the keyboard
     * is actually open — the user is typing then. (The old guard blocked
     * on raw search focus / visible suggestions, which are true from
     * launch because of the TV first-focus — so the collapse could
     * never fire for a user who just opened the app and scrolled. The
     * dismissal below clears focus first, so the guard passes on a
     * swipe (v1.13.10: it used to live in the scroll listener, where
     * it ran on every scroll event and stalled the scroll).
     * The change is instant (v1.13.10 — was an AutoTransition):
     * the animated transition relaid out the whole feed section,
     * including the RecyclerView, on every hide/show, which read as
     * the scroll stopping for a beat. A new feed/search always brings
     * the top back (see showHome, doSearch, loadCategory), so a short
     * list can never trap it hidden.
     */
    private fun setTopSectionHidden(hidden: Boolean) {
        // (v1.15.24) Re-showing always runs: after a search the top
        // row is visible but chips/shortcuts are hidden, and
        // showHome relies on this call to bring them back.
        if (hidden && topSectionHidden) return
        // Scrolling is an explicit "I'm done typing" signal
        // (v1.13.2, Issue 3): clear the search focus, hide the
        // suggestions and dismiss the keyboard — once, here, only
        // when the top actually hides. (v1.13.10) This used to run
        // on EVERY scroll event in the listener, which stalled the
        // scroll; the guard below still sees a cleared field, so a
        // swipe is never blocked by the keyboard animating closed.
        // The old code gated this on isKeyboardOpen(), which was true
        // from launch on phones (focused field bound to the IME), so
        // the hero could never collapse.
        if (hidden && !topSectionHidden) {
            searchInput.clearFocus()
            hideSuggestions()
            hideKeyboard()
        }
        // Only refuse while the user is actually typing: keyboard
        // visibly open AND the search field still focused. The
        // dismissal above clears focus first, so the guard passes
        // on a swipe.
        if (hidden && isKeyboardOpen() && searchInput.hasFocus()) return
        topSectionHidden = hidden
        // (v1.15.24) Naram collapse: animate each top view's height
        // + top margin + alpha over ~220ms. The old instant GONE
        // made the list jump in one frame (screen jhatka khati
        // thi); a height animation grows the list gradually, and
        // only the three header views relayout — the RecyclerView
        // just gets taller, its rows are not rebound.
        animateHeader(searchShow = !hidden, chromeShow = !hidden && !searchMode)
        // (v1.15.34, user order) Bottom nav follows the header:
        // scroll down = icons gone, feed full screen; scroll back
        // up (or reach the top) = icons return.
        animateBottomNav(hidden)
        // Search mode (v1.13.4): bringing the top back restores only
        // the search row — the chips and shortcuts stay hidden until
        // the user clears the search (showHome) or picks a category
        // (loadCategory), so search results keep the full screen.
        // (chrome visibility is part of animateHeader above)
    }

    /** (v1.15.25) Slide the header overlay blocks up/down as one
     *  piece: translationY only, alpha stays 1, no height shrink —
     *  so icons never blur/squash. Feed top padding animates in
     *  the same animator, so the list moves with the header and
     *  never jumps (jhatka). Chrome slides under the search block
     *  in search mode. Reversing mid-animation continues from the
     *  current positions; the token stops stale end callbacks. */
    private fun animateHeader(searchShow: Boolean, chromeShow: Boolean) {
        if (!::headerSearchBlock.isInitialized) return
        val searchH = headerSearchBlock.height.takeIf { it > 0 }
            ?: dpToPx(48)
        val chromeH = headerChromeBlock.height.takeIf { it > 0 }
            ?: dpToPx(116)
        val gap = dpToPx(10)
        // Chrome sits below the (possibly suggestions-expanded)
        // search block.
        (headerChromeBlock.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.let { it.topMargin = searchH + gap; headerChromeBlock.layoutParams = it }
        val targetSearchTy = if (searchShow) 0f else -searchH.toFloat()
        val targetChromeTy = when {
            chromeShow -> 0f
            searchShow -> -chromeH.toFloat()
            else -> -(chromeH + searchH + gap).toFloat()
        }
        val targetPadding = when {
            searchShow && chromeShow -> searchH + gap + chromeH
            searchShow -> searchH
            else -> 0
        }
        val startSearchTy = headerSearchBlock.translationY
        val startChromeTy = headerChromeBlock.translationY
        val startPadding = feedContent.paddingTop
        if (headerAnimator == null &&
            startSearchTy == targetSearchTy &&
            startChromeTy == targetChromeTy &&
            startPadding == targetPadding
        ) return
        val token = ++headerAnimToken
        headerAnimator?.cancel()
        headerSearchBlock.alpha = 1f
        headerChromeBlock.alpha = 1f
        if (searchShow) headerSearchBlock.visibility = View.VISIBLE
        if (chromeShow) headerChromeBlock.visibility = View.VISIBLE
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (headerAnimToken != token) return@addUpdateListener
                val f = anim.animatedValue as Float
                headerSearchBlock.translationY =
                    startSearchTy + (targetSearchTy - startSearchTy) * f
                headerChromeBlock.translationY =
                    startChromeTy + (targetChromeTy - startChromeTy) * f
                feedContent.setPadding(
                    feedContent.paddingLeft,
                    (startPadding + (targetPadding - startPadding) * f).toInt(),
                    feedContent.paddingRight,
                    feedContent.paddingBottom
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (headerAnimToken != token) return
                    headerAnimator = null
                    headerSearchBlock.translationY = targetSearchTy
                    headerChromeBlock.translationY = targetChromeTy
                    headerSearchBlock.visibility =
                        if (searchShow) View.VISIBLE else View.INVISIBLE
                    headerChromeBlock.visibility =
                        if (chromeShow) View.VISIBLE else View.INVISIBLE
                    feedContent.setPadding(
                        feedContent.paddingLeft, targetPadding,
                        feedContent.paddingRight, feedContent.paddingBottom
                    )
                }
            })
        }
        headerAnimator = animator
        animator.start()
    }

    private var bottomNavScrollHidden = false

    /**
     * Slides the bottom pill nav down/up with the header collapse
     * (v1.15.34). Translation only, ~220 ms like the header, so no
     * jhatka; GONE at the end of hiding gives the feed the space
     * (top-anchored rows do not move, more feed just shows below).
     * Fullscreen/PiP own the nav's visibility then — scroll state
     * never resurrects it there.
     */
    private fun animateBottomNav(hidden: Boolean) {
        if (!::bottomNav.isInitialized) return
        if (hidden == bottomNavScrollHidden) return
        bottomNavScrollHidden = hidden
        if (isFullscreen) return
        bottomNav.animate().cancel()
        if (hidden) {
            val shift = (bottomNav.height + dpToPx(16)).toFloat()
            bottomNav.animate()
                .translationY(shift)
                .alpha(0f)
                .setDuration(220)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (bottomNavScrollHidden && !isFullscreen) {
                        bottomNav.visibility = View.GONE
                    }
                }
                .start()
        } else {
            bottomNav.visibility = View.VISIBLE
            bottomNav.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    /** Snap header overlay + feed padding to the current state
     *  (first layout / suggestions expanded). No animation. */
    private fun syncHeaderLayout() {
        if (!::headerSearchBlock.isInitialized) return
        if (headerSearchBlock.height <= 0) return
        val searchH = headerSearchBlock.height
        val chromeH = headerChromeBlock.height
        val gap = dpToPx(10)
        (headerChromeBlock.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.let { it.topMargin = searchH + gap; headerChromeBlock.layoutParams = it }
        val chromeShow = !topSectionHidden && !searchMode
        headerSearchBlock.translationY =
            if (topSectionHidden) -searchH.toFloat() else 0f
        headerChromeBlock.translationY = when {
            chromeShow -> 0f
            !topSectionHidden -> -chromeH.toFloat()
            else -> -(chromeH + searchH + gap).toFloat()
        }
        headerSearchBlock.visibility =
            if (topSectionHidden) View.INVISIBLE else View.VISIBLE
        headerChromeBlock.visibility =
            if (chromeShow) View.VISIBLE else View.INVISIBLE
        val padding = when {
            topSectionHidden -> 0
            searchMode -> searchH
            else -> searchH + gap + chromeH
        }
        feedContent.setPadding(
            feedContent.paddingLeft, padding,
            feedContent.paddingRight, feedContent.paddingBottom
        )
    }

    /** Fresh list = fresh endless scroll (v1.15.24). */
    private fun resetFeedLoadMore() {
        feedGeneration++
        feedLoadMoreJob?.cancel()
        feedLoadMoreJob = null
        feedLoadMoreExhausted = false
        homeMorePage = 0
    }

    /** Near-the-bottom check + next feed/search batch (v1.15.24).
     *  Home feed rotates related queries (history terms first);
     *  search/category continues the extractor's own next pages.
     *  Duplicates are dropped by video id in the adapter. */
    private fun maybeLoadMoreFeed(recyclerView: RecyclerView) {
        if (feedLoadMoreJob?.isActive == true || feedLoadMoreExhausted) return
        if (playerSection.visibility == View.VISIBLE) return
        val layout = recyclerView.layoutManager as? LinearLayoutManager
            ?: return
        val total = resultsAdapter.itemCount
        if (total == 0) return
        val lastVisible = layout.findLastVisibleItemPosition()
        if (lastVisible < total - LOAD_MORE_THRESHOLD) return
        val exclude = resultsAdapter.currentVideoIds()
        if (exclude.isEmpty()) return
        val home = showingHomeFeed
        val generation = feedGeneration
        feedLoadMoreJob = lifecycleScope.launch {
            val batch = if (home) {
                val queries = homeMoreQueries()
                val query = queries[homeMorePage % queries.size]
                val deep = 60 + 30 * (homeMorePage / queries.size)
                homeMorePage++
                repository.fetchMoreByQuery(query, exclude, deep)
            } else {
                repository.searchMore(exclude)
            }
            if (generation != feedGeneration) return@launch
            if (batch.isEmpty()) {
                // One empty batch can be a transient page failure;
                // only a second straight empty ends paging, and the
                // flag resets on any fresh list.
                if (!home && !repository.hasSearchMore()) {
                    feedLoadMoreExhausted = true
                } else if (home && homeMorePage > homeMoreQueries().size * 2) {
                    feedLoadMoreExhausted = true
                }
                return@launch
            }
            val added = resultsAdapter.appendItems(batch)
            if (added == 0 && !home && !repository.hasSearchMore()) {
                feedLoadMoreExhausted = true
            }
            if (showingHomeFeed) {
                cachedFeedItems = cachedFeedItems +
                    batch.filter { videoIdOf(it.url) !in exclude }
            }
        }
    }

    /** Queries that keep the home feed going (v1.15.24): the user's
     *  own recent searches first (related to what they watch), then
     *  broad category terms. Rotated one per load-more page. */
    private fun homeMoreQueries(): List<String> {
        val history = searchHistory.load().take(3)
        return (history + listOf(
            QUERY_MUSIC, "pakistani songs", QUERY_COMEDY,
            "drama episode", QUERY_GAMING, QUERY_INDIAN_POP,
            QUERY_ACTION, "new songs"
        )).distinct()
    }

    /** Related endless scroll under the player (v1.15.24): more
     *  videos related to the playing one — its title/uploader as
     *  the query, rotating to broader terms — deduped by id and
     *  never repeating the playing video itself. */
    private fun maybeLoadMoreRelated() {
        if (relatedLoadMoreJob?.isActive == true ||
            relatedLoadMoreExhausted
        ) return
        val streams = currentStreams ?: return
        if (relatedAdapter.itemCount == 0) return
        val exclude = relatedAdapter.currentVideoIds() +
            videoIdOf(streams.pageUrl)
        relatedLoadMoreJob = lifecycleScope.launch {
            val queries = listOf(
                streams.title,
                streams.uploader,
                "${streams.uploader} songs",
                QUERY_MUSIC
            ).filter { it.isNotBlank() }.distinct()
            val query = queries[relatedMorePage % queries.size]
            val deep = 60 + 30 * (relatedMorePage / queries.size)
            relatedMorePage++
            val batch = repository.fetchMoreByQuery(query, exclude, deep)
            // A different video opened meanwhile: discard the batch.
            if (currentStreams?.pageUrl != streams.pageUrl) return@launch
            if (batch.isEmpty()) {
                if (relatedMorePage > queries.size * 2) {
                    relatedLoadMoreExhausted = true
                }
                return@launch
            }
            relatedAdapter.appendItems(batch)
            showRelatedSectionIfAny()
        }
    }

    /** Search-mode chrome (v1.13.4): hides only the chips and the
     *  shortcuts, leaving the search row pinned — so search results
     *  get the full screen while the query stays visible and
     *  editable. Called from doSearch; restored by showHome /
     *  loadCategory (which clear searchMode first). */
    private fun setSearchChromeHidden(hidden: Boolean) {
        // (v1.15.24) Same naram height animation as the scroll
        // collapse, instead of the AutoTransition relayout.
        animateHeader(searchShow = !topSectionHidden, chromeShow = !hidden)
    }

    /** Empty-state watermark (v1.13.4, VidMate reference): a faint
     *  "LiteTube" wordmark centred in the results area, shown only
     *  while the feed is visible, the list holds no videos and
     *  nothing is loading — the landing page's idle face, never over
     *  videos or skeleton cards (those keep itemCount above zero). */
    private fun updateEmptyWatermark() {
        val show = feedSection.visibility == View.VISIBLE &&
            loadingBar.visibility != View.VISIBLE &&
            resultsAdapter.itemCount == 0
        emptyWatermark.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** True while the soft keyboard is visibly open (v1.13.2, Issue 3).
     *  The old check used InputMethodManager.isAcceptingText(), which
     *  is true whenever ANY text field is focused and bound to the IME
     *  — including the search field focused at launch — so the
     *  hero-hide guard was locked from the moment the app opened.
     *  WindowInsets reports the keyboard's actual visibility instead;
     *  null insets (view not attached yet) count as closed. */
    private fun isKeyboardOpen(): Boolean {
        val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return false
        return insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    /** Dismiss the soft keyboard, if one is showing. */
    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private var selectedBottomTab = TAB_HOME

    private fun selectBottomTab(index: Int) {
        selectedBottomTab = index
        val selectedColor = ContextCompat.getColor(this, R.color.lt_red)
        // Idle tabs are dark on the white pill bar (v1.13.4); white
        // belonged to the old dark navy bar and was invisible here.
        val idleColor = ContextCompat.getColor(this, R.color.lt_text_primary)
        for (i in bottomTabLabels.indices) {
            val active = i == index
            bottomTabLabels[i].setTextColor(if (active) selectedColor else idleColor)
            bottomTabIcons[i].imageTintList =
                ColorStateList.valueOf(if (active) selectedColor else idleColor)
        }
    }

    // ---- Download quality sheet (v1.12.0, VidMate-style) ----

    /** Human size for an estimated byte count ("~52 MB", "~800 KB");
     *  empty when the size is unknown (never blocks, never lies). */
    private fun formatEstimatedSize(sizeBytes: Long): String = when {
        sizeBytes <= 0 -> ""
        // VidMate style: two-decimal MB (v1.15.22).
        else -> "~%.2fMB".format(sizeBytes / (1024.0 * 1024.0))
    }

    /**
     * Opens the download quality sheet for the currently playing video
     * (player arrow). Lists ONLY the qualities that actually exist for
     * this video — Best + each distinct progressive height present +
     * Audio — each row labelled with the ACTUAL quality that will
     * download (a 1080p row never appears when the tallest progressive
     * stream is 720p). The row matching the Settings default quality
     * is pre-highlighted with a check. Tapping a row starts the
     * download with that quality, explicitly — no spinner is read.
     */
    private fun showDownloadQualitySheet() {
        val streams = currentStreams ?: return
        showDownloadQualitySheet(streams)
    }

    /** Same sheet for a resolved stream set (card download icon / ⋮
     *  menu): the streams were resolved first, so no playback and no
     *  state change — the sheet just needs them to list qualities.
     *  (v1.13.0, §3: rename field + folder override + free space on
     *  the sheet; exact sizes replace the "~" estimate as HEAD probes
     *  return. v1.13.0, §6b: a subtitles row when captions exist.) */
    private fun showDownloadQualitySheet(streams: StreamSet) {
        val options = qualitySheetOptions(streams)
        if (options.isEmpty()) {
            Toast.makeText(this, R.string.status_download_failed, Toast.LENGTH_SHORT).show()
            return
        }
        dismissQualitySheet()
        val dialog = BottomSheetDialog(this)
        val sheetView = layoutInflater.inflate(R.layout.download_quality_sheet, null)
        val container = sheetView.findViewById<LinearLayout>(R.id.qualitySheetOptions)

        // Header (v1.15.21): thumbnail + title + Rename link.
        sheetView.findViewById<TextView>(R.id.qualitySheetTitle).text = streams.title
        val thumb = sheetView.findViewById<ImageView>(R.id.qualitySheetThumb)
        if (currentThumbnailUrl.isNotBlank()) thumbnailLoader.load(currentThumbnailUrl, thumb)
        val durationBadge = sheetView.findViewById<TextView>(R.id.qualitySheetDuration)
        val durationText = formatDuration(streams.durationSeconds)
        durationBadge.text = durationText
        durationBadge.visibility = if (durationText.isEmpty()) View.GONE else View.VISIBLE
        val renameField = sheetView.findViewById<EditText>(R.id.qualitySheetRename)
        renameField.setText(QualitySelector.safeFileName(streams.title))
        sheetView.findViewById<View>(R.id.qualitySheetRenameLink).setOnClickListener {
            renameField.visibility =
                if (renameField.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (renameField.visibility == View.VISIBLE) renameField.requestFocus()
        }

        // Folder override: same three real subfolders as Settings.
        val folderValues = listOf("LittleTube", "Videos", "")
        val folderLabels = listOf(
            getString(R.string.settings_folder_litetube),
            getString(R.string.settings_folder_videos),
            getString(R.string.settings_folder_none)
        )
        val folderSpinner = sheetView.findViewById<Spinner>(R.id.qualitySheetFolder)
        folderSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item, folderLabels
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        folderSpinner.setSelection(
            folderValues.indexOf(settings.downloadSubfolder).takeIf { it >= 0 } ?: 0
        )
        val pathView = sheetView.findViewById<TextView>(R.id.qualitySheetPath)
        fun refreshPath() {
            val sub = folderValues.getOrElse(folderSpinner.selectedItemPosition) { "" }
            val path = "Download/" + if (sub.isEmpty()) "" else "$sub/"
            pathView.text = getString(R.string.sheet_path, path)
        }
        refreshPath()
        folderSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) =
                refreshPath()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        sheetView.findViewById<View>(R.id.qualitySheetChangeLink).setOnClickListener {
            folderSpinner.visibility = View.VISIBLE
            folderSpinner.performClick()
        }
        // Storage: free / total on the public volume.
        val (free, total) = storageBytes()
        sheetView.findViewById<TextView>(R.id.qualitySheetFreeSpace).text =
            getString(R.string.sheet_storage, formatBytes(free), formatBytes(total))
        sheetView.findViewById<android.widget.ProgressBar>(
            R.id.qualitySheetStorageBar
        ).progress = if (total > 0) {
            ((total - free) * 100 / total).toInt().coerceIn(0, 100)
        } else {
            0
        }

        // Sections Music / Video / Subtitles with radio select;
        // the big DOWNLOAD button starts the selected option.
        val effectiveDefault = settings.lastUsedQuality ?: settings.defaultQuality
        // (v1.15.36) Pre-select the Settings default row BEFORE any
        // row is rendered. The old in-loop fallback selected the
        // first VIDEO row it met — the tallest DASH row (2160p /
        // 1440p VP9) — so a plain DOWNLOAD tap fetched the biggest,
        // laggiest file and the Settings default never applied.
        var selected: QualityOption? =
            defaultSheetOption(options, streams, effectiveDefault)
        val radioViews = mutableListOf<Pair<QualityOption, ImageView>>()
        val labelViews = mutableListOf<Pair<QualityOption, TextView>>()
        val sublabelViews = mutableListOf<Pair<QualityOption, TextView>>()
        fun refreshRadios() {
            for ((opt, radio) in radioViews) {
                radio.setImageResource(
                    if (opt === selected) R.drawable.ic_radio_on else R.drawable.ic_radio_off
                )
            }
            for ((opt, label) in labelViews) {
                label.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (opt === selected) R.color.lt_red
                        else R.color.lt_text_primary
                    )
                )
            }
        }
        for (section in listOf("MUSIC", "VIDEO", "SUBTITLES")) {
            val sectionOptions = options.filter { it.section == section }
            if (sectionOptions.isEmpty()) continue
            // Section header: red circle icon + name (VidMate).
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(10), 0, dpToPx(4))
            }
            val headerIcon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(24), dpToPx(24))
                setBackgroundResource(R.drawable.sheet_icon_bg)
                setImageResource(
                    if (section == "MUSIC") R.drawable.ic_music_note
                    else R.drawable.ic_play
                )
                imageTintList = ColorStateList.valueOf(
                    android.graphics.Color.WHITE
                )
                setPadding(dpToPx(5), dpToPx(5), dpToPx(5), dpToPx(5))
            }
            val header = TextView(this).apply {
                text = getString(
                    when (section) {
                        "MUSIC" -> R.string.sheet_music
                        "SUBTITLES" -> R.string.sheet_subtitles
                        else -> R.string.sheet_video
                    }
                )
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.lt_text_primary))
                setPadding(dpToPx(8), 0, 0, 0)
            }
            headerRow.addView(headerIcon)
            headerRow.addView(header)
            container.addView(headerRow)
            // Two-column grid like the VidMate sheet.
            for (pair in sectionOptions.chunked(2)) {
                val gridRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for (option in pair) {
                    val row = layoutInflater.inflate(
                        R.layout.download_quality_row, gridRow, false
                    )
                    row.layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                    val label = row.findViewById<TextView>(R.id.qualityRowLabel)
                    val sublabel = row.findViewById<TextView>(R.id.qualityRowSublabel)
                    val radio = row.findViewById<ImageView>(R.id.qualityRowRadio)
                    row.findViewById<ImageView>(R.id.qualityRowCheck).visibility = View.GONE
                    label.text = option.label
                    label.textSize = 15f
                    sublabel.text = option.sublabel
                    sublabel.visibility =
                        if (option.sublabel.isEmpty()) View.GONE else View.VISIBLE
                    row.isEnabled = option.enabled
                    row.alpha = if (option.enabled) 1f else 0.5f
                    row.setOnClickListener {
                        if (!option.enabled) {
                            Toast.makeText(
                                this, R.string.download_unavailable_toast,
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setOnClickListener
                        }
                        selected = option
                        refreshRadios()
                    }
                    gridRow.addView(row)
                    radioViews.add(option to radio)
                    labelViews.add(option to label)
                    sublabelViews.add(option to sublabel)
                }
                if (pair.size == 1) {
                    gridRow.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                        )
                    })
                }
                container.addView(gridRow)
            }
        }
        if (selected == null) selected = options.firstOrNull { it.enabled }
        refreshRadios()
        sheetView.findViewById<View>(R.id.qualitySheetDownloadButton).setOnClickListener {
            val option = selected ?: return@setOnClickListener
            dialog.dismiss()
            val rename = renameField.text.toString()
            val subfolder = folderValues.getOrElse(folderSpinner.selectedItemPosition) { "" }
            if (option.subtitleStream != null) {
                downloadSubtitleFile(streams, option.subtitleStream)
            } else {
                // (v1.15.29) Single downloads go through the queue
                // too, so My Files shows the active download with
                // progress + speed (the old GalleryDownloader path
                // was invisible while it ran). Subtitles stay direct.
                enqueueSingleDownload(streams, option, rename, subfolder)
            }
            refreshDownloadsBadge()
        }
        dialog.setContentView(sheetView)
        // (v1.15.25) Open fully expanded: whole sheet on one screen.
        dialog.setOnShowListener {
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
        }
        dialog.setOnDismissListener { if (qualitySheetDialog === dialog) qualitySheetDialog = null }
        qualitySheetDialog = dialog
        dialog.show()
        probeExactSizes(dialog, sublabelViews)
    }

    /** Free + total bytes on the public storage volume. */
    private fun storageBytes(): Pair<Long, Long> = try {
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        stat.availableBytes to stat.totalBytes
    } catch (e: Exception) { 0L to 0L }

    /** One sheet row: the quality to download, its honest label, its
     *  sublabel (actual quality + estimated size) and the stream URL
     *  (used only to match the Settings default row). [sublabelPrefix]
     *  is the part before the size, so a HEAD probe can rebuild the
     *  sublabel with the exact size. [audioStream] carries the exact
     *  audio stream for audio rows; [subtitleStream] marks the
     *  subtitle row (it downloads the .vtt instead of a media file).
     *  [dashVideo]/[dashAudio] carry the DASH pair for 1080p/1440p
     *  rows (video-only + AAC audio, muxed into one MP4);
     *  [secondStreamUrl] is the audio half's URL, so the exact-size
     *  probe can add both halves. [enabled] is false for a DASH height
     *  the video cannot provide (v1.13.6, §4): the row shows greyed
     *  out with the reason instead of being hidden — tapping it only
     *  explains, it never downloads. */
    private data class QualityOption(
        val quality: DownloadQuality,
        val label: String,
        val sublabel: String,
        val sublabelPrefix: String,
        val estimatedSizeBytes: Long,
        val streamUrl: String?,
        val audioStream: AudioStream? = null,
        val subtitleStream: SubtitlesStream? = null,
        val dashVideo: VideoStream? = null,
        val dashAudio: AudioStream? = null,
        val secondStreamUrl: String? = null,
        val enabled: Boolean = true,
        /** Sheet section: MUSIC / VIDEO / SUBTITLES (v1.15.21). */
        val section: String = "VIDEO"
    )

    /**
     * Builds the sheet rows for [streams]: DASH 2160p/1440p/1080p
     * (real heights) first, then Best + each distinct progressive
     * height present + one row per distinct audio stream + one row
     * per subtitle language when captions exist, de-duplicated by the
     * actual stream they download (BEST and P1080 are usually the
     * same file). Rows are ordered best-first. Returns empty when
     * there is nothing downloadable at all.
     *
     * (v1.13.10) Each DASH height offers MP4 first (AVC+AAC, when
     * YouTube ships it) and WebM second (VP9+Opus — the only HD+
     * download path on VP9-only videos, where no AVC stream exists
     * to mux into MP4). A height with neither pair shows greyed out
     * with the reason instead of being hidden. The label always
     * carries the container ("· MP4" / "· WebM") so a row can never
     * be confused with a progressive row of the same height.
     */
    private fun dashQualityForHeight(height: Int, webm: Boolean): DownloadQuality =
        if (webm) when (height) {
            2160 -> DownloadQuality.DASH_WEBM_2160
            1440 -> DownloadQuality.DASH_WEBM_1440
            1080 -> DownloadQuality.DASH_WEBM_1080
            720 -> DownloadQuality.DASH_WEBM_720
            480 -> DownloadQuality.DASH_WEBM_480
            360 -> DownloadQuality.DASH_WEBM_360
            240 -> DownloadQuality.DASH_WEBM_240
            else -> DownloadQuality.DASH_WEBM_144
        } else when (height) {
            2160 -> DownloadQuality.DASH_2160
            1440 -> DownloadQuality.DASH_1440
            1080 -> DownloadQuality.DASH_1080
            720 -> DownloadQuality.DASH_720
            480 -> DownloadQuality.DASH_480
            360 -> DownloadQuality.DASH_360
            240 -> DownloadQuality.DASH_240
            else -> DownloadQuality.DASH_144
        }

    /** VidMate label: "720P HD (MP4)", "1080P60 HD (MP4)", "480P (MP4)". */
    private fun sheetVideoLabel(actualLabel: String, container: String): String {
        val match = Regex("""(\d+)p(\d+)?""").find(actualLabel)
        if (match == null) return "$actualLabel ($container)"
        val height = match.groupValues[1].toInt()
        val fps = match.groupValues[2].toIntOrNull() ?: 0
        val hd = if (height >= 720) " HD" else ""
        val fpsText = if (fps > 30) fps.toString() else ""
        return "${height}P$fpsText$hd ($container)"
    }

    /** (v1.15.36) The row the sheet pre-selects: the Settings
     *  default (or last-used progressive quality), never the
     *  tallest row. BEST / P720 and friends resolve to the actual
     *  progressive stream QualitySelector picks — usually the
     *  720p H.264 MP4 — and that exact row is selected. When no
     *  progressive row exists (SABR-only video), the tallest MP4
     *  row at or below the default's height cap wins (BEST caps
     *  at 720p here: "best available" must not silently mean a
     *  2160p VP9 file that lags in other players; higher rows
     *  stay one tap away for the user to choose). */
    private fun defaultSheetOption(
        options: List<QualityOption>,
        streams: StreamSet,
        effectiveDefault: DownloadQuality
    ): QualityOption? {
        val videoOptions = options.filter {
            it.enabled && it.section == "VIDEO" &&
                it.quality != DownloadQuality.AUDIO &&
                it.subtitleStream == null
        }
        if (videoOptions.isEmpty()) return null
        val progressiveUrl = QualitySelector.selectVideo(
            streams.videoStreams, effectiveDefault
        )?.stream?.url
        if (progressiveUrl != null) {
            videoOptions.firstOrNull { it.streamUrl == progressiveUrl }
                ?.let { return it }
        }
        videoOptions.firstOrNull { it.quality == effectiveDefault }
            ?.let { return it }
        val cap = when (effectiveDefault) {
            DownloadQuality.P1080 -> 1080
            DownloadQuality.P480 -> 480
            DownloadQuality.P360 -> 360
            DownloadQuality.P144 -> 144
            // BEST and P720 both land on the smooth 720p row.
            else -> 720
        }
        fun heightOfOption(option: QualityOption): Int =
            Regex("""(\d+)P""").find(option.label)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val atOrBelowCap = videoOptions.filter { heightOfOption(it) in 1..cap }
        // MP4 (H.264) before WebM VP9 at the same height.
        return atOrBelowCap.sortedWith(
            compareByDescending<QualityOption> { heightOfOption(it) }
                .thenByDescending { !it.quality.name.startsWith("DASH_WEBM_") }
        ).firstOrNull()
            ?: videoOptions.minByOrNull { heightOfOption(it) }
    }

    private fun qualitySheetOptions(streams: StreamSet): List<QualityOption> {
        val options = mutableListOf<QualityOption>()
        val seenUrls = mutableSetOf<String>()
        val dashHeights = mutableSetOf<Int>()
        // (Phase 2) Downloads pick from progressive + direct
        // video-only + SABR streams; streams.videoStreams alone
        // hid every direct 1080p/1440p/2160p DASH pair.
        val downloadable = streams.downloadableVideoStreams()
        // (v1.15.36) Heights a progressive H.264 stream already
        // covers (720p and below on most videos): the progressive
        // row below is the one offered, not a muxed DASH row of
        // the same height. The progressive file is smaller and
        // plays smoothly in every player; it is also the Settings
        // default the sheet pre-selects. DASH rows at these
        // heights only appear when no progressive stream exists
        // (SABR-only videos).
        val progressiveHeights = streams.videoStreams
            .filter {
                !it.isVideoOnly && QualitySelector.isAvcOrUnknown(it)
            }
            .mapNotNull {
                Regex("""(\d+)p""").find(it.resolution)
                    ?.groupValues?.get(1)?.toIntOrNull()
            }
            .toSet()
        // DASH (v1.13.2 MP4; v1.13.10 WebM): real 2160p / 1440p /
        // 1080p — video-only + audio, muxed into one file.
        for (height in listOf(2160, 1440, 1080, 720, 480, 360, 240, 144)) {
            if (height <= 720 && height in progressiveHeights) continue
            val dash = QualitySelector.selectDash(
                downloadable, streams.audioStreams, height
            )
            if (dash != null) {
                val videoUrl = dash.video.url ?: continue
                val audioUrl = dash.audio.url ?: continue
                val size = QualitySelector.estimateDashSizeBytes(
                    dash.video, dash.audio, streams.durationSeconds
                )
                options.add(
                    QualityOption(
                        quality = dashQualityForHeight(height, webm = false),
                        label = sheetVideoLabel(dash.actualLabel, "MP4"),
                        sublabel = formatEstimatedSize(size),
                        sublabelPrefix = "",
                        estimatedSizeBytes = size,
                        streamUrl = videoUrl,
                        secondStreamUrl = audioUrl,
                        dashVideo = dash.video,
                        dashAudio = dash.audio
                    )
                )
                dashHeights.add(height)
                continue
            }
            // No AVC+AAC pair at this height: try VP9+Opus → WebM
            // (v1.13.10). Most modern HD uploads are VP9-only, so
            // this is the row that actually unlocks the height.
            val webm = QualitySelector.selectDashWebm(
                downloadable, streams.audioStreams, height
            )
            if (webm != null) {
                val videoUrl = webm.video.url ?: continue
                val audioUrl = webm.audio.url ?: continue
                val size = QualitySelector.estimateDashSizeBytes(
                    webm.video, webm.audio, streams.durationSeconds
                )
                options.add(
                    QualityOption(
                        quality = dashQualityForHeight(height, webm = true),
                        label = sheetVideoLabel(webm.actualLabel, "WebM VP9"),
                        sublabel = formatEstimatedSize(size),
                        sublabelPrefix = "",
                        estimatedSizeBytes = size,
                        streamUrl = videoUrl,
                        secondStreamUrl = audioUrl,
                        dashVideo = webm.video,
                        dashAudio = webm.audio
                    )
                )
                dashHeights.add(height)
                continue
            }
            // (Phase 2) No direct pair: a SABR pair at this height
            // downloads through the SABR session instead (segments
            // + mux) — SABR-only videos get real rows, not greyed
            // ones. MP4 family first, then WebM, same order as the
            // direct pairs above.
            val sabrMp4 = QualitySelector.selectSabrDash(
                downloadable, streams.audioStreams, height, webm = false
            )
            val sabrWebm = if (sabrMp4 == null) {
                QualitySelector.selectSabrDash(
                    downloadable, streams.audioStreams, height, webm = true
                )
            } else {
                null
            }
            val sabr = sabrMp4 ?: sabrWebm
            if (sabr != null) {
                val size = QualitySelector.estimateDashSizeBytes(
                    sabr.video, sabr.audio, streams.durationSeconds
                )
                options.add(
                    QualityOption(
                        quality = dashQualityForHeight(
                            height, webm = sabrWebm != null
                        ),
                        label = sheetVideoLabel(
                            sabr.actualLabel,
                            if (sabrWebm != null) "WebM VP9" else "MP4"
                        ),
                        sublabel = formatEstimatedSize(size),
                        sublabelPrefix = "",
                        estimatedSizeBytes = size,
                        // No URL exists; the pair itself routes the
                        // tap to the SABR downloader.
                        streamUrl = null,
                        dashVideo = sabr.video,
                        dashAudio = sabr.audio
                    )
                )
                dashHeights.add(height)
                continue
            }
            // Lower heights with no pair are skipped silently —
            // progressive rows below may still cover them, and a
            // greyed 144p row is noise. (v1.15.20)
            if (height < 1080) continue
            // Neither pair exists at this height (v1.13.6, §4): show
            // the row greyed out instead of hiding it — the cap is
            // per video, and the user can see it.
            val extensions = QualitySelector.videoOnlyExtensionsAtHeight(
                downloadable, height
            )
            val reason = if (extensions.contains("webm")) {
                getString(R.string.download_unavailable_vp9, height)
            } else {
                getString(R.string.download_unavailable_video, height)
            }
            options.add(
                QualityOption(
                    quality = dashQualityForHeight(height, webm = false),
                    label = sheetVideoLabel("${height}p", "MP4"),
                    sublabel = reason,
                    sublabelPrefix = "",
                    estimatedSizeBytes = -1L,
                    streamUrl = null,
                    enabled = false
                )
            )
        }
        for (quality in listOf(
            DownloadQuality.BEST, DownloadQuality.P1080, DownloadQuality.P720,
            DownloadQuality.P480, DownloadQuality.P360, DownloadQuality.P144
        )) {
            val selected = QualitySelector.selectVideo(streams.videoStreams, quality) ?: continue
            // (v1.15.25) No duplicate height: DASH row already covers it.
            val progHeight = Regex("""(\d+)p""").find(selected.actualLabel)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (progHeight != null && progHeight in dashHeights) continue
            val url = selected.stream.url ?: continue
            if (!seenUrls.add(url)) continue
            val size = QualitySelector.estimateVideoSizeBytes(selected.stream, streams.durationSeconds)
            val label = sheetVideoLabel(
                selected.actualLabel,
                QualitySelector.videoExtension(selected.stream).uppercase()
            )
            val prefix = ""
            val sizeText = formatEstimatedSize(size)
            val sublabel = listOf(prefix, sizeText).filter { it.isNotEmpty() }.joinToString(" • ")
            options.add(
                QualityOption(quality, label, sublabel, prefix, size, url)
            )
        }
        // Audio: one row per distinct native stream (v1.13.0, §3) —
        // "Audio only · M4A 128 kbps", never a fake MP3 row.
        // (Phase 2) When no direct audio URL exists, SABR audio
        // rows appear instead and download via the SABR session.
        val directAudio = QualitySelector.selectAudioOptions(streams.audioStreams)
        val audioOptions = if (directAudio.isNotEmpty()) {
            directAudio
        } else {
            QualitySelector.selectAudioOptions(
                streams.audioStreams, requireUrl = false
            ).filter { it.deliveryMethod == DeliveryMethod.SABR }
        }
        val seenAudio = mutableSetOf<String>()
        var musicCount = 0
        for (audio in audioOptions) {
            if (musicCount >= 4) break
            val url = audio.url
            val ext = QualitySelector.audioExtension(audio).uppercase()
            // Bitrate may already be kbps (128) or bps (128000);
            // never show "0 kbps" (v1.15.22).
            val kbps = when {
                audio.averageBitrate <= 0 -> 0
                audio.averageBitrate < 1000 -> audio.averageBitrate
                else -> audio.averageBitrate / 1000
            }
            if (!seenAudio.add("$kbps-$ext")) continue
            musicCount++
            val label = if (kbps > 0) "${kbps}K ($ext)" else "Audio ($ext)"
            val size = QualitySelector.estimateAudioSizeBytes(audio, streams.durationSeconds)
            val sublabel = formatEstimatedSize(size)
            options.add(
                QualityOption(
                    quality = DownloadQuality.AUDIO,
                    label = label,
                    sublabel = sublabel,
                    sublabelPrefix = "",
                    estimatedSizeBytes = size,
                    streamUrl = url,
                    audioStream = audio,
                    section = "MUSIC"
                )
            )
        }
        // Subtitles (v1.13.0, §6b): one row per language, real
        // captions first (auto-generated last).
        val seenLanguages = mutableSetOf<String>()
        for (sub in streams.subtitles.sortedBy { it.isAutoGenerated }.take(2)) {
            val lang = sub.languageTag
            if (!seenLanguages.add(lang)) continue
            val prefix = if (sub.isAutoGenerated) "$lang · auto-generated" else lang
            options.add(
                QualityOption(
                    quality = DownloadQuality.AUDIO,
                    label = getString(R.string.download_subtitle),
                    sublabel = prefix,
                    sublabelPrefix = prefix,
                    estimatedSizeBytes = -1L,
                    streamUrl = null,
                    subtitleStream = sub,
                    section = "SUBTITLES"
                )
            )
        }
        return options
    }

    /** One short-timeout HEAD per sheet row (v1.13.0, §3): exact sizes
     *  replace the "~" estimate as they arrive; a row keeps its
     *  estimate when the HEAD fails, times out, or returns no length.
     *  Runs only while the sheet is open. */
    private fun probeExactSizes(
        dialog: BottomSheetDialog,
        rows: List<Pair<QualityOption, TextView>>
    ) {
        val probeClient = OkHttpClient.Builder()
            .callTimeout(1500, TimeUnit.MILLISECONDS)
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
        lifecycleScope.launch {
            for ((option, sublabelView) in rows) {
                val url = option.streamUrl ?: continue
                if (option.subtitleStream != null) continue
                launch {
                    // DASH row: the exact size is video + audio, and
                    // both halves must answer — one silent half keeps
                    // the "~" estimate for the whole row.
                    val exact = if (option.secondStreamUrl != null) {
                        val first = async {
                            QualitySelector.probeContentLength(probeClient, url)
                        }
                        val second = async {
                            QualitySelector.probeContentLength(
                                probeClient, option.secondStreamUrl
                            )
                        }
                        val a = first.await()
                        val b = second.await()
                        if (a > 0 && b > 0) a + b else -1L
                    } else {
                        QualitySelector.probeContentLength(probeClient, url)
                    }
                    if (exact > 0 && qualitySheetDialog === dialog) {
                        val sizeText = formatExactSize(exact)
                        val newSublabel = listOf(option.sublabelPrefix, sizeText)
                            .filter { it.isNotEmpty() }.joinToString(" • ")
                        sublabelView.text = newSublabel
                        sublabelView.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /** Human size for a VERIFIED byte count ("52 MB", "800 KB") — no
     *  "~": this size came from the server's Content-Length, not an
     *  estimate. Empty when unknown. */
    private fun formatExactSize(sizeBytes: Long): String = when {
        sizeBytes <= 0 -> ""
        else -> "%.2fMB".format(sizeBytes / (1024.0 * 1024.0))
    }

    /** Human size for a byte count ("2.3 GB", "850 MB") for free-space
     *  display. */
    private fun formatBytes(sizeBytes: Long): String = when {
        sizeBytes >= 1024L * 1024L * 1024L ->
            "%.1f GB".format(sizeBytes / (1024.0 * 1024.0 * 1024.0))
        sizeBytes >= 1024L * 1024L -> "%d MB".format(sizeBytes / (1024L * 1024L))
        sizeBytes >= 1024L -> "%d KB".format(sizeBytes / 1024L)
        else -> "$sizeBytes B"
    }

    /** Free bytes on the public storage volume (VidMate shows this on
     *  its sheet too). 0 when it cannot be told. */
    private fun freeSpaceBytes(): Long {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            stat.availableBytes
        } catch (e: Exception) {
            0L
        }
    }

    /** Subtitle row (v1.13.0, §6b): downloads the .vtt next to the
     *  video. The downloader verifies the file holds real caption
     *  text; an empty file reports "no subtitles", never "saved". */
    private fun downloadSubtitleFile(streams: StreamSet, subtitle: SubtitlesStream) {
        val url = subtitle.url ?: run {
            Toast.makeText(this, R.string.subtitle_no_captions, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, R.string.subtitle_downloading, Toast.LENGTH_SHORT).show()
            val ok = downloader.downloadSubtitle(streams.title, url, subtitle.languageTag)
            Toast.makeText(
                this@MainActivity,
                if (ok) R.string.subtitle_saved else R.string.subtitle_no_captions,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun dismissQualitySheet() {
        qualitySheetDialog?.dismiss()
        qualitySheetDialog = null
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repository.state.collect { state ->
                when (state) {
                    is VideoState.Idle -> {
                        // The state flow starts at Idle, so this fires
                        // once at launch — but loadHomeFeed may already
                        // be showing the loading bar by then. Never hide
                        // it mid-load (v1.6.0 feed fix).
                        if (!feedLoading) loadingBar.visibility = View.GONE
                    }
                    is VideoState.Loading -> {
                        loadingBar.visibility = View.VISIBLE
                        searchRetryButton.visibility = View.GONE
                        statusText.text = getString(R.string.status_loading)
                        updateEmptyWatermark()
                    }
                    is VideoState.Results -> {
                        loadingBar.visibility = View.GONE
                        searchRetryButton.visibility = View.GONE
                        feedLoadMoreExhausted = false
                        feedGeneration++
                        resultsAdapter.submit(dedupeVideos(state.items))
                        statusText.text = if (state.items.isEmpty()) {
                            getString(R.string.status_no_results)
                        } else {
                            getString(R.string.status_results_count, state.items.size)
                        }
                        updateEmptyWatermark()
                        // A search replaces the home feed.
                        showingHomeFeed = false
                    }
                    is VideoState.Ready -> {
                        loadingBar.visibility = View.GONE
                        currentStreams = state.streams
                        currentIsLocalFile = false
                        videoTitle.text = state.streams.title
                        videoMeta.text = listOf(
                            SearchResultsAdapter.formatViewCount(state.streams.viewCount),
                            SearchResultsAdapter.formatUploadAge(state.streams.uploadAge)
                        ).filter { it.isNotBlank() }.joinToString(" • ")
                        updatePlayerChrome(state.streams)
                        statusText.text = ""
                        hideSuggestions()
                        // First video: reveal the player (GONE on the
                        // landing page). Below it only title + meta
                        // show (v1.12.0) — download opens the quality
                        // sheet from the player's download arrow.
                        playerView.visibility = View.VISIBLE
                        // Player state (v1.11.0, P0-1): hide the feed, show the player
                        // section; the bottom nav stays visible outside it.
                        feedSection.visibility = View.GONE
                        playerSection.visibility = View.VISIBLE
                        playBestStream(state.streams)
                        // Related videos (v1.13.3): already resolved with
                        // the streams — submit them under the player;
                        // hidden when the video has none.
                        relatedLoadMoreJob?.cancel()
                        relatedLoadMoreExhausted = false
                        relatedMorePage = 0
                        relatedAdapter.submit(
                            dedupeVideos(state.streams.relatedItems)
                                .filter {
                                    videoIdOf(it.url) !=
                                        videoIdOf(state.streams.pageUrl)
                                }
                        )
                        showRelatedSectionIfAny()
                        // New video: scroll back to title (v1.15.22).
                        (playerScrollContent as? androidx.core.widget.NestedScrollView)
                            ?.scrollTo(0, 0)
                        // Resume (v1.13.0, §4): a saved position past
                        // 10 s (and not near the end) seeks there with
                        // a toast — automatic, no prompt, TV-friendly.
                        // seekTo before the player is ready is queued
                        // by ExoPlayer and applied on prepare.
                        // A pending seek (rotation restore / retry,
                        // v1.13.3) wins over the history position.
                        val pendingSeek = pendingSeekMs
                        pendingSeekMs = null
                        if (pendingSeek != null && pendingSeek > 0) {
                            playerManager.player.seekTo(pendingSeek)
                        } else {
                            val saved = watchHistory.find(state.streams.pageUrl)
                            if (saved != null &&
                                saved.positionSeconds >= WatchHistory.MIN_RESUME_POSITION_SECONDS &&
                                (state.streams.durationSeconds <= 0 ||
                                    saved.positionSeconds <
                                    state.streams.durationSeconds - WatchHistory.END_MARGIN_SECONDS)
                            ) {
                                playerManager.player.seekTo(saved.positionSeconds * 1000)
                                Toast.makeText(
                                    this@MainActivity,
                                    getString(
                                        R.string.history_resumed,
                                        formatDuration(saved.positionSeconds)
                                    ),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        // A restored video that was fullscreen goes back
                        // to fullscreen (v1.13.3).
                        if (pendingRestoreFullscreen) {
                            pendingRestoreFullscreen = false
                            setFullscreen(true)
                        }
                        startHistorySaving()
                    }
                    is VideoState.Error -> {
                        loadingBar.visibility = View.GONE
                        // A failed search must not leave skeleton cards
                        // on screen (v1.13.2, Issue 1). The previous
                        // list is NOT cleared — only skeletons are.
                        resultsAdapter.hideSkeletons()
                        // A failed video load (the player section is up)
                        // shows the error overlay with Retry over the
                        // poster; a failed search keeps the old status
                        // line (v1.13.3).
                        if (playerSection.visibility == View.VISIBLE) {
                            // (v1.13.12) The resolve failure's class
                            // (e.g. "ExtractionException: ...") rides
                            // as the detail line, the way the player
                            // error detail shows the ExoPlayer code.
                            // (v1.14.3 Stage IV, item 50) A non-network
                            // resolve failure is an extractor failure,
                            // not a connection failure — say so.
                            showPlayerError(
                                resolveErrorHeadline(state.message),
                                state.message
                            )
                        } else {
                            // (v1.15.4, P1-7) A failed search must not
                            // leave the stale home-feed list on screen
                            // under the error — clear it so the error
                            // reads as an error, not as loaded results.
                            resultsAdapter.submit(emptyList())
                            showingHomeFeed = false
                            // (v1.15.2, P0-2) Show the real failure
                            // under the generic line, the way the
                            // player error shows its detail — the next
                            // screenshot then names the exception
                            // instead of only "Something went wrong".
                            // (v1.15.2, P0-3) Offer a visible Retry
                            // that re-runs the last query.
                            statusText.text =
                                "${getString(R.string.status_error)}\n${state.message}"
                            searchRetryButton.visibility = View.VISIBLE
                        }
                        updateEmptyWatermark()
                    }
                }
            }
        }
        lifecycleScope.launch {
            downloader.state.collect { state ->
                when (state) {
                    is DownloadState.Idle -> Unit
                    is DownloadState.Running -> {
                        // The feed's status line only: in player state
                        // the feed is hidden, so a "Downloading…" toast
                        // at download start (see downloadStreams) is the
                        // visible progress signal there.
                        statusText.text =
                            "${getString(R.string.status_downloading)} ${state.percent}%"
                    }
                    is DownloadState.Done -> {
                        val text = "${getString(R.string.status_download_done)} ${state.fileName} (${state.actualQuality})"
                        statusText.text = text
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                        // Local download index (v1.13.0, §2): My Files
                        // needs the source page + title to offer Play.
                        if (pendingDownloadPageUrl.isNotEmpty()) {
                            DownloadIndex(this@MainActivity).record(
                                pageUrl = pendingDownloadPageUrl,
                                title = pendingDownloadTitle,
                                fileName = state.fileName,
                                isAudio = pendingDownloadIsAudio
                            )
                        }
                    }
                    is DownloadState.Failed -> {
                        val reason = state.reason.trim()
                            .removePrefix("Download failed")
                            .trim().trimStart('.', ':', '-').trim()
                        val text = if (reason.isEmpty()) {
                            getString(R.string.status_download_failed) +
                                " Dobara try karein."
                        } else {
                            "${getString(R.string.status_download_failed)} $reason"
                        }
                        statusText.text = text
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun doSearch() {
        setTopSectionHidden(false)
        val input = searchInput.text.toString().trim()
        if (input.isEmpty()) return
        hideSuggestions()
        val watchUrl = normalizeToWatchUrl(input)
        lifecycleScope.launch {
            if (watchUrl != null) {
                // A pasted link has no card thumbnail for history.
                currentThumbnailUrl = ""
                repository.loadStream(watchUrl)
            } else if (isPlaylistUrl(input)) {
                // §5: a playlist link asks before queueing anything.
                offerPlaylistDownload(input)
            } else {
                // Search mode (v1.13.4): hide the chips and shortcuts
                // so the results get the full screen; the search row
                // stays pinned and the query stays editable.
                searchMode = true
                setSearchChromeHidden(true)
                repository.search(input)
                // (v1.15.4, P1-8) Save to history only when the search
                // succeeded — a failed term must not poison Recent
                // searches (and the personalised feed that replays it
                // on every launch). search() has set the state to
                // Results or Error by the time it returns.
                if (repository.state.value is VideoState.Results) {
                    searchHistory.save(input)
                }
            }
        }
    }

    /** A youtube.com/playlist?list=... link. A watch URL carrying
     *  list= still plays the single video — only a bare /playlist
     *  link queues (§5). */
    private fun isPlaylistUrl(input: String): Boolean {
        return input.contains("youtube.com/playlist") && input.contains("list=")
    }

    /** Playlist download (§5; batch in v1.13.7): fetches the FULL
     *  playlist (all pages, up to the batch cap), then asks once —
     *  one quality for the whole batch — before queueing anything.
     *  The quality list is the same list the single-download sheet
     *  offers, in the same order; per-video availability is decided
     *  at download time by the worker (the same quality rules as a
     *  single download), so a video that cannot produce the picked
     *  quality fails with its reason and the batch goes on. */
    private fun offerPlaylistDownload(playlistUrl: String) {
        lifecycleScope.launch {
            statusText.text = getString(R.string.status_loading)
            val result = repository.getPlaylistItems(playlistUrl)
            statusText.text = ""
            val items = result?.items
            if (items.isNullOrEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    R.string.playlist_empty,
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            // One quality for the whole batch: the same qualities
            // the single-download sheet offers, best first.
            val qualities = listOf(
                DownloadQuality.DASH_1440,
                DownloadQuality.DASH_1080,
                DownloadQuality.BEST,
                DownloadQuality.P1080,
                DownloadQuality.P720,
                DownloadQuality.P480,
                DownloadQuality.P360,
                DownloadQuality.P144,
                DownloadQuality.AUDIO
            )
            val labels = arrayOf(
                "1440p · MP4",
                "1080p · MP4",
                getString(R.string.settings_quality_best),
                "1080p",
                "720p",
                "480p",
                "360p",
                "144p",
                getString(R.string.quality_audio)
            )
            val defaultQuality = settings.lastUsedQuality ?: settings.defaultQuality
            var pickedIndex = qualities.indexOf(defaultQuality).takeIf { it >= 0 } ?: 2
            val message = buildString {
                append(getString(R.string.playlist_download_message, items.size))
                if (result?.hasMore == true) {
                    append("\n")
                    append(
                        getString(
                            R.string.playlist_batch_capped,
                            DownloadQueue.MAX_ITEMS
                        )
                    )
                }
                append("\n")
                append(getString(R.string.playlist_batch_quality_note))
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.playlist_download_title)
                .setMessage(message)
                .setSingleChoiceItems(labels, pickedIndex) { _, which ->
                    pickedIndex = which
                }
                .setPositiveButton(R.string.playlist_download_title) { _, _ ->
                    val quality = qualities[pickedIndex]
                    // Format memory (§7): the same rule as the
                    // single-download sheet — AUDIO is never recorded.
                    settings.lastUsedQuality = quality
                    enqueuePlaylist(items, quality)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * (v1.15.29) Single sheet download via the queue: the worker
     * resolves fresh streams for the queued quality (exact audio
     * itag and the sheet rename/subfolder ride the row), and My
     * Files shows the active row with progress + speed. Downloads
     * are sequential now — one at a time, like the playlist queue.
     */
    private fun enqueueSingleDownload(
        streams: StreamSet,
        option: QualityOption,
        rename: String,
        subfolder: String
    ) {
        if (!hasLegacyStoragePermission()) {
            requestLegacyStoragePermission()
            val text = getString(R.string.status_error)
            statusText.text = text
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        settings.lastUsedQuality = option.quality
        val queue = DownloadQueue(this)
        val id = WatchHistory.extractVideoId(streams.pageUrl)
            .ifBlank { streams.pageUrl }
        val existing = queue.load().firstOrNull {
            it.id == id && it.status != QueueStatus.DONE
        }
        if (existing != null) {
            Toast.makeText(this, R.string.queue_already, Toast.LENGTH_SHORT).show()
            return
        }
        val item = QueueItem(
            id = id,
            pageUrl = streams.pageUrl,
            title = streams.title,
            quality = option.quality,
            fileName = QualitySelector.safeFileName(streams.title),
            subfolder = subfolder,
            status = QueueStatus.QUEUED,
            bytesDownloaded = 0,
            totalBytes = option.estimatedSizeBytes.takeIf { it > 0 } ?: -1,
            error = null,
            fileNameOverride = rename.trim(),
            audioItag = option.audioStream?.itag ?: -1
        )
        if (!queue.enqueue(item)) {
            Toast.makeText(this, R.string.queue_full, Toast.LENGTH_SHORT).show()
            return
        }
        DownloadNotifications.requestPermissionIfNeeded(this)
        DownloadWorker.enqueueDrainWork(this, settings.wifiOnlyDownloads)
        val wifiWait = settings.wifiOnlyDownloads &&
            settings.currentNetworkType() != NetworkType.WIFI
        Toast.makeText(
            this,
            if (wifiWait) R.string.queue_wifi_wait else R.string.status_downloading,
            Toast.LENGTH_SHORT
        ).show()
        refreshDownloadsBadge()
    }

    /** Enqueues a playlist batch (v1.13.7): every video gets the
     *  same quality and the same batch id, so the queue dialog can
     *  summarise the batch (downloaded / failed / remaining).
     *  Videos already in the queue are skipped, never duplicated;
     *  the toast says how many were queued and how many skipped.
     *  One failed video never kills the batch — the drain worker
     *  marks it FAILED and moves on to the next item. */
    private fun enqueuePlaylist(items: List<VideoItem>, quality: DownloadQuality) {
        val queue = DownloadQueue(this)
        val batchId = UUID.randomUUID().toString()
        // Queue-total free-space check (§5): the planning estimate
        // (duration × a conservative bitrate for the queued quality)
        // must fit the free space, or nothing is enqueued.
        val estimatedTotal = estimateQueueTotalBytes(items, quality)
        if (estimatedTotal > 0 && estimatedTotal > freeSpaceBytes()) {
            Toast.makeText(
                this,
                R.string.queue_not_enough_space,
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val workManager = WorkManager.getInstance(this)
        var enqueued = 0
        var skipped = 0
        for (item in items) {
            val id = WatchHistory.extractVideoId(item.url).ifBlank { item.url }
            val queueItem = QueueItem(
                id = id,
                pageUrl = item.url,
                title = item.title,
                quality = quality,
                fileName = QualitySelector.safeFileName(item.title),
                subfolder = settings.downloadSubfolder,
                status = QueueStatus.QUEUED,
                bytesDownloaded = 0,
                totalBytes = -1,
                error = null,
                batchId = batchId
            )
            if (!queue.enqueue(queueItem)) {
                skipped++
                continue
            }
            enqueued++
        }
        if (enqueued > 0) {
            // One drain worker for the whole queue (KEEP: a running
            // drain is left alone). WiFi-only is its constraint.
            DownloadNotifications.requestPermissionIfNeeded(this)
            DownloadWorker.enqueueDrainWork(this, settings.wifiOnlyDownloads)
        }
        if (enqueued > 0 || skipped > 0) {
            val text = if (skipped > 0) {
                getString(R.string.playlist_batch_queued_skipped, enqueued, skipped)
            } else {
                getString(R.string.playlist_batch_queued, enqueued)
            }
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
    }

    /** Planning estimate for the queue-total free-space check (§5):
     *  duration × a conservative bitrate for the queued quality.
     *  A gate only — real sizes come from the streams at download
     *  time, and are never shown to the user as exact. */
    private fun estimateQueueTotalBytes(
        items: List<VideoItem>,
        quality: DownloadQuality
    ): Long {
        val bitrateBps = when (quality) {
            DownloadQuality.AUDIO -> 128_000L
            DownloadQuality.P144 -> 300_000L
            DownloadQuality.P360 -> 700_000L
            DownloadQuality.P480 -> 1_100_000L
            DownloadQuality.P720, DownloadQuality.BEST -> 2_500_000L
            DownloadQuality.P1080 -> 4_000_000L
            // DASH pairs: video + audio combined, conservative.
            DownloadQuality.DASH_144 -> 300_000L
            DownloadQuality.DASH_240 -> 500_000L
            DownloadQuality.DASH_360 -> 700_000L
            DownloadQuality.DASH_480 -> 1_100_000L
            DownloadQuality.DASH_720 -> 2_500_000L
            DownloadQuality.DASH_1080 -> 6_000_000L
            DownloadQuality.DASH_1440 -> 12_000_000L
            DownloadQuality.DASH_2160 -> 24_000_000L
            // (v1.13.10) WebM DASH pairs, same bitrates as the MP4
            // pairs at the same height; 2160p VP9 runs ~24 Mbps.
            DownloadQuality.DASH_WEBM_144 -> 300_000L
            DownloadQuality.DASH_WEBM_240 -> 500_000L
            DownloadQuality.DASH_WEBM_360 -> 700_000L
            DownloadQuality.DASH_WEBM_480 -> 1_100_000L
            DownloadQuality.DASH_WEBM_720 -> 2_500_000L
            DownloadQuality.DASH_WEBM_1080 -> 6_000_000L
            DownloadQuality.DASH_WEBM_1440 -> 12_000_000L
            DownloadQuality.DASH_WEBM_2160 -> 24_000_000L
        }
        var total = 0L
        for (item in items) {
            if (item.durationSeconds > 0) {
                total += item.durationSeconds * bitrateBps / 8
            }
        }
        return total
    }

    /**
     * Refresh what shows under the search bar, for the text that is there
     * right now. Field focused and empty: the user's own recent searches.
     * Typing: matching recent searches first, then YouTube's recommended
     * keywords for what was typed (debounced, one request per pause).
     */
    private fun refreshSuggestions() {
        val text = searchInput.text.toString().trim()
        suggestionJob?.cancel()
        if (text.isEmpty()) {
            showSuggestions(
                items = searchHistory.load(),
                header = getString(R.string.recent_searches_header),
                showClear = true
            )
            return
        }
        if (normalizeToWatchUrl(text) != null) {
            // A link or video id gets no keyword suggestions.
            hideSuggestions()
            return
        }
        suggestionJob = lifecycleScope.launch {
            delay(SUGGESTION_DEBOUNCE_MS)
            val query = searchInput.text.toString().trim()
            if (query.isEmpty() || query != text) return@launch
            val remote = repository.suggestions(query)
            val history = searchHistory.load()
                .filter { it.startsWith(query, ignoreCase = true) }
            val merged = (history + remote.filter { suggestion ->
                history.none { it.equals(suggestion, ignoreCase = true) }
            }).take(MAX_SUGGESTIONS)
            showSuggestions(
                items = merged,
                header = getString(R.string.suggestions_header),
                showClear = false
            )
        }
    }

    private fun showSuggestions(items: List<String>, header: String, showClear: Boolean) {
        if (items.isEmpty()) {
            hideSuggestions()
            return
        }
        suggestionsHeader.text = header
        clearHistory.visibility = if (showClear) View.VISIBLE else View.GONE
        suggestionsHeaderRow.visibility = View.VISIBLE
        suggestionsAdapter.submit(items)
        suggestionsList.visibility = View.VISIBLE
    }

    private fun hideSuggestions() {
        suggestionJob?.cancel()
        suggestionsHeaderRow.visibility = View.GONE
        suggestionsList.visibility = View.GONE
    }

    /** A suggestion (or recent search) was tapped: run that search. */
    private fun pickSuggestion(keyword: String) {
        suppressSuggestionRefresh = true
        searchInput.setText(keyword)
        searchInput.setSelection(keyword.length)
        suppressSuggestionRefresh = false
        hideSuggestions()
        doSearch()
    }

    // ---- Voice search (mic button in the search bar) ----

    /**
     * Mic tap: if already listening, tapping again stops. Otherwise the
     * mic permission is requested first (API 23+ only, and only on tap —
     * never at app start); once granted, listening starts.
     */
    private fun onVoiceButtonClicked() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        if (listening) {
            speechRecognizer?.stopListening()
            return
        }
        if (Build.VERSION.SDK_INT >= 23 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                VOICE_REQUEST
            )
            return
        }
        startListening()
    }

    /**
     * Listens with the system speech recognizer, in the device default
     * language (never hardcoded). The transcript goes into the search
     * field and runs the normal search, so history saving, suggestions
     * and the link/id path all behave exactly like typed text.
     */
    private fun startListening() {
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) {
            null
        } ?: run {
            statusText.text = getString(R.string.status_error)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusText.text = getString(R.string.status_listening)
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onError(error: Int) {
                // onPause cancels the recognizer and clears `listening`
                // first: that late error is not a real failure, ignore it.
                if (!listening) return
                listening = false
                speechRecognizer?.destroy()
                speechRecognizer = null
                statusText.text = getString(R.string.status_error)
            }

            override fun onResults(results: Bundle?) {
                if (!listening) return
                listening = false
                speechRecognizer?.destroy()
                speechRecognizer = null
                val heard = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (heard.isEmpty()) {
                    statusText.text = getString(R.string.status_error)
                    return
                }
                suppressSuggestionRefresh = true
                searchInput.setText(heard)
                searchInput.setSelection(heard.length)
                suppressSuggestionRefresh = false
                doSearch()
            }
        })
        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            recognizer.destroy()
            statusText.text = getString(R.string.status_error)
            return
        }
        speechRecognizer = recognizer
        listening = true
        statusText.text = getString(R.string.status_listening)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == VOICE_REQUEST) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                startListening()
            } else {
                // Clear rationale: voice search cannot work without the mic.
                statusText.text = getString(R.string.status_voice_permission_denied)
            }
        }
        // NOTE: the legacy storage request has no result handling here by
        // design — it was fire-and-forget before this change and stays so.
    }

    /** Single tap on the video (v1.9.0): toggles play/pause. No-op when
     *  nothing is loaded yet. Returns the new intended state (true =
     *  playing) so the remote handler can focus the right button. */
    private fun togglePlayPause(): Boolean {
        val player = playerManager.player
        val willPlay = !player.isPlaying
        if (willPlay) player.play() else player.pause()
        return willPlay
    }

    /** Double-tap seek (v1.9.0): +/-10s, clamped at 0 (ExoPlayer clamps
     *  the far end itself). Shows the matching feedback pill. */
    private fun seekBy(deltaMs: Long, label: TextView) {
        val player = playerManager.player
        // (v1.15.19) Repeated double-taps accumulate (+10, +20, +30…)
        // like YouTube instead of restarting at 10 every time.
        val now = android.os.SystemClock.uptimeMillis()
        seekAccumMs = if (now - seekAccumAtMs < 900 &&
            (seekAccumMs > 0) == (deltaMs > 0)
        ) seekAccumMs + deltaMs else deltaMs
        seekAccumAtMs = now
        val dur = player.duration
        var target = (player.currentPosition + deltaMs).coerceAtLeast(0)
        if (dur > 0) target = target.coerceAtMost(dur)
        player.seekTo(target)
        label.text = if (seekAccumMs > 0) "+${seekAccumMs / 1000}s"
            else "${seekAccumMs / 1000}s"
        showSeekFeedback(label)
    }

    private fun updateCenterPlayPauseButton(isPlaying: Boolean) {
        if (::centerPlayPauseButton.isInitialized) {
            centerPlayPauseButton.setImageResource(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
        }
    }

    /** Flashes one seek pill for ~700ms; a repeat double-tap restarts
     *  the timer instead of stacking hides. */
    private fun showSeekFeedback(label: TextView) {
        playerView.removeCallbacks(hideSeekFeedbackRunnable)
        seekBackLabel.visibility = View.GONE
        seekForwardLabel.visibility = View.GONE
        label.visibility = View.VISIBLE
        playerView.postDelayed(hideSeekFeedbackRunnable, 700)
    }

    /** Flashes the centre play/pause icon for ~700ms after a tap toggle
     *  (v1.12.0): the pause icon when playback just started, the play
     *  icon when it just paused. Shares the seek pills' hide timer, so
     *  a seek pill and the icon never stack. Remote toggles do NOT show
     *  it — the remote path focuses the bottom-bar button instead. */
    private fun showCenterPlayPauseIcon(willPlay: Boolean) {
        centerPlayPauseIcon.setImageResource(
            if (willPlay) R.drawable.ic_pause else R.drawable.ic_play
        )
        centerPlayPauseIcon.visibility = View.VISIBLE
        playerView.removeCallbacks(hideSeekFeedbackRunnable)
        playerView.postDelayed(hideSeekFeedbackRunnable, 700)
    }

    /** Shares the playing video's title + watch link (v1.9.0). */
    private fun shareCurrentVideo() {
        val streams = currentStreams ?: return
        val text = "${streams.title}\n${streams.pageUrl}"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_video)))
    }

    /** (v1.15.10) Copy the persisted playback diagnostics and open
     *  the share sheet — same text as the Settings button. When
     *  nothing was ever recorded, say so instead of opening an
     *  empty share sheet. */
    private fun sharePlaybackDiagnostics() {
        if (!PlaybackDiagnostics.copyAndShare(this)) {
            Toast.makeText(this, R.string.diagnostics_none, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * The one download path, shared by the quality sheet (player arrow,
     * card download icon, row ⋮ menu): legacy-storage permission first,
     * then the Settings gate (v1.5.0) — WiFi-only and the size limit for
     * the current network — and only then the Gallery download. The
     * quality is passed in explicitly by the sheet row the user picked
     * — no spinner is read. Completion/failure reach the user as toasts
     * (the player screen has no status line anymore, v1.12.0); a blocked
     * download reports itself the same way.
     *
     * The size used by the gate is an ESTIMATE (bitrate × duration —
     * the extractor reports no content length in v0.26.5, see
     * QualitySelector). An unknown size never blocks: the download goes
     * through, exactly as the spec requires.
     */
    private fun downloadStreams(
        streams: StreamSet,
        quality: DownloadQuality,
        audioStream: AudioStream? = null,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null
    ) {
        if (!hasLegacyStoragePermission()) {
            requestLegacyStoragePermission()
            val text = getString(R.string.status_error)
            statusText.text = text
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        // Format memory (v1.13.0, §7): remember the quality the user
        // actually picked, so the next sheet pre-checks it (SnapTube's
        // one-tap repeat). AUDIO is never recorded (AppSettings guards
        // it); the Settings default itself is never rewritten.
        settings.lastUsedQuality = quality
        // Remember what is downloading so the Done observer can record
        // it in the local download index (v1.13.0, §2: My Files Play).
        pendingDownloadTitle = streams.title
        pendingDownloadPageUrl = streams.pageUrl
        pendingDownloadIsAudio = quality == DownloadQuality.AUDIO
        lifecycleScope.launch {
            if (quality == DownloadQuality.AUDIO) {
                val audio = audioStream ?: QualitySelector.selectAudio(streams.audioStreams)
                val audioUrl = audio?.url
                if (audioUrl == null) {
                    // (Phase 2) SABR-only audio: segments via the
                    // SABR session instead of failing.
                    val sabrAudio = audio?.takeIf {
                        it.deliveryMethod == DeliveryMethod.SABR
                    } ?: QualitySelector.selectSabrAudio(streams.audioStreams)
                    if (sabrAudio == null) {
                        val text = getString(R.string.status_download_failed)
                        statusText.text = text
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    if (!checkDownloadGate(
                            QualitySelector.estimateAudioSizeBytes(
                                sabrAudio, streams.durationSeconds
                            )
                        )
                    ) {
                        return@launch
                    }
                    Toast.makeText(
                        this@MainActivity, R.string.status_downloading,
                        Toast.LENGTH_SHORT
                    ).show()
                    downloader.downloadSabrAudio(
                        streams = streams,
                        audioItag = sabrAudio.itag,
                        extension = QualitySelector.audioExtension(sabrAudio),
                        fileNameOverride = fileNameOverride,
                        subfolderOverride = subfolderOverride,
                        estimatedBytes = QualitySelector.estimateAudioSizeBytes(
                            sabrAudio, streams.durationSeconds
                        ),
                        refreshStreams = { attempt ->
                            repository.resolveStreamFresh(streams.pageUrl, attempt)
                        }
                    )
                    return@launch
                }
                if (!checkDownloadGate(
                        QualitySelector.estimateAudioSizeBytes(audio, streams.durationSeconds)
                    )
                ) {
                    return@launch
                }
                Toast.makeText(this@MainActivity, R.string.status_downloading, Toast.LENGTH_SHORT).show()
                downloader.downloadAudio(
                    title = streams.title,
                    streamUrl = audioUrl,
                    extension = QualitySelector.audioExtension(audio),
                    fileNameOverride = fileNameOverride,
                    subfolderOverride = subfolderOverride,
                    refreshUrl = { attempt ->
                        repository.resolveStreamFresh(streams.pageUrl, attempt)
                            ?.audioStreams
                            ?.firstOrNull { it.itag == audio.itag }?.url
                            ?: repository.resolveStreamFresh(streams.pageUrl, attempt)
                                ?.let { QualitySelector.selectAudio(it.audioStreams)?.url }
                    }
                )
            } else {
                val selected = QualitySelector.selectVideo(streams.videoStreams, quality)
                val videoUrl = selected?.stream?.url
                if (videoUrl == null) {
                    val text = getString(R.string.status_download_failed)
                    statusText.text = text
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (!checkDownloadGate(
                        QualitySelector.estimateVideoSizeBytes(
                            selected.stream,
                            streams.durationSeconds
                        )
                    )
                ) {
                    return@launch
                }
                Toast.makeText(this@MainActivity, R.string.status_downloading, Toast.LENGTH_SHORT).show()
                downloader.downloadVideo(
                    title = streams.title,
                    streamUrl = videoUrl,
                    actualLabel = selected.actualLabel,
                    extension = QualitySelector.videoExtension(selected.stream),
                    fileNameOverride = fileNameOverride,
                    subfolderOverride = subfolderOverride,
                    refreshUrl = { attempt ->
                        repository.resolveStreamFresh(streams.pageUrl, attempt)
                            ?.let {
                                QualitySelector.selectVideo(it.videoStreams, quality)
                                    ?.stream?.url
                            }
                    }
                )
            }
        }
    }

    /** DASH download (v1.13.2): a 1080p/1440p MP4 — video-only +
     *  AAC audio, muxed into one file by DownloadEngine. Mirrors
     *  [downloadStreams]: same permission check, format memory,
     *  size gate (combined video + audio estimate), and Done
     *  recording (a video file, so pendingDownloadIsAudio stays
     *  false). */
    private fun downloadDashStreams(
        streams: StreamSet,
        quality: DownloadQuality,
        video: VideoStream,
        audio: AudioStream,
        fileNameOverride: String? = null,
        subfolderOverride: String? = null
    ) {
        if (!hasLegacyStoragePermission()) {
            requestLegacyStoragePermission()
            val text = getString(R.string.status_error)
            statusText.text = text
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        settings.lastUsedQuality = quality
        // Remember what is downloading so the Done observer can record
        // it in the local download index (v1.13.0, §2: My Files Play).
        pendingDownloadTitle = streams.title
        pendingDownloadPageUrl = streams.pageUrl
        pendingDownloadIsAudio = false
        // (v1.13.10) WebM DASH qualities download as .webm (VP9+Opus)
        // instead of .mp4 — the container follows the quality, so the
        // file extension never lies about what is inside.
        val isWebm = quality.name.startsWith("DASH_WEBM_")
        lifecycleScope.launch {
            val videoUrl = video.url
            val audioUrl = audio.url
            if (videoUrl.isNullOrBlank() || audioUrl.isNullOrBlank()) {
                // (Phase 2) SABR pair (no URLs): download segments
                // through the SABR session and mux, instead of
                // failing the tap.
                if (video.deliveryMethod != DeliveryMethod.SABR ||
                    audio.deliveryMethod != DeliveryMethod.SABR
                ) {
                    val text = getString(R.string.status_download_failed)
                    statusText.text = text
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (!checkDownloadGate(
                        QualitySelector.estimateDashSizeBytes(
                            video, audio, streams.durationSeconds
                        )
                    )
                ) {
                    return@launch
                }
                Toast.makeText(
                    this@MainActivity, R.string.status_downloading,
                    Toast.LENGTH_SHORT
                ).show()
                downloader.downloadSabrDashVideo(
                    streams = streams,
                    wantedHeight = quality.name
                        .substringAfterLast('_').toIntOrNull() ?: 1080,
                    webm = isWebm,
                    videoItag = video.itag,
                    audioItag = audio.itag,
                    actualLabel = video.resolution,
                    fileNameOverride = fileNameOverride,
                    subfolderOverride = subfolderOverride,
                    extension = if (isWebm) "webm" else "mp4",
                    mimeType = if (isWebm) "video/webm" else "video/mp4",
                    estimatedBytes = QualitySelector.estimateDashSizeBytes(
                        video, audio, streams.durationSeconds
                    ),
                    refreshStreams = { attempt ->
                        repository.resolveStreamFresh(streams.pageUrl, attempt)
                    }
                )
                return@launch
            }
            if (!checkDownloadGate(
                    QualitySelector.estimateDashSizeBytes(
                        video, audio, streams.durationSeconds
                    )
                )
            ) {
                return@launch
            }
            Toast.makeText(this@MainActivity, R.string.status_downloading, Toast.LENGTH_SHORT).show()
            downloader.downloadDashVideo(
                title = streams.title,
                videoUrl = videoUrl,
                audioUrl = audioUrl,
                actualLabel = video.resolution,
                fileNameOverride = fileNameOverride,
                subfolderOverride = subfolderOverride,
                extension = if (isWebm) "webm" else "mp4",
                mimeType = if (isWebm) "video/webm" else "video/mp4",
                outputFormat = if (isWebm) {
                    android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                } else {
                    android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                },
                refreshUrls = { attempt ->
                    val fresh = repository.resolveStreamFresh(
                        streams.pageUrl, attempt
                    ) ?: return@downloadDashVideo null
                    val height = quality.name.substringAfterLast('_')
                        .toIntOrNull() ?: 1080
                    val pair = if (isWebm) {
                        QualitySelector.selectDashWebm(
                            fresh.downloadableVideoStreams(),
                            fresh.audioStreams, height
                        )
                    } else {
                        QualitySelector.selectDash(
                            fresh.downloadableVideoStreams(),
                            fresh.audioStreams, height
                        )
                    }
                    val v = pair?.video?.url
                    val a = pair?.audio?.url
                    if (!v.isNullOrBlank() && !a.isNullOrBlank()) v to a else null
                }
            )
        }
    }

    /**
     * Runs the Settings download gate for an (estimated) file size.
     * Returns true when the download may proceed; on a block it writes
     * the reason to the status line AND a toast (the player screen has
     * no status line anymore, v1.12.0) and returns false.
     */
    private fun checkDownloadGate(sizeBytes: Long): Boolean {
        return when (val gate = settings.checkDownload(sizeBytes, settings.currentNetworkType())) {
            DownloadGate.Allowed -> true
            DownloadGate.BlockedWifiOnly -> {
                val text = getString(R.string.settings_download_blocked_wifi)
                statusText.text = text
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                false
            }
            is DownloadGate.BlockedSizeLimit -> {
                val text = getString(
                    R.string.settings_download_blocked_limit,
                    gate.limitBytes / (1024L * 1024L)
                )
                statusText.text = text
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                false
            }
        }
    }

    /**
     * Row ⋮ menu / card download icon -> Download: the list item has no
     * resolved streams yet, so resolve them first (one network call, no
     * playback and no state change — resolveStream never touches the
     * shared state flow), then open the quality sheet for them (v1.12.0).
     */
    private fun downloadRowVideo(item: VideoItem) {
        lifecycleScope.launch {
            statusText.text = getString(R.string.status_loading)
            val streams = repository.resolveStream(item.url)
            if (streams == null) {
                statusText.text = getString(R.string.status_error)
                return@launch
            }
            statusText.text = ""
            currentThumbnailUrl = item.thumbnailUrl
            showDownloadQualitySheet(streams)
        }
    }

    /** Row ⋮ menu (v1.15.21): Share + Play as Music. Download has
     *  its own card button, so it is not duplicated here. */
    private fun showRowMenu(item: VideoItem, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_SHARE_ID, 0, getString(R.string.share))
        popup.menu.add(0, MENU_PLAY_AS_MUSIC_ID, 1, getString(R.string.play_as_music))
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_SHARE_ID -> {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "${item.title}\n${item.url}")
                    }
                    startActivity(Intent.createChooser(intent, getString(R.string.share_video)))
                    true
                }
                MENU_PLAY_AS_MUSIC_ID -> {
                    playRowAsMusic(item)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /** What to hand ExoPlayer for a quality (v1.13.11): a single URL
     *  (progressive / DASH manifest / audio-only) or a video+audio
     *  pair played together via MergingMediaSource. A lone video-only
     *  URL is never a Merged value — it is silent video, so it only
     *  ever appears as a last-resort Single when no audio exists. */
    private sealed interface PlaybackSource {
        data class Single(val url: String) : PlaybackSource
        data class Merged(val video: VideoStream, val audio: AudioStream) : PlaybackSource
        /** (v1.14.0) SABR playback: the manifest carries everything
         *  playSabr() needs (video id, endpoint, ustreamer config,
         *  adaptation sets). [audioOnly] is the ⋮ menu "Audio only"
         *  on a SABR video — the video track type is disabled for it
         *  in playSource(). A SABR source has no URL; its identity
         *  is "sabr:<videoId>" in currentPlaybackUrl. */
        @OptIn(UnstableApi::class)
        data class Sabr(val manifest: SabrManifest, val audioOnly: Boolean = false) : PlaybackSource
    }

    /**
     * Playback source choice: best progressive stream first (audio included),
     * otherwise the DASH manifest (Media3 plays DASH natively with audio),
     * otherwise a video+audio pair merged by ExoPlayer (v1.13.11 —
     * never a lone video-only stream while an audio track exists),
     * otherwise the first video stream as a last resort.
     * Subtitles (§6b): the best caption for the device locale rides
     * along — playback never waits for subtitle resolution.
     *
     * v1.13.3: the choice lives in playbackSourceFor() (shared with
     * quality switching and the screen-off handover return); a video
     * with no playable source at all shows the error overlay with
     * Retry instead of silently returning to a black player; the
     * quality/subtitle state resets for the new video.
     */
    private fun playBestStream(streams: StreamSet) {
        // First video: build the player now (v1.13.2, Issue 1 — it is
        // no longer created in onCreate, so the first frame is fast).
        ensurePlayerManager()
        // A new video in the Activity means the background service
        // must stop — one player only (§1).
        stopService(Intent(this, PlaybackService::class.java))
        // New video starts at 1× speed (v1.11.0, P0-2): Media3 keeps the
        // speed across media items.
        resetPlaybackSpeed()
        currentQuality = PlaybackQuality.Auto
        currentSubtitle = pickSubtitleForPlayback(streams.subtitles)
        // Retry budget is per video (v1.13.11): reset only when the
        // video changes — a re-resolve of the same video keeps the
        // budget it already spent (see the fields above).
        if (streams.pageUrl != lastPlayedPageUrl) {
            playerAutoRetried = false
            playerTried360pFallback = false
            playerTriedAvcFallback = false
            playerTriedResolveOn403 = false
            playerTriedSabrRefresh = false
            playerTriedDirectClientFallback = false
            playerTriedSabrLowQuality = false
            // (v1.15.3, P1-5/P1-4) A new video clears the codec
            // exclusion and the first-play cap with it.
            playerTriedSabrCodecFallback = false
            // (v1.15.6) A new video clears the direct-parse SABR
            // retry with it.
            playerTriedSabrAfterDirectFail = false
            playerTriedSabrNoSubtitles = false
            // (v1.15.7) A new video clears the non-video re-resolve
            // with it.
            playerTriedResolveOnNonVideo = false
            // (v1.15.8) A new video clears the alternate-itag
            // attempt with it.
            playerTriedAltProgressiveItag = false
            // (v1.15.9) A new video clears the attempt trail with
            // it; a re-resolve of the same video keeps the trail,
            // so the overlay shows the whole ladder.
            playbackAttemptTrail.clear()
            sabrExcludedCodecs.clear()
            sabrInitialCapApplied = false
            // (v1.14.3 Stage IV, item 47) A new video is a fresh
            // playback attempt: no frame has rendered for it yet.
            playerRenderedFirstFrame = false
            // (v1.14.0) A SABR low-quality pin (or a DASH pin) from
            // the previous video must not cap the next one.
            clearTrackSizeConstraints()
        }
        lastPlayedPageUrl = streams.pageUrl
        // (v1.15.10) Diagnostics: the new video owns the persisted
        // snapshot — title + id up front, so a later error names
        // the video even if no segment was ever recorded.
        PlaybackDiagnostics.recordVideo(
            WatchHistory.extractVideoId(streams.pageUrl).ifBlank { null },
            streams.title
        )
        hidePlayerError()
        hideEndScreen()
        // (v1.15.3, P1-6) A fresh source attempt clears the previous
        // SABR failure reason; sabrSourceFor sets it when it fails.
        sabrSourceFailureReason = null
        // (v1.15.7) Same for the direct-parse SABR miss reason.
        lastDirectSabrMissReason = null
        // (v1.15.5) A fresh source attempt clears the direct
        // video-only fallback marker; directVideoOnlyFallback sets
        // it when it builds a pair.
        directVideoOnlyFallbackUsed = false
        val source = playbackSourceFor(PlaybackQuality.Auto, streams)
        if (source == null) {
            // (v1.13.13) Show the stream counts so a phone test proves
            // whether the extractor returned anything at all.
            // (Phase 1) Append "sabr" when SABR streams are present.
            // (v1.15.3, P1-6) Append the SABR failure reason when
            // there is one, so the overlay names the cause instead of
            // only the counts.
            // (v1.15.5) When the set carried direct video-only
            // streams but no pair could be built (no direct audio, or
            // no height in range), say so — otherwise the overlay
            // shows video=0 with no hint that video existed in
            // another list.
            val directVideoOnlyCount = streams.streamInfo?.videoOnlyStreams
                ?.count { it.deliveryMethod != DeliveryMethod.SABR && !it.url.isNullOrBlank() } ?: 0
            val directVideoOnlyNote =
                if (directVideoOnlyCount > 0) " · direct video-only=$directVideoOnlyCount (no pair)" else ""
            showPlayerError(
                getString(R.string.player_error_playback),
                getString(R.string.player_error_detail_no_stream) +
                    " (video=${streams.videoStreams.size} audio=${streams.audioStreams.size}${if (streams.sabrVideoCount + streams.sabrAudioCount > 0) " sabr" else ""})" +
                    (sabrSourceFailureReason?.let { " · $it" } ?: "") +
                    directVideoOnlyNote
            )
            return
        }
        // (v1.15.9) Trail the set this attempt plays from: the
        // direct/SABR counts name the fork's resolve branch — a
        // re-resolve that flips direct->SABR (or back) shows here.
        val directVideoCount =
            streams.videoStreams.count { it.deliveryMethod != DeliveryMethod.SABR }
        trail("set:D$directVideoCount/S${streams.sabrVideoCount}+${streams.sabrAudioCount}")
        // (v1.15.3, P1-4) Auto + SABR starts capped at 720p: Media3's
        // bandwidth meter measures in-memory segment copies, so Auto
        // can jump straight to 4K on a slow box and delay the first
        // frame. The cap is max-only (lower renditions stay
        // selectable) and is lifted on the first rendered frame. A
        // stale pin from a previous retry is overwritten by the cap,
        // so it cannot survive into this video either.
        if (source is PlaybackSource.Sabr) {
            capTrackSize(720)
            sabrInitialCapApplied = true
        }
        // (v1.14.3 Stage II, item 27) SABR-only set whose resolve-time
        // token was missing: say so honestly instead of attempting a
        // SABR session that cannot authenticate and failing with a
        // generic playback error. No new string resource exists in
        // this working copy (no res/ here) — Stage IV item 50 owns
        // the error headlines and should move this detail into res/.
        if (source is PlaybackSource.Sabr && streams.sabrTokenMissing) {
            Log.w("MainActivity", "playBestStream: SABR-only set with missing poToken for ${streams.pageUrl} — showing token-unavailable error")
            showPlayerError(
                getString(R.string.player_error_playback),
                "Token unavailable — YouTube did not provide a playback token for this video. Try again in a moment."
            )
            return
        }
        playSource(source, listOfNotNull(currentSubtitle))
        applyQualityTrackConstraints(PlaybackQuality.Auto)
    }

    /** Hands [source] to ExoPlayer (v1.13.11) and remembers the URL
     *  for the fallback checks: a Single URL as-is, a Merged pair's
     *  video URL. (v1.13.12) A blank Single URL is never handed to
     *  ExoPlayer — it used to arrive here as the extractor's empty
     *  dashMpdUrl ("Malformed URL", code 1004) and is now mapped to
     *  null in the repository, but this guard keeps a blank URL from
     *  ever reaching the player again. (v1.14.0) A Sabr source has no
     *  URL: currentPlaybackUrl is the "sabr:<videoId>" identity so
     *  the fallback comparisons stay well-defined, and
     *  currentPlaybackSource records the source itself for the
     *  SABR-aware error branch. */
    @OptIn(UnstableApi::class)
    private fun playSource(
        source: PlaybackSource,
        subtitles: List<MediaItem.SubtitleConfiguration>,
        positionMs: Long = 0,
        playWhenReady: Boolean = true
    ) {
        if (source is PlaybackSource.Single && source.url.isBlank()) {
            showPlayerError(
                getString(R.string.player_error_playback),
                getString(R.string.player_error_detail_no_stream) + " (blank url)"
            )
            return
        }
        // (v1.14.3 Stage V, item 59) The hidden SABR debug line
        // belongs to a SABR source: a direct source must not show
        // the previous video's stale SABR facts.
        if (source !is PlaybackSource.Sabr && sabrDebugVisible) {
            sabrDebugVisible = false
            sabrDebugText?.visibility = View.GONE
        }
        // (v1.15.6) A fresh source attempt clears the direct probe,
        // so a later error can never show a previous attempt's
        // bytes; the stall watchdog restarts with it.
        PlayerManager.resetDirectProbe()
        // (v1.15.9) Same for the SABR probe: a fresh source attempt
        // owns fresh segment facts. (The probe is NOT reset by a
        // client init — that is what emptied the v1.15.8 overlay.)
        SabrProbe.reset()
        // (v1.15.7) Name the direct branch for the probe: on Auto a
        // Single is the progressive branch (the MPD branch is dead
        // — the fork returns "" — and first-video is unreachable
        // once a progressive stream exists), a Merged is the merged
        // pair or the v1.15.5 direct-video-only fallback. Captured
        // to a local val: currentQuality is a mutable property, so
        // an `is` check on it does not smart-cast (see the explicit
        // cast at the Dash pin below).
        val quality = currentQuality
        val branch = when {
            source is PlaybackSource.Sabr -> "sabr"
            source is PlaybackSource.Merged && directVideoOnlyFallbackUsed -> "direct-video-only"
            source is PlaybackSource.Merged -> "merged"
            quality is PlaybackQuality.Dash -> "dash-mpd"
            quality is PlaybackQuality.Progressive -> "progressive-${quality.height}"
            quality == PlaybackQuality.AudioOnly -> "audio"
            else -> "auto/progressive"
        }
        PlayerManager.recordDirectBranch(branch)
        // (v1.15.9) Trail the source that was actually played.
        trail("play:$branch")
        // (v1.15.10) Diagnostics: the branch that played, persisted
        // with the attempt.
        PlaybackDiagnostics.recordBranch(branch)
        // (v1.15.11) Diagnostics: how many subtitle sources were
        // merged into this attempt. Every caller passes
        // listOfNotNull(currentSubtitle), so this is 0 when
        // subtitles are off and 1 when one is merged — it decides
        // whether a subtitle child source was even in play when
        // the attempt fails.
        PlaybackDiagnostics.recordSubtitleMerged(subtitles.size)
        stallWatchdogJob?.cancel()
        when (source) {
            is PlaybackSource.Single -> {
                playerManager.playUrl(source.url, subtitles, positionMs, playWhenReady)
                currentPlaybackUrl = source.url
                currentPlaybackSource = source
                setVideoTrackDisabled(false)
            }
            is PlaybackSource.Merged -> {
                playerManager.playMerged(
                    source.video, source.audio, subtitles, positionMs, playWhenReady
                )
                currentPlaybackUrl = source.video.url
                currentPlaybackSource = source
                setVideoTrackDisabled(false)
            }
            is PlaybackSource.Sabr -> {
                playerManager.playSabr(
                    source.manifest, subtitles, positionMs, playWhenReady,
                    audioOnly = source.audioOnly
                )
                currentPlaybackUrl = "sabr:${source.manifest.videoId}"
                // (v1.15.10) Diagnostics: the manifest's video id
                // (the title was recorded in playBestStream; a blank
                // title here must not overwrite it).
                PlaybackDiagnostics.recordVideo(source.manifest.videoId, null)
                currentPlaybackSource = source
                setVideoTrackDisabled(source.audioOnly)
                // (v1.14.3 Stage V, item 59) A fresh SABR source
                // refreshes the debug line if it is showing (the
                // text is a snapshot: refreshed here and on toggle,
                // not a live ticker).
                if (sabrDebugVisible) sabrDebugLine()?.let { sabrDebugText?.text = it }
            }
        }
        // (v1.15.6) Stall watchdog: if no frame renders in 20 s and
        // no error is showing, log + toast the facts instead of
        // leaving a silent poster (Goldmines shape). Slow
        // connections can legitimately take this long, so this
        // diagnoses, never errors or retries; it fires once per
        // source attempt. Cancelled on first frame / error / close.
        val attemptPageUrl = lastPlayedPageUrl
        stallWatchdogJob = lifecycleScope.launch {
            delay(20_000)
            val errorShowing = ::playerErrorOverlay.isInitialized &&
                playerErrorOverlay.visibility == View.VISIBLE
            if (!playerRenderedFirstFrame && playerReady &&
                currentPlaybackSource != null &&
                lastPlayedPageUrl == attemptPageUrl && !errorShowing
            ) {
                val sourceKind = when (currentPlaybackSource) {
                    is PlaybackSource.Sabr -> "SABR"
                    is PlaybackSource.Merged ->
                        "merged-direct" +
                            if (directVideoOnlyFallbackUsed) " (direct video-only)" else ""
                    is PlaybackSource.Single -> "single-direct"
                    null -> "none"
                }
                Log.w(
                    "MainActivity",
                    "stall watchdog: no first frame after 20s source=$sourceKind " +
                        "state=${playerManager.player.playbackState} " +
                        "bufferedMs=${playerManager.player.bufferedPosition} " +
                        "pageUrl=$attemptPageUrl"
                )
                Toast.makeText(
                    this@MainActivity,
                    "Still loading… no frame yet ($sourceKind)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** The playable source for [quality] from already-resolved [streams],
     *  or null when nothing can play (v1.13.3, merged Auto in v1.13.11).
     *  (v1.14.0) The direct-URL branches run first and are unchanged;
     *  the SABR branch runs only when every one of them yields null —
     *  i.e. a SABR-only StreamSet, where every stream's URL is null.
     *  Direct URLs therefore keep working exactly as before.
     *  (v1.15.5) Auto only: when the SABR source also returns null,
     *  the direct-video-only fallback ([directVideoOnlyFallback])
     *  runs last — a set whose video lives only in
     *  StreamInfo.videoOnlyStreams still plays. */
    private fun playbackSourceFor(quality: PlaybackQuality, streams: StreamSet): PlaybackSource? {
        val direct: PlaybackSource? = when (quality) {
            PlaybackQuality.Auto ->
                QualitySelector.selectVideo(streams.videoStreams, DownloadQuality.P1080)
                    ?.stream?.url?.let { PlaybackSource.Single(it) }
                    ?: streams.dashMpdUrl?.let { PlaybackSource.Single(it) }
                    ?: QualitySelector.selectMergedPair(streams.videoStreams, streams.audioStreams)
                        ?.let { PlaybackSource.Merged(it.video, it.audio) }
                    ?: streams.videoStreams.firstOrNull()?.url?.let { PlaybackSource.Single(it) }
            is PlaybackQuality.Progressive ->
                QualitySelector.selectVideo(
                    streams.videoStreams,
                    downloadQualityForHeight(quality.height)
                )?.stream?.url?.let { PlaybackSource.Single(it) }
            is PlaybackQuality.Dash -> streams.dashMpdUrl?.let { PlaybackSource.Single(it) }
            PlaybackQuality.AudioOnly ->
                (QualitySelector.selectAudioOptions(streams.audioStreams)
                    .firstOrNull()?.url
                    ?: streams.audioStreams.firstOrNull()?.url)
                    ?.let { PlaybackSource.Single(it) }
        }
        if (direct != null) return direct
        val sabr = sabrSourceFor(streams, audioOnly = quality == PlaybackQuality.AudioOnly)
        if (sabr != null) return sabr
        // (v1.15.5) Direct-video-only fallback, Auto only: the fork
        // can return video as direct DASH video-only streams (+
        // direct audio) with zero SABR streams — mergeSabrVideoOnly
        // deliberately excludes them from videoStreams, so every
        // branch above missed them. Only after the SABR source
        // returned null, so it can never replace a working SABR path.
        return if (quality == PlaybackQuality.Auto) directVideoOnlyFallback(streams) else null
    }

    /** (v1.15.8) Best progressive stream ≤1080p whose URL is not
     *  [excludeUrl] — the alternate itag for the last direct
     *  recovery in onPlayerError. Uses QualitySelector.selectVideo
     *  on the filtered list, so the pick follows the same
     *  "tallest ≤1080p" rule as playbackSourceFor's Auto branch.
     *  Null when the set holds no other progressive stream (a
     *  single-itag set cannot recover this way). */
    private fun alternateProgressiveUrl(streams: StreamSet, excludeUrl: String?): String? {
        val others = streams.videoStreams.filter { it.url != excludeUrl }
        return QualitySelector.selectVideo(others, DownloadQuality.P1080)?.stream?.url
    }

    /** (v1.14.3 Stage IV, item 47 step 4) The direct-URL branches
     *  of [playbackSourceFor] ONLY — Single / Merged, never SABR.
     *  After both SABR budgets are spent, the SABR error branch
     *  tries this on the last resolved set before showing the
     *  overlay. Normally a no-op: a SABR source was picked exactly
     *  because every direct branch returned null for this set. It
     *  only fires on a mixed / extractor-flaky set — e.g. the
     *  quality changed to a Dash height with a manifest URL since
     *  the source was picked, or the set was re-resolved with URLs
     *  the first resolve lacked. */
    private fun playbackSourceForDirectOnly(
        quality: PlaybackQuality,
        streams: StreamSet
    ): PlaybackSource? = when (quality) {
        PlaybackQuality.Auto ->
            QualitySelector.selectVideo(streams.videoStreams, DownloadQuality.P1080)
                ?.stream?.url?.let { PlaybackSource.Single(it) }
                ?: streams.dashMpdUrl?.let { PlaybackSource.Single(it) }
                ?: QualitySelector.selectMergedPair(streams.videoStreams, streams.audioStreams)
                    ?.let { PlaybackSource.Merged(it.video, it.audio) }
                ?: streams.videoStreams.firstOrNull()?.url?.let { PlaybackSource.Single(it) }
                // (v1.15.5) Same direct-video-only fallback as
                // playbackSourceFor: after a SABR failure, a mixed set
                // may still hold a direct video-only pair.
                ?: directVideoOnlyFallback(streams)
        is PlaybackQuality.Progressive ->
            QualitySelector.selectVideo(
                streams.videoStreams,
                downloadQualityForHeight(quality.height)
            )?.stream?.url?.let { PlaybackSource.Single(it) }
        is PlaybackQuality.Dash -> streams.dashMpdUrl?.let { PlaybackSource.Single(it) }
        PlaybackQuality.AudioOnly ->
            (QualitySelector.selectAudioOptions(streams.audioStreams)
                .firstOrNull()?.url
                ?: streams.audioStreams.firstOrNull()?.url)
                ?.let { PlaybackSource.Single(it) }
    }

    /**
     * (v1.15.5) Direct-video-only fallback (Clyde/GNN shape): build a
     * merged video+audio pair from the set's raw
     * [StreamInfo.videoOnlyStreams] — the direct DASH video-only
     * streams mergeSabrVideoOnly deliberately excludes from
     * [StreamSet.videoStreams]. Only called after the direct branches
     * and the SABR source both returned null, so it can never replace
     * a working path. Returns null when there is no direct video-only
     * stream with a URL, or no direct audio stream to pair it with
     * ([QualitySelector.selectMergedPair] requires both URLs).
     * Sets [directVideoOnlyFallbackUsed] so the error detail line
     * and the debug line can name the path that played.
     */
    private fun directVideoOnlyFallback(streams: StreamSet): PlaybackSource.Merged? {
        val info = streams.streamInfo ?: return null
        val videoOnly = info.videoOnlyStreams.filter {
            it.deliveryMethod != DeliveryMethod.SABR && !it.url.isNullOrBlank()
        }
        if (videoOnly.isEmpty()) return null
        val pair = QualitySelector.selectMergedPair(videoOnly, streams.audioStreams) ?: return null
        Log.i(
            "MainActivity",
            "directVideoOnlyFallback: using direct video-only itag=${pair.video.itag} (${pair.video.resolution}) + audio itag=${pair.audio.itag} for ${streams.pageUrl}"
        )
        directVideoOnlyFallbackUsed = true
        return PlaybackSource.Merged(pair.video, pair.audio)
    }

    /** (v1.14.0) The SABR source for [streams], or null when the set
     *  is not SABR-playable. Built from the streams' shared
     *  YoutubeSabrInfo (video id) + the StreamInfo the set was
     *  resolved from, via the Stage 1 SabrManifest ctor — the
     *  manifest groups the SABR streams into adaptation sets by
     *  mimeType (video) / mimeType + audioTrackId (audio). A
     *  manifest that cannot be built (no SABR info, blank endpoint
     *  or ustreamer config) is a null source, not a crash: the
     *  caller then shows the no-stream error as before.
     *  (v1.14.3 Stage III, item 33) A manifest that BUILT but holds
     *  no representations for the requested mode — every stream
     *  skipped in pairing, or every rendition dropped by decoder
     *  filtering — is a null source too: never build a player on an
     *  empty adaptation set. */
    @OptIn(UnstableApi::class)
    /** (v1.15.10) Compact manifest representation list for the
     *  diagnostics snapshot, e.g. "video itag=137 1080p
     *  avc1.640028, video itag=136 720p avc1.4d401f, audio
     *  itag=140 mp4a.40.2" — the itag/codec side of the H1
     *  init/manifest mismatch test. */
    private fun manifestRepSummary(manifest: SabrManifest): String {
        val parts = mutableListOf<String>()
        for (set in manifest.adaptationSets) {
            val kind = when (set.type) {
                C.TRACK_TYPE_VIDEO -> "video"
                C.TRACK_TYPE_AUDIO -> "audio"
                else -> "other"
            }
            for (rep in set.representations) {
                val r = rep ?: continue
                val f = r.format
                parts += "$kind itag=${r.sabrFormat.itag}" +
                    (f.height.takeIf { it > 0 }?.let { " ${it}p" } ?: "") +
                    (f.codecs?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "")
            }
        }
        return parts.joinToString(", ")
    }

    private fun sabrSourceFor(streams: StreamSet, audioOnly: Boolean = false): PlaybackSource.Sabr? {
        // (v1.14.3 Stage IV, item 56 / D6, amended v1.15.3 P1-2)
        // True live streams are excluded from SABR — no DVR support
        // in this pass. POST_LIVE (a finished live stream) is a VOD
        // and stays SABR-playable. The direct/HLS path (already tried
        // first by playbackSourceFor) handles live; returning null
        // here keeps a live set on it.
        if (streams.streamType == StreamType.LIVE_STREAM ||
            streams.streamType == StreamType.AUDIO_LIVE_STREAM
        ) {
            Log.i(
                "MainActivity",
                "sabrSourceFor: live stream excluded from SABR (streamType=${streams.streamType}) for ${streams.pageUrl}"
            )
            sabrSourceFailureReason = "live streams are not supported yet"
            return null
        }
        if (streams.sabrVideoCount + streams.sabrAudioCount == 0) {
            sabrSourceFailureReason = "no SABR streams in this set"
            return null
        }
        val streamInfo = streams.streamInfo
        if (streamInfo == null) {
            sabrSourceFailureReason = "no stream info for this video"
            return null
        }
        val sabrInfo = sabrInfoOf(streams)
        if (sabrInfo == null) {
            sabrSourceFailureReason = "no SABR info on any stream"
            return null
        }
        val manifest = try {
            SabrManifest(sabrInfo.videoId, streamInfo, sabrExcludedCodecs)
        } catch (e: IllegalArgumentException) {
            Log.w("MainActivity", "sabrSourceFor: cannot build SabrManifest: ${e.message}")
            sabrSourceFailureReason = e.message
            return null
        }
        if (audioOnly && !manifest.hasAudioRepresentations) {
            Log.w("MainActivity", "sabrSourceFor: manifest has no SABR audio representations for ${sabrInfo.videoId}")
            sabrSourceFailureReason = "no playable SABR audio representations"
            return null
        }
        if (!audioOnly && !manifest.hasVideoRepresentations) {
            Log.w("MainActivity", "sabrSourceFor: manifest has no SABR video representations for ${sabrInfo.videoId}")
            sabrSourceFailureReason = "no playable SABR video representations"
            return null
        }
        // (v1.15.3, P1-6) A manifest with video but no audio would
        // play silently with no error and no on-screen indication:
        // say so instead of playing silent video.
        if (!audioOnly && manifest.hasVideoRepresentations && !manifest.hasAudioRepresentations) {
            Log.w("MainActivity", "sabrSourceFor: manifest has SABR video but no SABR audio representations for ${sabrInfo.videoId}")
            sabrSourceFailureReason = "video has no playable audio track"
            return null
        }
        // (v1.15.10) Diagnostics: the manifest representation list
        // is the H1 (init/manifest mismatch) evidence — record it
        // with the video, before the source is played.
        PlaybackDiagnostics.recordManifestReps(manifestRepSummary(manifest))
        return PlaybackSource.Sabr(manifest, audioOnly)
    }

    private fun downloadQualityForHeight(height: Int): DownloadQuality = when (height) {
        1080 -> DownloadQuality.P1080
        720 -> DownloadQuality.P720
        480 -> DownloadQuality.P480
        360 -> DownloadQuality.P360
        else -> DownloadQuality.BEST
    }

    /**
     * Rebuilds the CURRENT media item at the current position with the
     * current quality + subtitle choice (v1.13.3): quality and subtitle
     * switches never restart the video and never flip a paused video
     * back to playing.
     */
    private fun reapplyPlaybackAtCurrentPosition() {
        val streams = currentStreams ?: return
        if (!playerReady) return
        val source = playbackSourceFor(currentQuality, streams) ?: return
        // (v1.14.0) Auto + SABR means unconstrained: a low-quality
        // pin from an earlier retry must not survive a quality
        // switch back to Auto. (A Dash quality keeps whatever pin
        // the caller set — the error branch pins 480p before calling
        // here, and applyQualityTrackConstraints() below is a no-op
        // for SABR sources so the pin survives.)
        if (source is PlaybackSource.Sabr && currentQuality == PlaybackQuality.Auto) {
            clearTrackSizeConstraints()
        }
        // (v1.14.3 Stage IV, item 48 / D7) A SABR source with a Dash
        // quality pins the track selector to that height BEFORE
        // playSource — the pin is what SabrClient.selectFormat reads
        // when the new source requests its formats. Pinning here (not
        // only in applyQualityTrackConstraints after playSource)
        // fixes the stale-pin bug: an Auto→720p switch after an error
        // retry used to keep the 480p pin while the menu showed 720p,
        // because applyQualityTrackConstraints was a no-op for SABR.
        if (source is PlaybackSource.Sabr && currentQuality is PlaybackQuality.Dash) {
            pinTrackSize((currentQuality as PlaybackQuality.Dash).height)
        }
        val position = playerManager.player.currentPosition
        val wasPlaying = playerManager.player.isPlaying
        playSource(source, listOfNotNull(currentSubtitle), position, wasPlaying)
        applyQualityTrackConstraints(currentQuality)
    }

    /**
     * Track-selector constraints for a DASH quality (v1.13.3): pinning
     * min == max to the height forces the manifest's track at that
     * height. Anything else clears the constraints back to the
     * defaults (progressive URLs are single tracks, so constraints
     * would do nothing there anyway).
     * (v1.14.0) SABR sources are skipped for Auto: quality is
     * chosen by the SABR request, not the track selector, so
     * clearing here would wipe the one-time low-quality pin the
     * SABR error branch sets before reapply(). (v1.14.3 Stage IV,
     * item 48 / D7) The SABR early-return is REMOVED for the Dash
     * branch only: a user-picked Dash height pins the track
     * selector to that height (same two lines as the error-branch
     * 480p pin), so a switch after an error retry cannot keep a
     * stale pin. Auto keeps the early return, so the error-branch
     * pin logic is unchanged.
     */
    private fun applyQualityTrackConstraints(quality: PlaybackQuality) {
        if (!playerReady) return
        if (currentPlaybackSource is PlaybackSource.Sabr) {
            if (quality is PlaybackQuality.Dash) {
                val (width, height) = videoSizeForHeight(quality.height)
                val params = playerManager.player.trackSelectionParameters.buildUpon()
                params.setMinVideoSize(width, height).setMaxVideoSize(width, height)
                playerManager.player.trackSelectionParameters = params.build()
            }
            return
        }
        val params = playerManager.player.trackSelectionParameters.buildUpon()
        if (quality is PlaybackQuality.Dash) {
            val (width, height) = videoSizeForHeight(quality.height)
            params.setMinVideoSize(width, height).setMaxVideoSize(width, height)
        } else {
            params.setMinVideoSize(0, 0)
                .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        }
        playerManager.player.trackSelectionParameters = params.build()
    }

    /** (v1.14.3 Stage IV, item 48) Pins the track selector's video
     *  size to [height] (min == max). One helper for the three
     *  callers that pin a SABR source: the onPlayerError low-quality
     *  retry (480p), reapplyPlaybackAtCurrentPosition (user-picked
     *  Dash height) and applyQualityTrackConstraints (same). */
    private fun pinTrackSize(height: Int) {
        if (!playerReady) return
        val (width, h) = videoSizeForHeight(height)
        val params = playerManager.player.trackSelectionParameters.buildUpon()
        params.setMinVideoSize(width, h).setMaxVideoSize(width, h)
        playerManager.player.trackSelectionParameters = params.build()
    }

    /** (v1.15.3, P1-4) Caps the track selector's video size at
     *  [height] (max only, no floor): lower renditions stay
     *  selectable, unlike pinTrackSize which forces min == max.
     *  Used for the first-play SABR Auto cap. */
    private fun capTrackSize(height: Int) {
        if (!playerReady) return
        val (width, h) = videoSizeForHeight(height)
        val params = playerManager.player.trackSelectionParameters.buildUpon()
        params.setMinVideoSize(0, 0).setMaxVideoSize(width, h)
        playerManager.player.trackSelectionParameters = params.build()
    }

    private fun videoSizeForHeight(height: Int): Pair<Int, Int> = when (height) {
        2160 -> 3840 to 2160
        1440 -> 2560 to 1440
        1080 -> 1920 to 1080
        720 -> 1280 to 720
        480 -> 854 to 480
        360 -> 640 to 360
        else -> 1920 to 1080
    }

    /** Qualities the ⋮ menu can offer for [streams] (v1.13.3): Auto
     *  always, then each height that exists as a progressive stream —
     *  or as a DASH height — then Audio only. (v1.13.10) 1440p and
     *  2160p are offered as Dash via the DASH manifest: YouTube
     *  serves 1080p+ as VP9/AV1-only DASH on most videos, and the
     *  manifest needs no muxing, so the gate is "a video-only stream
     *  exists at that height in ANY codec + a manifest URL" — NOT
     *  selectDash()'s AVC gate. Progressive is only ever offered at
     *  1080p and below (downloadQualityForHeight returns BEST above
     *  1080, which would be a fake "1440p" playing a 720p stream).
     *  1080p uses the same any-codec gate now: on a VP9-only video
     *  the old AVC gate hid 1080p while 1440p was offered. */
    private fun qualityMenuOptions(streams: StreamSet): List<PlaybackQuality> {
        val options = mutableListOf<PlaybackQuality>(PlaybackQuality.Auto)
        for (height in listOf(2160, 1440, 1080, 720, 480, 360)) {
            if (height <= 1080 && QualitySelector.selectVideo(
                    streams.videoStreams,
                    downloadQualityForHeight(height)
                ) != null
            ) {
                options.add(PlaybackQuality.Progressive(height))
            } else if (
                QualitySelector.hasVideoOnlyAtHeight(streams.videoStreams, height) &&
                // (v1.14.0) SABR-only streams have no DASH manifest URL
                // (dashMpdUrl is always null for them), but the SABR
                // manifest carries the same heights — offer the Dash
                // height when SABR video exists at it. hasVideoOnlyAt-
                // Height is URL-independent, so it already works on
                // SABR streams.
                (streams.dashMpdUrl != null || streams.sabrVideoCount > 0)
            ) {
                options.add(PlaybackQuality.Dash(height))
            }
        }
        if (streams.audioStreams.isNotEmpty()) options.add(PlaybackQuality.AudioOnly)
        return options
    }

    private fun qualityLabel(option: PlaybackQuality): String = when (option) {
        PlaybackQuality.Auto -> getString(R.string.player_quality_auto)
        is PlaybackQuality.Progressive -> "${option.height}p"
        is PlaybackQuality.Dash -> "${option.height}p"
        PlaybackQuality.AudioOnly -> getString(R.string.quality_audio)
    }

    private fun qualityMenuItemId(option: PlaybackQuality): Int = when (option) {
        PlaybackQuality.Auto -> MENU_QUALITY_AUTO
        is PlaybackQuality.Progressive -> qualityMenuItemIdForHeight(option.height)
        is PlaybackQuality.Dash -> qualityMenuItemIdForHeight(option.height)
        PlaybackQuality.AudioOnly -> MENU_QUALITY_AUDIO
    }

    private fun qualityMenuItemIdForHeight(height: Int): Int = when (height) {
        2160 -> MENU_QUALITY_2160
        1440 -> MENU_QUALITY_1440
        1080 -> MENU_QUALITY_1080
        720 -> MENU_QUALITY_720
        480 -> MENU_QUALITY_480
        360 -> MENU_QUALITY_360
        else -> MENU_QUALITY_AUTO
    }

    /** Switches quality at the current position (v1.13.3). */
    private fun switchQuality(option: PlaybackQuality) {
        currentQuality = option
        if (::playerQualityLabel.isInitialized) {
            playerQualityLabel.text = qualityLabel(option)
        }
        reapplyPlaybackAtCurrentPosition()
    }

    /** Subtitle tracks for the ⋮ menu (v1.13.3): one entry per
     *  language, human-made track preferred over auto-generated. */
    private fun subtitleTracks(streams: StreamSet): List<SubtitlesStream> {
        return streams.subtitles.groupBy { it.languageTag }.values
            .mapNotNull { tracks ->
                tracks.firstOrNull { !it.isAutoGenerated } ?: tracks.firstOrNull()
            }
            .sortedBy { it.languageTag }
    }

    private fun subtitleLabel(track: SubtitlesStream): String =
        if (track.isAutoGenerated) "${track.languageTag} (auto)" else track.languageTag

    /** Applies a subtitle choice (null = off) at the current position
     *  (v1.13.3). */
    private fun applySubtitleChoice(track: SubtitlesStream?) {
        currentSubtitle = track?.let { buildSubtitleConfig(it) }
        reapplyPlaybackAtCurrentPosition()
    }

    private fun buildSubtitleConfig(
        track: SubtitlesStream
    ): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
            .setMimeType(MimeTypes.TEXT_VTT)
            .setLanguage(track.languageTag)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()

    /**
     * Subtitle choice for playback (v1.13.0, §6b): the device locale
     * first, then English, then the first human-made track. Auto-
     * generated captions are the last resort. Returns null when the
     * video has no captions at all — playback never waits for this.
     */
    private fun pickSubtitleForPlayback(
        subtitles: List<SubtitlesStream>
    ): MediaItem.SubtitleConfiguration? {
        if (subtitles.isEmpty()) return null
        val locale = Locale.getDefault().language
        val byLanguage = subtitles.filter { it.languageTag == locale }
        val chosen = byLanguage.firstOrNull { !it.isAutoGenerated }
            ?: byLanguage.firstOrNull()
            ?: subtitles.firstOrNull { it.languageTag == "en" && !it.isAutoGenerated }
            ?: subtitles.firstOrNull { it.languageTag == "en" }
            ?: subtitles.firstOrNull { !it.isAutoGenerated }
            ?: subtitles.firstOrNull()
            ?: return null
        return buildSubtitleConfig(chosen)
    }

    /**
     * Background audio (v1.13.0, §1): hands the CURRENT video's audio
     * to the PlaybackService — explicit opt-in only, from the player
     * bar's music button. The Activity player is stopped first so
     * exactly one ExoPlayer runs. The user can leave the app (or turn
     * the screen off) and the audio keeps playing; the notification
     * and the ME dialog's "Stop background audio" stop it.
     */
    private fun playAsMusic() {
        val streams = currentStreams
        if (streams == null) {
            Toast.makeText(this, R.string.status_no_audio_stream, Toast.LENGTH_SHORT).show()
            return
        }
        // A local file (§2) has no extractor streams: hand its URI
        // straight to the service (audio-only track selection strips
        // the video track).
        if (streams.pageUrl.startsWith("content://") ||
            streams.pageUrl.startsWith("file://")
        ) {
            if (isVideoLoaded()) closePlayer()
            val intent = Intent(this, PlaybackService::class.java).apply {
                putExtra(PlaybackService.EXTRA_AUDIO_URL, streams.pageUrl)
                putExtra(PlaybackService.EXTRA_TITLE, streams.title)
                putExtra(PlaybackService.EXTRA_PAGE_URL, streams.pageUrl)
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, R.string.background_audio_playing, Toast.LENGTH_SHORT).show()
            return
        }
        playStreamsAsMusic(streams)
    }

    /** Row ⋮ menu's "Play as Music": resolves the streams first. */
    private fun playRowAsMusic(item: VideoItem) {
        lifecycleScope.launch {
            statusText.text = getString(R.string.status_loading)
            val streams = repository.resolveStream(item.url)
            if (streams == null) {
                statusText.text = getString(R.string.status_error)
                return@launch
            }
            statusText.text = ""
            playStreamsAsMusic(streams)
        }
    }

    private fun playStreamsAsMusic(streams: StreamSet) {
        // (v1.14.0) SABR-aware audio choice: SABR audio streams carry
        // no URL, so selectAudioOptions(..., requireUrl = false) lists
        // them too (deduped by itag). A stream WITH a URL takes the
        // old path; a SABR-only audio stream takes the service's SABR
        // path (page URL, resolved there).
        val audio = QualitySelector.selectAudioOptions(streams.audioStreams, requireUrl = false)
            .firstOrNull()
        val audioUrl = audio?.url
        if (!audioUrl.isNullOrBlank()) {
            // One player only: stop the Activity player (and its position
            // saving) before the service starts.
            if (isVideoLoaded()) closePlayer()
            startBackgroundAudio(streams, audioUrl, 0L)
            Toast.makeText(this, R.string.background_audio_playing, Toast.LENGTH_SHORT).show()
            return
        }
        if (audio != null && audio.deliveryMethod == DeliveryMethod.SABR) {
            if (isVideoLoaded()) closePlayer()
            startBackgroundAudioSabr(streams, 0L)
            Toast.makeText(this, R.string.background_audio_playing, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, R.string.status_no_audio_stream, Toast.LENGTH_SHORT).show()
    }

    /** Starts PlaybackService with an audio URL at a position
     *  (v1.13.6, §1): the shared handover — explicit "Play as Music"
     *  starts at 0, the screen-off handover resumes where the video
     *  was. Callers stop the Activity player themselves; may throw
     *  when the system refuses a foreground-service start. */
    private fun startBackgroundAudio(streams: StreamSet, audioUrl: String, positionMs: Long) {
        val intent = Intent(this, PlaybackService::class.java).apply {
            putExtra(PlaybackService.EXTRA_AUDIO_URL, audioUrl)
            putExtra(PlaybackService.EXTRA_TITLE, streams.title)
            putExtra(PlaybackService.EXTRA_PAGE_URL, streams.pageUrl)
            putExtra(PlaybackService.EXTRA_POSITION_MS, positionMs)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    /** (v1.14.0) Starts PlaybackService for SABR-only audio: no URL
     *  exists to hand over, so the service gets the page URL and
     *  resolves + builds its own SABR source there (the SABR
     *  manifest is built from the resolved StreamInfo, not shipped
     *  in the intent — YoutubeSabrInfo is not Parcelable). Same
     *  throw contract as startBackgroundAudio(). */
    private fun startBackgroundAudioSabr(streams: StreamSet, positionMs: Long) {
        val intent = Intent(this, PlaybackService::class.java).apply {
            putExtra(PlaybackService.EXTRA_SABR_PAGE_URL, streams.pageUrl)
            putExtra(PlaybackService.EXTRA_TITLE, streams.title)
            putExtra(PlaybackService.EXTRA_PAGE_URL, streams.pageUrl)
            putExtra(PlaybackService.EXTRA_POSITION_MS, positionMs)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    /**
     * Screen-off handover (v1.13.6, §1): the audio moves to
     * PlaybackService at the current position while the Activity
     * player stops — one player only. The player UI stays up (no
     * closePlayer): coming back resumes the same video in place
     * (onResume). A refused service start falls back to a plain
     * pause — the position is saved, nothing is lost.
     */
    private fun handOverAudioToService() {
        val streams = currentStreams ?: return
        // (v1.14.0) SABR-aware audio choice, as in
        // playStreamsAsMusic(): a SABR-only audio stream has no URL,
        // so it hands the page URL to the service instead.
        val audio = QualitySelector.selectAudioOptions(streams.audioStreams, requireUrl = false)
            .firstOrNull()
        val audioUrl = audio?.url
        if (audioUrl.isNullOrBlank()) {
            if (audio != null && audio.deliveryMethod == DeliveryMethod.SABR) {
                val positionMs = playerManager.player.currentPosition
                try {
                    startBackgroundAudioSabr(streams, positionMs)
                } catch (e: Exception) {
                    playerManager.pause()
                    return
                }
                handedOverPositionMs = positionMs
                handedOverPageUrl = streams.pageUrl
                handedOverToService = true
                saveWatchPosition()
                stopHistorySaving()
                playerManager.stopPlayback()
            } else {
                playerManager.pause()
            }
            return
        }
        val positionMs = playerManager.player.currentPosition
        try {
            startBackgroundAudio(streams, audioUrl, positionMs)
        } catch (e: Exception) {
            playerManager.pause()
            return
        }
        handedOverPositionMs = positionMs
        handedOverPageUrl = streams.pageUrl
        handedOverToService = true
        saveWatchPosition()
        stopHistorySaving()
        playerManager.stopPlayback()
    }

    /**
     * Loads a video from any card — feed, related list, end screen
     * (v1.13.3): the player section and the card's thumbnail poster
     * show AT ONCE, and the streams resolve in the background. The
     * Ready branch then plays them; the Error branch shows the retry
     * overlay over the poster.
     */

    /** Phase 3: shared/deep-linked YouTube or direct-media link. */
    private fun handleSharedLinkIntent(intent: Intent) {
        val text = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val parsed = VideoLinkParser.parse(text) ?: return
        openParsedLink(parsed)
    }

    private fun openParsedLink(parsed: VideoLinkParser.ParsedLink) {
        if (parsed.isDirectMedia) {
            // Direct media: reuse the local-file player path.
            val title = parsed.url.substringAfterLast("/").substringBefore("?")
            handleLocalFileIntent(Intent().apply {
                putExtra(EXTRA_LOCAL_URI, parsed.url)
                putExtra(EXTRA_LOCAL_TITLE, title)
            })
        } else {
            loadVideo(VideoItem(title = "", uploader = "", durationSeconds = 0, url = parsed.url))
        }
    }

    /**
     * Phase 3: clipboard auto-detect. Prompts once per distinct URL
     * (remembered in prefs) so returning to the app never nags.
     */
    private fun checkClipboardForLink() {
        if (isTelevision || isVideoLoaded()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        val parsed = VideoLinkParser.parse(text) ?: return
        val prefs = getSharedPreferences("phase3", Context.MODE_PRIVATE)
        if (prefs.getString("lastClipboardUrl", null) == parsed.url) return
        prefs.edit().putString("lastClipboardUrl", parsed.url).apply()
        AlertDialog.Builder(this)
            .setTitle("Video link detected")
            .setMessage(parsed.url)
            .setPositiveButton("Play") { _, _ -> openParsedLink(parsed) }
            .setNegativeButton("Dismiss", null)
            .show()
    }

    private fun loadVideo(item: VideoItem) {
        // The card's thumbnail is what the history entry shows, and
        // the poster while the streams resolve.
        currentThumbnailUrl = item.thumbnailUrl
        videoTitle.text = item.title
        videoMeta.text = item.uploader
        hideSuggestions()
        hidePlayerError()
        hideEndScreen()
        playerView.visibility = View.VISIBLE
        feedSection.visibility = View.GONE
        playerSection.visibility = View.VISIBLE
        showPlayerPoster(item.thumbnailUrl)
        // (v1.15.2, P0-7) Track the resolve so closePlayer() can
        // cancel it if the user taps × / BACK while it is in flight.
        loadStreamJob?.cancel()
        loadStreamJob = lifecycleScope.launch { repository.loadStream(item.url) }
    }

    /** End screen / related tap: same path as a feed card (v1.13.3). */
    private fun playRelatedVideo(item: VideoItem) {
        hideEndScreen()
        loadVideo(item)
    }

    /** Shows the tapped thumbnail as the player poster (v1.13.3);
     *  empty URL: no poster, just the black player frame. */
    private fun showPlayerPoster(thumbnailUrl: String) {
        if (thumbnailUrl.isEmpty()) {
            playerPoster.visibility = View.GONE
            return
        }
        thumbnailLoader.load(thumbnailUrl, playerPoster)
        playerPoster.visibility = View.VISIBLE
    }

    private fun hidePlayerPoster() {
        if (::playerPoster.isInitialized) playerPoster.visibility = View.GONE
    }

    /** Related list visibility (v1.13.3): shown only while the current
     *  video actually has related items. */
    private fun showRelatedSectionIfAny() {
        val visible = currentStreams?.relatedItems.orEmpty().isNotEmpty()
        relatedHeader.visibility = if (visible) View.VISIBLE else View.GONE
        relatedList.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun hideRelatedSection() {
        if (::relatedHeader.isInitialized) relatedHeader.visibility = View.GONE
        if (::relatedList.isInitialized) relatedList.visibility = View.GONE
    }

    /** Playback error overlay (v1.13.3): a message + Retry over the
     *  player, instead of a black player or a silent stall.
     *  (v1.13.11) [detail] is a small second line under the message —
     *  the real ExoPlayer error code — so the user's next screenshot
     *  shows the exact failure instead of only "Check your
     *  connection". The main message is unchanged. */
    private fun showPlayerError(message: String, detail: String? = null) {
        if (!::playerErrorOverlay.isInitialized) return
        playerErrorText.text =
            if (detail.isNullOrBlank()) message else "$message\n$detail"
        playerErrorOverlay.visibility = View.VISIBLE
        playerView.hideController()
    }

    /** Short diagnostic line for the error overlay (v1.13.11): the
     *  ExoPlayer error code + a short cause, e.g. "code 2002 ·
     *  io_network_connection_timeout". Same information as the
     *  onPlayerError log line, visible on screen. */
    /** (v1.15.9) Append one entry to the per-video attempt trail
     *  (see [playbackAttemptTrail]) and log the whole trail, so
     *  logcat shows the ladder even when the overlay only fits
     *  the last 4 entries. */
    private fun trail(entry: String) {
        playbackAttemptTrail += entry
        if (playbackAttemptTrail.size > 8) playbackAttemptTrail.removeAt(0)
        Log.i("MainActivity", "attemptTrail: ${playbackAttemptTrail.joinToString(">")}")
        // (v1.15.10) Diagnostics: the full trail is persisted with
        // every entry, so the copy button shows the whole ladder —
        // not just the last 4 the overlay fits.
        PlaybackDiagnostics.recordTrail(playbackAttemptTrail.joinToString(">"))
    }

    /** (v1.15.9) The trail tail of the error detail line: the last
     *  4 entries, e.g. ` trail=set:D0/S6+1>play:sabr>
     *  err:3003:sabr>sabr:LOAD>refresh`. Empty when the trail is empty. */
    private fun trailSuffix(): String {
        if (playbackAttemptTrail.isEmpty()) return ""
        return " trail=" + playbackAttemptTrail.takeLast(4).joinToString(">")
    }

    private fun playerErrorDetail(error: PlaybackException): String {
        val name = PlaybackException.getErrorCodeName(error.errorCode)
            .removePrefix("ERROR_CODE_").lowercase()
        // (v1.15.7) Why the direct-parse SABR fallback missed, when
        // it did: the fork resolves SABR-or-direct, never both.
        // Computed first here (v1.15.8): a direct-parse failure
        // drops the cause message below, so the body headline fits
        // in the visible area.
        val directParseFailure = error.errorCode ==
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            isDirectNonVideoError(error)
        val cause = error.cause
        val causePart = if (cause == null) "" else if (cause is DirectNonVideoBytesException) {
            // (v1.15.7) The guard's message repeats facts the direct
            // probe suffix already shows (firstBytes/http) — and the
            // 60-char cut mangled it mid-word on the Guzarish
            // screenshot ("...firstBytes=3c3f78 ht"). Name the class
            // only; the full message stays in the logcat cause chain.
            " · DirectNonVideoBytesException"
        } else if (directParseFailure) {
            // (v1.15.8) A 3003's cause message is the same generic
            // text every time ("None of the available extractors
            // (FlvExtractor, FlacExtracto...") — it eats ~90 chars
            // of the visible area and says nothing the body
            // headline doesn't. Name the class only; the full
            // message stays in the logcat cause chain.
            " · ${cause.javaClass.simpleName}"
        } else {
            val msg = cause.message?.takeIf { it.isNotBlank() }?.take(60)
            " · ${cause.javaClass.simpleName}${if (msg != null) ": $msg" else ""}"
        }
        val missPart = if (directParseFailure && lastDirectSabrMissReason != null) {
            " · no SABR: $lastDirectSabrMissReason"
        } else ""
        return "code ${error.errorCode} · $name$causePart" + sabrDetailSuffix() +
            missPart + trailSuffix() +
            // (v1.15.6) The direct tail: first bytes + HTTP status
            // of the bytes ExoPlayer actually read. Empty for SABR
            // sources (the probe resets in playSource and a SABR
            // source never opens here) and for errors before any
            // open — anything unknown is omitted, never invented.
            PlayerManager.directProbeSuffix()
    }

    /** (v1.15.6) True when the cause chain carries the recording
     *  data source's non-video verdict: the direct URL answered
     *  with an HTML/JSON error body or an empty response. */
    private fun isDirectNonVideoError(error: PlaybackException): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is DirectNonVideoBytesException) return true
            cause = cause.cause
        }
        return false
    }

    /** (v1.14.3 Stage V, item 59) The SABR tail of the error
     *  detail line, e.g. ` · sabr itag=137 compression=gzip`. Only
     *  when the current source is SABR and the facts are actually
     *  known — anything unknown is omitted, never invented. No new
     *  always-on overlay: this rides the existing detail line, which
     *  only shows on an error.
     *  (v1.15.9) Reads SabrProbe FIRST: the probe is reset only by
     *  a new source attempt (playSource), while the companion
     *  snapshot below is reset by every SabrClient init — on
     *  v1.15.8 Guzarish failed with code 3003 on branch=sabr and
     *  this tail was EMPTY because a ladder rebuild had wiped the
     *  snapshot. The companion is kept as a fallback for the
     *  compression/sequence the probe may not have recorded yet. */
    private fun sabrDetailSuffix(): String {
        // (v1.15.5) The direct-video-only fallback is not a SABR
        // source: name the path so a later error screenshot proves
        // which path was playing when it failed.
        if (currentPlaybackSource is PlaybackSource.Merged && directVideoOnlyFallbackUsed) {
            return " · direct video-only"
        }
        if (currentPlaybackSource !is PlaybackSource.Sabr) return ""
        val probeVideo = SabrProbe.videoItag
        val probeAudio = SabrProbe.audioItag
        val info = SabrClient.lastDebugInfo()
        val videoItag = probeVideo ?: info?.videoItag
        val audioItag = probeAudio ?: info?.audioItag
        if (videoItag == null && audioItag == null &&
            SabrProbe.firstBytes == null && info?.firstBytes == null
        ) return ""
        val parts = StringBuilder(" · sabr")
        if (videoItag != null) parts.append(" itag=$videoItag")
        if (audioItag != null) parts.append(" audioItag=$audioItag")
        val compression = SabrProbe.compression ?: info?.compression
        if (compression != null) parts.append(" compression=$compression")
        // (v1.15.5) What the player actually got: first bytes, size
        // and the flag the server declared — the code 3003 diagnosis
        // on the screenshot itself. The probe's firstBytes is the
        // exact bytes handed to the player (16-byte hex from the
        // data source) or the bytes the segment guard refused.
        val firstBytes = SabrProbe.firstBytes ?: info?.firstBytes
        if (firstBytes != null) parts.append(" firstBytes=$firstBytes")
        val segmentBytes = SabrProbe.segmentBytes ?: info?.segmentBytes
        if (segmentBytes != null) parts.append(" segBytes=$segmentBytes")
        val declared = SabrProbe.declaredCompression ?: info?.declaredCompression
        if (declared != null) parts.append(" declared=$declared")
        // (v1.15.9) Init segment? The 3003 almost always fires on
        // the init chunk, and a refused non-media segment is a
        // different failure from a bad media segment.
        if (SabrProbe.segmentIsInit == true) parts.append(" init")
        if (SabrProbe.refusedNonMedia) parts.append(" refused=non-media")
        // (v1.15.3, P1-5) Codecs excluded after a decoder failure, so
        // an error screenshot shows the fallback that was tried.
        if (sabrExcludedCodecs.isNotEmpty()) parts.append(" exclCodec=${sabrExcludedCodecs.joinToString(",")}")
        // (v1.15.0, signed config) Same cfg marker as the debug line,
        // so an error screenshot also proves the config was picked up.
        parts.append(RemoteConfig.diagnosticsSuffix())
        return parts.toString()
    }

    /** (v1.14.3 Stage V, item 59) The hidden SABR debug line,
     *  shown while a SABR video plays (toggled by long-press, see
     *  toggleSabrDebugLine): `SABR · video itag <n> <height>p
     *  <codec> · audio itag <n> · compression <alg> · seg <seq> ·
     *  token present|empty`. Height/codec come from the current
     *  manifest's representation for the selected video itag;
     *  itags, compression and sequence come from the SabrClient
     *  snapshot; token presence is a boolean only. Any part that is
     *  not available is omitted rather than invented — except the
     *  token, which is always known. Null when the current source
     *  is not SABR or nothing has been selected yet. */
    private fun sabrDebugLine(): String? {
        val source = currentPlaybackSource
        // (v1.15.5) The direct-video-only fallback has no SABR
        // snapshot: report its pair instead, so a long-press proves
        // the path that played.
        if (source is PlaybackSource.Merged && directVideoOnlyFallbackUsed) {
            return "direct video-only · video itag ${source.video.itag} ${source.video.resolution} · audio itag ${source.audio.itag}" + RemoteConfig.diagnosticsSuffix()
        }
        val sabrSource = source as? PlaybackSource.Sabr ?: return null
        val info = SabrClient.lastDebugInfo() ?: return null
        val videoItag = info.videoItag ?: return null
        val videoRep = sabrSource.manifest.adaptationSets
            .flatMap { it.representations }
            .filterNotNull()
            .firstOrNull { it.sabrFormat.itag == videoItag }
        val height = videoRep?.format?.height?.takeIf { it > 0 }
        val codec = videoRep?.format?.codecs?.takeIf { it.isNotBlank() }
        val parts = mutableListOf(
            "video itag $videoItag" +
                (if (height != null) " ${height}p" else "") +
                (if (codec != null) " $codec" else "")
        )
        if (info.audioItag != null) parts += "audio itag ${info.audioItag}"
        if (info.compression != null) parts += "compression ${info.compression}"
        if (info.lastSegmentSequence != null) parts += "seg ${info.lastSegmentSequence}"
        parts += "token ${if (PoTokenGenerator.getCachedWebClientPoToken().isNotEmpty()) "present" else "empty"}"
        // (v1.15.0, signed config) The config marker: ` · cfg=v1`
        // when the active config's configLiveTest flag is on — the
        // on-screen proof the signed config was picked up. Long-press
        // a playing SABR video and screenshot this line.
        return "SABR · " + parts.joinToString(" · ") + RemoteConfig.diagnosticsSuffix()
    }

    /** Toggles the hidden SABR debug line. A long-press while it is
     *  hidden shows it (fresh text, from the current session); a
     *  long-press while it is showing hides it. On a non-SABR source
     *  — or before anything has been selected — there is nothing to
     *  show, so the press is a Toast instead of a stale line. */
    private fun toggleSabrDebugLine() {
        val view = sabrDebugText ?: return
        if (sabrDebugVisible) {
            sabrDebugVisible = false
            view.visibility = View.GONE
            return
        }
        val line = sabrDebugLine()
        if (line == null) {
            Toast.makeText(this, "SABR debug: not a SABR stream", Toast.LENGTH_SHORT).show()
            return
        }
        view.text = line
        view.visibility = View.VISIBLE
        sabrDebugVisible = true
    }

    /** (v1.14.0) SABR failure kinds, read off the error's cause
     *  chain. SabrDataSource preserves the original SABR exception
     *  as the cause, so the messages below ("Attestation required",
     *  "Server requested player reload", "HTTP request failed: 403",
     *  "SABR error: ...") are the SabrClient's own words — a bare
     *  IOException would make them unreadable.
     *  (v1.14.3 Stage IV, item 49) FORBIDDEN maps ONLY on the typed
     *  403 — Stage I's SabrHttpException(403) — or its message
     *  ("HTTP request failed: 403"). A 500/429/400 is a LOAD, not a
     *  FORBIDDEN: the blanket ERROR_CODE_IO_BAD_HTTP_STATUS arm
     *  (which mapped every bad HTTP status to FORBIDDEN) is removed
     *  for SABR-sourced errors. The direct-URL 403 path is
     *  untouched — it keys on the same error code in the non-SABR
     *  branch of onPlayerError, where no SABR classification runs.
     *  SABR_ERROR is new: the server ended the SABR session itself
     *  ("SABR error: <type>" from maybeThrowError / processPart, or
     *  the init watchdog's "SABR init segment has no segment
     *  index") — it goes straight to the overlay, not to a refresh
     *  or a low-quality rebuild. */
    private enum class SabrFailureKind { ATTESTATION, RELOAD, FORBIDDEN, SABR_ERROR, LOAD }

    private fun sabrFailureKind(error: PlaybackException): SabrFailureKind {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message ?: ""
            when {
                message.contains("Attestation required") -> return SabrFailureKind.ATTESTATION
                message.contains("Server requested player reload") -> return SabrFailureKind.RELOAD
                cause is SabrHttpException && cause.code == 403 -> return SabrFailureKind.FORBIDDEN
                message.contains("HTTP request failed: 403") -> return SabrFailureKind.FORBIDDEN
                message.contains("SABR error:") -> return SabrFailureKind.SABR_ERROR
                message.contains("SABR init segment has no segment index") -> return SabrFailureKind.SABR_ERROR
            }
            cause = cause.cause
        }
        return SabrFailureKind.LOAD
    }

    /** (v1.15.3, P1-5) True when [error] is a decoder failure
     *  (init/query/frame-processing): the chosen codec cannot be
     *  decoded on this device. */
    private fun isSabrDecoderError(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED

    /** (v1.15.3, P1-5) Sample MIME type of the SABR video codec that
     *  just failed, or null when it cannot be determined. Prefers the
     *  selected representation of the current SABR source (the itag
     *  the debug snapshot names); falls back to the mime named in the
     *  error's cause chain. */
    private fun failedSabrCodec(error: PlaybackException): String? {
        val source = currentPlaybackSource as? PlaybackSource.Sabr
        val videoItag = SabrClient.lastDebugInfo()?.videoItag
        val rep = source?.manifest?.adaptationSets
            ?.flatMap { it.representations }?.filterNotNull()
            ?.firstOrNull { it.sabrFormat.itag == videoItag }
        rep?.format?.sampleMimeType?.takeIf { it.isNotBlank() }?.let { return it }
        rep?.format?.codecs?.let { codecMimeFromCodecs(it) }?.let { return it }
        val chain = causeChain(error)
        return listOf("video/av01", "video/vp9", "video/avc", "video/hevc", "video/mp4v-es")
            .firstOrNull { chain.contains(it) }
    }

    /** (v1.14.3 Stage IV, item 50) The error-overlay headline for a
     *  SABR failure — specific per kind, UI language English. The
     *  `code … · …` detail line (playerErrorDetail) is unchanged and
     *  still rides underneath. The 403 / reload headlines say
     *  "Retrying…" because onPlayerError shows them DURING the
     *  refresh, not only after it fails. The Stage II hardcoded
     *  "Token unavailable" literal stays a literal: this working
     *  copy has no res/, so no R.string can be added here — Stage V
     *  item 61 verifies the strings against the repo on GitHub. */
    private fun sabrErrorHeadline(kind: SabrFailureKind, error: PlaybackException): String =
        when (kind) {
            SabrFailureKind.ATTESTATION ->
                "YouTube asked for verification. Try again in a moment."
            SabrFailureKind.RELOAD ->
                "YouTube asked the player to reload. Retrying…"
            SabrFailureKind.FORBIDDEN ->
                "This video's playback link expired. Retrying…"
            SabrFailureKind.SABR_ERROR ->
                "YouTube stopped this stream (error ${sabrErrorType(error)}). Try again."
            SabrFailureKind.LOAD ->
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    causeChain(error).contains("parsing_container_unsupported")
                ) {
                    "This video can't be played in this format. Try another quality."
                } else {
                    getString(R.string.player_error_playback)
                }
        }

    /** The `<type>` in a "SABR error: <type>" cause message (the
     *  SabrError type from the server, e.g. the fatal-error type
     *  maybeThrowError throws with), or "init segment" for the init
     *  watchdog, or "unknown" when the chain carries no SABR error. */
    private fun sabrErrorType(error: PlaybackException): String {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message ?: ""
            if (message.contains("SABR init segment has no segment index")) {
                return "init segment"
            }
            val prefix = "SABR error: "
            val index = message.indexOf(prefix)
            if (index >= 0) {
                return message.substring(index + prefix.length)
                    .trim().split(" ", "\n").firstOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "unknown"
            }
            cause = cause.cause
        }
        return "unknown"
    }

    /** (v1.14.3 Stage IV, item 50) Headline for a resolve failure
     *  (VideoState.Error): a non-network ExtractionException — the
     *  extractor could not parse the page — is not a connection
     *  failure. loadStream's Error message is
     *  "<SimpleName>: <message>", so the class name leads. Network
     *  failures (IOException / timeout / HTTP) keep the generic
     *  status_error headline. */
    private fun resolveErrorHeadline(errorMessage: String): String =
        if (errorMessage.startsWith("ExtractionException:") ||
            errorMessage.startsWith("ParsingException:")
        ) {
            "Couldn't load this video. Try again."
        } else {
            getString(R.string.status_error)
        }

    /** (v1.14.3 Stage IV, item 52) The full cause chain, outermost
     *  first, for logs: "PlaybackException: … <- IOException: …".
     *  Capped at 8 links so a pathological chain cannot flood
     *  logcat. */
    private fun causeChain(error: Throwable): String {
        val parts = mutableListOf<String>()
        var cause: Throwable? = error
        while (cause != null && parts.size < 8) {
            parts += "${cause.javaClass.simpleName}: ${cause.message ?: ""}"
            cause = cause.cause
        }
        return parts.joinToString(" <- ")
    }

    /** (v1.14.0) Drops any min/max video-size pin on the track
     *  selector (the SABR low-quality pin from onPlayerError, or a
     *  DASH pin). Used when a SABR source plays at Auto quality so
     *  a stale pin cannot cap the next video. */
    private fun clearTrackSizeConstraints() {
        if (!playerReady) return
        val params = playerManager.player.trackSelectionParameters.buildUpon()
        params.setMinVideoSize(0, 0)
            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        playerManager.player.trackSelectionParameters = params.build()
    }

    /** (v1.14.0) Disables / re-enables the video track type. Used
     *  for SABR audio-only playback (⋮ menu "Audio only" on a SABR
     *  video): with video disabled the SabrClient reports no video
     *  format and the server sends audio only (LibreTube pattern).
     *  Every non-audio-only playSource() call re-enables it. */
    private fun setVideoTrackDisabled(disabled: Boolean) {
        if (!playerReady) return
        val params = playerManager.player.trackSelectionParameters.buildUpon()
        params.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled)
        playerManager.player.trackSelectionParameters = params.build()
    }

    private fun hidePlayerError() {
        if (::playerErrorOverlay.isInitialized) playerErrorOverlay.visibility = View.GONE
    }

    /**
     * Retries the current video (v1.13.3): re-resolves the streams and
     * resumes at the position the error interrupted. A local file has
     * no streams to resolve — it just replays its URI.
     */
    private fun retryCurrentVideo() {
        val streams = currentStreams ?: return
        hidePlayerError()
        // (v1.14.3 Stage IV, item 47) A re-resolve is a fresh
        // playback attempt: no frame has rendered for it yet, so a
        // LOAD failure on the new source counts as pre-first-frame.
        playerRenderedFirstFrame = false
        val url = streams.pageUrl
        if (url.startsWith("content://") || url.startsWith("file://")) {
            ensurePlayerManager()
            // (v1.15.8) Bypasses playSource: reset the probe here,
            // so a local file is guarded like any direct URL.
            PlayerManager.resetDirectProbe()
            playerManager.playUrl(url)
            return
        }
        if (playerReady) pendingSeekMs = playerManager.player.currentPosition
        showPlayerPoster(currentThumbnailUrl)
        lifecycleScope.launch { repository.loadStream(url) }
    }

    /** A video ended (v1.13.3): offer the first related video on an
     *  end screen. No related video: nothing happens (the controller's
     *  play button replays, as before). */
    private fun onVideoEnded() {
        if (!settings.autoplayNext) return
        val next = currentStreams?.relatedItems?.firstOrNull() ?: return
        showEndScreen(next)
    }

    /** End screen (v1.13.3): the next video with a visible 5 s
     *  countdown the user can cancel, or tap to play now. The
     *  countdown job is cancelled by hideEndScreen / closePlayer /
     *  the next load — the video never autoplays silently. */
    private fun showEndScreen(next: VideoItem) {
        if (!::endScreenOverlay.isInitialized) return
        hidePlayerPoster()
        endScreenJob?.cancel()
        pendingNextVideo = next
        upNextTitle.text = next.title
        endScreenOverlay.visibility = View.VISIBLE
        playerView.hideController()
        endScreenJob = lifecycleScope.launch {
            for (remaining in END_SCREEN_COUNTDOWN_SECONDS downTo 1) {
                upNextCountdown.text =
                    getString(R.string.player_up_next_in, remaining)
                delay(1000)
            }
            playRelatedVideo(next)
        }
    }

    private fun hideEndScreen() {
        endScreenJob?.cancel()
        endScreenJob = null
        pendingNextVideo = null
        if (::endScreenOverlay.isInitialized) endScreenOverlay.visibility = View.GONE
    }

    /**
     * The ⋮ menu (v1.13.3): Quality (only qualities that actually
     * exist for this video, current one checked), Subtitles (Off +
     * one entry per language, current one checked) and Picture in
     * picture. Quality and subtitles rebuild the media item at the
     * current position — no restart, no play-state flip.
     */
    private fun updateAutoplayToggle() {
        if (!::playerAutoplayToggle.isInitialized) return
        if (playerAutoplayToggle.isChecked != settings.autoplayNext) {
            playerAutoplayToggle.isChecked = settings.autoplayNext
        }
    }

    /** Quality-only popup from the top-bar label (v1.15.21). */
    private fun showQualityMenu(anchor: View) {
        val streams = currentStreams ?: return
        val popup = PopupMenu(this, anchor)
        for (option in qualityMenuOptions(streams)) {
            val item = popup.menu.add(0, qualityMenuItemId(option), 0, qualityLabel(option))
            item.isCheckable = true
            item.isChecked = option == currentQuality
        }
        popup.setOnMenuItemClickListener { menuItem ->
            val option = qualityMenuOptions(streams)
                .firstOrNull { qualityMenuItemId(it) == menuItem.itemId }
            if (option != null) { switchQuality(option); true } else false
        }
        popup.show()
    }

    /** Subtitle-only popup from the CC button (v1.15.21). */
    private fun showSubtitleMenu(anchor: View) {
        val streams = currentStreams ?: return
        val popup = PopupMenu(this, anchor)
        val off = popup.menu.add(0, MENU_SUBTITLE_OFF, 0, getString(R.string.player_subtitles_off))
        off.isCheckable = true
        off.isChecked = currentSubtitle == null
        subtitleTracks(streams).forEachIndexed { index, track ->
            val item = popup.menu.add(0, MENU_SUBTITLE_BASE + index, 0, subtitleLabel(track))
            item.isCheckable = true
            item.isChecked = currentSubtitle?.language == track.languageTag
        }
        popup.setOnMenuItemClickListener { menuItem ->
            if (menuItem.itemId == MENU_SUBTITLE_OFF) {
                applySubtitleChoice(null); true
            } else {
                val track = subtitleTracks(streams)
                    .getOrNull(menuItem.itemId - MENU_SUBTITLE_BASE)
                if (track != null) { applySubtitleChoice(track); true } else false
            }
        }
        popup.show()
    }

    /** Save action: bookmark into Continue watching (real, local). */
    private fun saveCurrentToContinue() {
        val streams = currentStreams ?: return
        val position = if (::playerManager.isInitialized) {
            playerManager.player.currentPosition / 1000
        } else 0L
        watchHistory.save(
            pageUrl = streams.pageUrl, title = streams.title,
            uploader = streams.uploader, thumbnailUrl = currentThumbnailUrl,
            durationSeconds = streams.durationSeconds,
            positionSeconds = position, force = true
        )
        Toast.makeText(this, R.string.saved_to_continue, Toast.LENGTH_SHORT).show()
    }

    /** Refresh top-bar + channel row for the loaded video. */
    private fun updatePlayerChrome(streams: StreamSet) {
        // (v1.15.29) Undo the local-file chrome hiding: an online
        // video always shows its channel row and full action row.
        findViewById<View>(R.id.playerChannelRow).visibility = View.VISIBLE
        findViewById<View>(R.id.actionSave).visibility = View.VISIBLE
        findViewById<View>(R.id.actionShare).visibility = View.VISIBLE
        findViewById<View>(R.id.actionDownload).visibility = View.VISIBLE
        if (::playerQualityLabel.isInitialized) {
            playerQualityLabel.text = qualityLabel(currentQuality)
        }
        if (::playerCcButton.isInitialized) {
            playerCcButton.visibility =
                if (streams.subtitles.isEmpty()) View.GONE else View.VISIBLE
        }
        updateAutoplayToggle()
        val avatar = findViewById<TextView>(R.id.playerChannelAvatar)
        avatar.text = streams.uploader.firstOrNull()?.uppercaseChar()?.toString() ?: ""
        avatar.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(SearchResultsAdapter.avatarColor(streams.uploader))
        }
        findViewById<TextView>(R.id.playerChannelName).text = streams.uploader
        val likePill = findViewById<View>(R.id.playerLikePill)
        if (streams.likeCount >= 0) {
            likePill.visibility = View.VISIBLE
            findViewById<TextView>(R.id.playerLikeCount).text =
                SearchResultsAdapter.formatViewCount(streams.likeCount)
                    .removeSuffix(" views")
        } else {
            likePill.visibility = View.GONE
        }
    }

    private fun showPlayerMoreMenu(anchor: View) {
        val streams = currentStreams ?: return
        val popup = PopupMenu(this, anchor)
        val qualityMenu = popup.menu.addSubMenu(
            0, 0, 0, getString(R.string.player_quality)
        )
        for (option in qualityMenuOptions(streams)) {
            val item = qualityMenu.add(
                0, qualityMenuItemId(option), 0, qualityLabel(option)
            )
            item.isCheckable = true
            item.isChecked = option == currentQuality
        }
        val subtitleMenu = popup.menu.addSubMenu(
            0, 0, 1, getString(R.string.player_subtitles)
        )
        val offItem = subtitleMenu.add(
            0, MENU_SUBTITLE_OFF, 0, getString(R.string.player_subtitles_off)
        )
        offItem.isCheckable = true
        offItem.isChecked = currentSubtitle == null
        subtitleTracks(streams).forEachIndexed { index, track ->
            val item = subtitleMenu.add(
                0, MENU_SUBTITLE_BASE + index, 0, subtitleLabel(track)
            )
            item.isCheckable = true
            item.isChecked = currentSubtitle?.language == track.languageTag
        }
        popup.menu.add(0, MENU_PLAYER_MUSIC, 2, getString(R.string.play_as_music))
        popup.menu.add(0, MENU_PLAYER_SHARE, 3, getString(R.string.share_video))
        val pipItem = popup.menu.add(0, MENU_PIP, 4, getString(R.string.player_pip))
        pipItem.isEnabled = Build.VERSION.SDK_INT >= 26
        popup.setOnMenuItemClickListener { menuItem ->
            val qualityOption = qualityMenuOptions(streams)
                .firstOrNull { qualityMenuItemId(it) == menuItem.itemId }
            if (qualityOption != null) {
                switchQuality(qualityOption)
                return@setOnMenuItemClickListener true
            }
            when (menuItem.itemId) {
                MENU_SUBTITLE_OFF -> {
                    applySubtitleChoice(null)
                    true
                }
                MENU_PIP -> {
                    enterPipMode()
                    true
                }
                MENU_PLAYER_MUSIC -> {
                    playAsMusic()
                    true
                }
                MENU_PLAYER_SHARE -> {
                    shareCurrentVideo()
                    true
                }
                else -> {
                    val track = subtitleTracks(streams)
                        .getOrNull(menuItem.itemId - MENU_SUBTITLE_BASE)
                    if (track != null) {
                        applySubtitleChoice(track)
                        true
                    } else {
                        false
                    }
                }
            }
        }
        popup.show()
    }

    /** Volume swipe (v1.13.3): right third, vertical drag — full
     *  player height maps to the whole stream volume range. */
    private fun applyVolumeSwipe(currentY: Float) {
        val manager = audioManager ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0 || playerView.height <= 0) return
        val delta = -(currentY - swipeStartY) / playerView.height.toFloat()
        val volume = (swipeStartVolume + delta * max).toInt().coerceIn(0, max)
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        showGestureIndicator(getString(R.string.player_gesture_volume, volume * 100 / max))
    }

    /** Brightness swipe (v1.13.3): left third, vertical drag — full
     *  player height maps to 0–100%. Window attribute only: the
     *  system brightness is never touched. */
    private fun applyBrightnessSwipe(currentY: Float) {
        if (playerView.height <= 0) return
        val delta = -(currentY - swipeStartY) / playerView.height.toFloat()
        val brightness = (swipeStartBrightness + delta).coerceIn(0.01f, 1f)
        val attrs = window.attributes
        attrs.screenBrightness = brightness
        window.attributes = attrs
        showGestureIndicator(
            getString(R.string.player_gesture_brightness, (brightness * 100).toInt())
        )
    }

    /** Transient gesture indicator (v1.13.3): shows for 800 ms after
     *  the last swipe move. */
    private fun showGestureIndicator(text: String) {
        if (!::gestureIndicator.isInitialized) return
        gestureIndicator.text = text
        gestureIndicator.visibility = View.VISIBLE
        gestureIndicator.removeCallbacks(hideGestureIndicatorRunnable)
        gestureIndicator.postDelayed(hideGestureIndicatorRunnable, 800)
    }

    /** Enters picture-in-picture (v1.13.3): from the ⋮ menu, or
     *  automatically on Home while a video plays (onUserLeaveHint),
     *  or on BACK while a video plays (v1.13.6, §3 — BACK minimises
     *  instead of stopping). API 26+ only. Returns true when the
     *  system accepted the PiP request; false (below API 26, no
     *  video, PiP disabled) lets the caller fall back — BACK then
     *  closes the player instead of trapping the user. */
    private fun enterPipMode(): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        if (!isVideoLoaded()) return false
        return try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().build())
        } catch (e: Exception) {
            // PiP unavailable: stay on the player, no crash.
            false
        }
    }

    /** PiP chrome (v1.13.3): in the small window only the video shows
     *  — no controller, close button, title, meta, related list or
     *  bottom nav. Everything comes back on exit (except in
     *  fullscreen, where title/meta stay hidden). */
    private fun setPictureInPictureUi(inPip: Boolean) {
        if (inPip) {
            playerView.hideController()
            playerCloseButton.visibility = View.GONE
            videoTitle.visibility = View.GONE
            videoMeta.visibility = View.GONE
            hideRelatedSection()
            bottomNav.visibility = View.GONE
            hideEndScreen()
            hidePlayerError()
        } else {
            playerCloseButton.visibility = View.GONE // minimize chevron replaces close (v1.15.22)
            bottomNav.visibility =
                if (bottomNavScrollHidden) View.GONE else View.VISIBLE
            if (!isFullscreen) {
                videoTitle.visibility = View.VISIBLE
                videoMeta.visibility = View.VISIBLE
                showRelatedSectionIfAny()
            }
            playerView.showController()
        }
    }

    /**
     * Accepts a full watch URL, a youtu.be short link, or a bare 11-character
     * video id. Anything else is treated as a search term (returns null).
     * (v1.13.0, §7: Shorts / embed / live / YouTube Music links also
     * reduce to the same canonical watch URL the extractor understands.)
     */
    private fun normalizeToWatchUrl(input: String): String? {
        if (VIDEO_ID_REGEX.matches(input)) {
            return "https://www.youtube.com/watch?v=$input"
        }
        if (input.contains("youtu.be/")) {
            val id = input.substringAfter("youtu.be/").substringBefore("?").substringBefore("&")
            if (VIDEO_ID_REGEX.matches(id)) {
                return "https://www.youtube.com/watch?v=$id"
            }
        }
        if (input.contains("music.youtube.com/watch")) {
            // YouTube Music watch link: same video id, canonical form.
            val id = input.substringAfter("v=").substringBefore("&").substringBefore("?")
            if (VIDEO_ID_REGEX.matches(id)) {
                return "https://www.youtube.com/watch?v=$id"
            }
        }
        if (input.contains("youtube.com/watch")) {
            return input
        }
        for (marker in listOf("youtube.com/shorts/", "youtube.com/embed/", "youtube.com/live/")) {
            if (input.contains(marker)) {
                val id = input.substringAfter(marker).substringBefore("?")
                    .substringBefore("&").substringBefore("/")
                if (VIDEO_ID_REGEX.matches(id)) {
                    return "https://www.youtube.com/watch?v=$id"
                }
            }
        }
        return null
    }

    // ---- Legacy storage permission (API 23–28 only) ----

    private fun hasLegacyStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT !in 23..28) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT in 23..28 && !hasLegacyStoragePermission()) {
            requestLegacyStoragePermission()
        }
    }

    private fun requestLegacyStoragePermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            LEGACY_STORAGE_REQUEST
        )
    }

    /** Home while a video plays (v1.13.3): drop into picture-in-
     *  picture instead of leaving the video behind. TV skips this
     *  (no PiP window there). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isTelevision && playerReady && playerManager.player.isPlaying) {
            enterPipMode()
        }
    }

    /** PiP mode changed (v1.13.3): hide the player chrome in the
     *  small window, restore it on exit. */
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        setPictureInPictureUi(isInPictureInPictureMode)
    }

    override fun onResume() {
        super.onResume()
        // (v1.15.35) Back on home after My Files / Me: the pill must
        // show HOME again, not the screen we came back from — a
        // stale red MY FILES made screenshots unreadable.
        if (selectedBottomTab == TAB_FILES || selectedBottomTab == TAB_ME) {
            selectBottomTab(TAB_HOME)
            if (lastTapStep.isNotEmpty()) {
                showTapStatus("Wapas home aaya. Aakhri step: $lastTapStep")
            }
        }
        refreshDownloadsBadge()
        // (v1.15.29) Poll the queue every 3 s while visible: badge
        // count + a toast when a download finishes or fails.
        downloadsPollJob?.cancel()
        downloadsPollJob = lifecycleScope.launch {
            // Queue reads run on IO (v1.15.34); the main thread only
            // applies the badge/toast results.
            lastQueueStatuses = withContext(Dispatchers.IO) {
                try {
                    DownloadQueue(this@MainActivity).load()
                        .associate { it.id to it.status }
                } catch (e: Exception) {
                    emptyMap()
                }
            }
            while (true) {
                delay(3000)
                val items = withContext(Dispatchers.IO) {
                    try {
                        DownloadQueue(this@MainActivity).load()
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
                updateDownloadsBadge(
                    items.count { it.status != QueueStatus.DONE }
                )
                for (item in items) {
                    val before = lastQueueStatuses[item.id]
                    if (before != null && before != item.status) {
                        if (item.status == QueueStatus.DONE) {
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.queue_done) + ": " + item.title,
                                Toast.LENGTH_LONG
                            ).show()
                        } else if (item.status == QueueStatus.FAILED) {
                            Toast.makeText(
                                this@MainActivity,
                                getString(
                                    R.string.queue_failed, item.error ?: "?"
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                lastQueueStatuses = items.associate { it.id to it.status }
            }
        }
        // Returning from the "Install unknown apps" settings screen?
        // Install the already-downloaded update at once, no re-download.
        (application as LiteTubeApp).updateManager.installPendingUpdate()
        // Background audio indicator (§1): the service keeps playing
        // while the user is away; coming back shows that it is.
        if (PlaybackService.isPlaying && !isVideoLoaded()) {
            statusText.text = getString(R.string.status_playing_background)
        }
        // Screen-off handover return (v1.13.6, §1): the audio lived
        // in the service while the screen was off — take it back at
        // the service's position and keep playing only if it was
        // playing (if it ended or was stopped, resume paused).
        if (handedOverToService) {
            handedOverToService = false
            val streams = currentStreams
            val pageUrl = handedOverPageUrl
            handedOverPageUrl = null
            // (v1.14.3 Stage IV, item 54) The service recorded a
            // failure for this track (resolve / manifest / playback
            // error in PlaybackService): do NOT resume it as if it
            // were still playing — the track is dead, the user can
            // tap play again. Consume the recorded failure here.
            if (pageUrl != null && PlaybackService.sabrAudioFailedPageUrl == pageUrl) {
                PlaybackService.sabrAudioFailedPageUrl = null
                Log.w("MainActivity", "onResume: not resuming handed-over track — service-side SABR audio failed for $pageUrl")
            } else if (streams != null && pageUrl != null &&
                pageUrl == streams.pageUrl && playerReady
            ) {
                val wasPlaying = PlaybackService.isPlaying
                val resumePosition =
                    if (PlaybackService.currentPositionMs > handedOverPositionMs) {
                        PlaybackService.currentPositionMs
                    } else {
                        handedOverPositionMs
                    }
                stopService(Intent(this, PlaybackService::class.java))
                val source = playbackSourceFor(currentQuality, streams)
                if (source != null) {
                    playSource(
                        source, listOfNotNull(currentSubtitle),
                        resumePosition, wasPlaying
                    )
                    applyQualityTrackConstraints(currentQuality)
                    if (wasPlaying) startHistorySaving()
                }
            }
        }
        checkClipboardForLink()
    }

    override fun onPause() {
        super.onPause()
        downloadsPollJob?.cancel()
        downloadsPollJob = null
        // Never leave the mic open while the activity is not visible:
        // clear `listening` first so the cancel's late onError is ignored.
        listening = false
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        // Save the position before the player is paused (§4): the user
        // may come back hours later and resume from here.
        saveWatchPosition()
        // The player may never have been created (no video played yet).
        // In picture-in-picture the activity pauses but playback must
        // keep going (v1.13.3).
        if (playerReady &&
            !(Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode)
        ) {
            // Screen off while playing (v1.13.6, §1): hand the audio
            // to the background service instead of pausing — the song
            // keeps playing with the screen off. TV keeps the old
            // behaviour (powering the TV off should stop playback).
            if (!isTelevision && isScreenOff() && playerManager.player.isPlaying) {
                handOverAudioToService()
            } else {
                playerManager.pause()
            }
        }
    }

    /** True while the screen is off (v1.13.6, §1): the screen-off
     *  check for the background-audio handover in onPause. */
    private fun isScreenOff(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isInteractive == false
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        speechRecognizer = null
        if (playerReady) playerManager.release()
    }
}
