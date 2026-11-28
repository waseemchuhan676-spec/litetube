package com.litetube.app

import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.Locale

/**
 * Orchestrates everything, in this order:
 * search input -> repository (NewPipeExtractor) -> PlayerManager for
 * playback -> GalleryDownloader for the Download button.
 *
 * Search extras (v1.1.0): while typing, YouTube suggestions merged with
 * the user's own recent searches show under the search bar; after a video
 * loads, only its title and uploader show below the player (v1.12.0:
 * the related list is gone — the feed already shows videos).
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
 */
class MainActivity : AppCompatActivity() {

    private val okHttpClient = OkHttpClient()
    private lateinit var repository: YoutubeRepository
    private lateinit var playerManager: PlayerManager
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
    /** Last successfully loaded feed, so clearing the search field can
     *  restore the home feed without another network call. */
    private var cachedFeedItems: List<VideoItem> = emptyList()
    /** True while the code itself sets the search text (picking a
     *  suggestion): the TextWatcher must not re-fire a suggestion fetch. */
    private var suppressSuggestionRefresh = false
    /** Voice search state: the live recognizer, if one is listening. */
    private var speechRecognizer: SpeechRecognizer? = null
    private var listening = false

    private lateinit var searchInput: EditText
    private lateinit var voiceButton: ImageButton
    private lateinit var statusText: TextView
    private lateinit var loadingBar: ProgressBar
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
    /** Category chips (v1.4.0). */
    private lateinit var chipAll: TextView
    private lateinit var chipShorts: TextView
    private lateinit var chipMusic: TextView
    private lateinit var chipAction: TextView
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

    /** Natural player controls (v1.9.0): double-tap seek feedback pills
     *  inside the controller layout, plus the centre play/pause icon
     *  (v1.12.0) that flashes after a tap toggle. One shared hide timer
     *  (~700ms) covers pills and icon. */
    private lateinit var seekBackLabel: TextView
    private lateinit var seekForwardLabel: TextView
    private lateinit var centerPlayPauseIcon: ImageView
    private val hideSeekFeedbackRunnable = Runnable {
        seekBackLabel.visibility = View.GONE
        seekForwardLabel.visibility = View.GONE
        if (::centerPlayPauseIcon.isInitialized) centerPlayPauseIcon.visibility = View.GONE
    }

    /** Player state (v1.11.0, P0-1/P0-2/P0-3). */
    private lateinit var feedSection: ViewGroup
    private lateinit var playerSection: View
    private lateinit var playerFrame: View
    private lateinit var bottomNav: View
    private lateinit var playerCloseButton: ImageButton
    private lateinit var playerSpeedButton: Button
    private lateinit var playerFullscreenButton: ImageButton
    private var isFullscreen = false
    /** Index into PLAYBACK_SPEEDS; 2 = 1.0x. */
    private var currentSpeedIndex = 2

    companion object {
        private const val LEGACY_STORAGE_REQUEST = 1001
        private const val VOICE_REQUEST = 1002
        /** Menu item id for the row ⋮ menu's only entry, Download. */
        private const val MENU_DOWNLOAD_ID = 1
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
        /** Controller auto-hide (layout show_timeout="3000"). */
        private const val CONTROLLER_TIMEOUT_MS = 3000
        /** Player height in the player state (matches the layout). */
        private const val PLAYER_HEIGHT_DP = 220
        /** Speeds cycled by the controller's speed button (v1.11.0). */
        private val PLAYBACK_SPEEDS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // BACK means "back" (v1.11.0, P0-3): fullscreen -> exit fullscreen;
        // playing video -> stop it and return to the feed; clean feed ->
        // exit the app. (Dialogs handle their own BACK via their window,
        // so this never swallows a dialog dismiss.)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isFullscreen -> setFullscreen(false)
                    isVideoLoaded() -> closePlayer()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        repository = YoutubeRepository()
        playerManager = PlayerManager(this, okHttpClient)
        playerView = findViewById(R.id.playerView)
        playerManager.bind(playerView)
        downloader = GalleryDownloader(this, okHttpClient)
        searchHistory = SearchHistory(this)
        settings = AppSettings(this)
        // One shared thumbnail loader (one 4 MB cache) for both lists.
        thumbnailLoader = ThumbnailLoader(okHttpClient, lifecycleScope)

        searchInput = findViewById(R.id.searchInput)
        statusText = findViewById(R.id.statusText)
        loadingBar = findViewById(R.id.loadingBar)
        videoTitle = findViewById(R.id.videoTitle)
        videoMeta = findViewById(R.id.videoMeta)

        // Two-state layout (v1.11.0, P0-1): feed section vs player section.
        feedSection = findViewById(R.id.feedSection)
        playerSection = findViewById(R.id.playerSection)
        playerFrame = findViewById(R.id.playerFrame)

        val resultsList = findViewById<RecyclerView>(R.id.resultsList)
        resultsList.layoutManager = LinearLayoutManager(this)
        resultsAdapter = SearchResultsAdapter(
            onItemClick = { item ->
                lifecycleScope.launch { repository.loadStream(item.url) }
            },
            onMenuClick = { item, anchor -> showRowMenu(item, anchor) },
            onDownloadClick = { item -> downloadRowVideo(item) },
            thumbnailLoader = thumbnailLoader
        )
        resultsList.adapter = resultsAdapter

        // VidMate-style scroll hide (v1.8.0): scrolling the home feed
        // down hides the search row, the category chips and the social
        // shortcuts so the videos get the full screen; scrolling up
        // brings them back. The bottom nav stays visible.
        topSearchRow = findViewById(R.id.topSearchRow)
        chipsScroll = findViewById(R.id.chipsScroll)
        shortcutsRow = findViewById(R.id.shortcutsRow)
        resultsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) {
                    // Only hide when there is more content below to
                    // scroll into; a short list never hides the top.
                    if (recyclerView.canScrollVertically(1)) {
                        // Scrolling is an explicit "I'm done typing"
                        // signal (v1.12.0 fix): clear the search focus
                        // and hide the suggestions so the top section
                        // CAN hide — unless the keyboard is actually
                        // open, in which case the user is still typing
                        // and setTopSectionHidden keeps its guard.
                        if (!isKeyboardOpen()) {
                            searchInput.clearFocus()
                            hideSuggestions()
                        }
                        setTopSectionHidden(true)
                    }
                } else if (dy < 0 || !recyclerView.canScrollVertically(-1)) {
                    setTopSectionHidden(false)
                }
            }
        })

        suggestionsHeaderRow = findViewById(R.id.suggestionsHeaderRow)
        suggestionsHeader = findViewById(R.id.suggestionsHeader)
        clearHistory = findViewById(R.id.clearHistory)
        suggestionsList = findViewById(R.id.suggestionsList)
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
        searchInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                refreshSuggestions()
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
        statusText.text = getString(R.string.status_idle)
        // TV first focus: the remote starts on the search field.
        searchInput.requestFocus()
        // Home feed: suggested videos on launch, YouTube/VidMate-style.
        loadHomeFeed()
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
        val id = if (willPlay) androidx.media3.ui.R.id.exo_pause else androidx.media3.ui.R.id.exo_play
        playerView.findViewById<View>(id)?.requestFocus()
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
            loadingBar.visibility = View.VISIBLE
            statusText.text = getString(R.string.status_loading)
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
            if (items.isNotEmpty()) cachedFeedItems = items
            feedLoading = false
            // The user may have searched (or loaded a video) while the
            // feed was loading: never let the late feed overwrite search
            // results or a loaded video — only show it on a still-empty home.
            if (searchInput.text.isNullOrBlank()) {
                loadingBar.visibility = View.GONE
                if (items.isEmpty()) {
                    statusText.text = getString(R.string.status_idle)
                } else {
                    showHomeFeed(items)
                }
            }
        }
    }

    /** Shows [items] as the home feed and remembers them for restore. */
    private fun showHomeFeed(items: List<VideoItem>) {
        cachedFeedItems = items
        showingHomeFeed = true
        resultsAdapter.submit(items)
        statusText.text = ""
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
        chipAll.setOnClickListener { showHome() }
        chipShorts.setOnClickListener { loadCategory(QUERY_SHORTS, chipShorts) }
        chipMusic.setOnClickListener { loadCategory(QUERY_MUSIC, chipMusic) }
        chipAction.setOnClickListener { loadCategory(QUERY_ACTION, chipAction) }
        selectChip(chipAll)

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

        // Player download arrow (v1.7.0, sheet since v1.12.0): the big red
        // arrow on the playing video itself. It NO LONGER downloads
        // silently — it opens the download quality sheet, so the user
        // always picks a quality that actually exists for this video.
        findViewById<ImageButton>(R.id.playerDownloadButton).setOnClickListener {
            showDownloadQualitySheet()
        }

        // Player share button (v1.9.0): shares the playing video's title
        // + watch link through the Android share sheet.
        findViewById<ImageButton>(R.id.playerShareButton).setOnClickListener {
            shareCurrentVideo()
        }

        // Playback speed (v1.11.0, P0-2): cycles 0.5×–2×, resets to 1× on
        // every new video (see playBestStream).
        playerSpeedButton = findViewById(R.id.playerSpeedButton)
        playerSpeedButton.setOnClickListener { cyclePlaybackSpeed() }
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

        // Natural player gestures (v1.9.0, YouTube/VidMate style): single
        // tap on the video toggles play/pause; double-tap left seeks
        // -10s, double-tap right seeks +10s, double-tap middle toggles
        // play/pause. Every toggle also flashes the centre play/pause
        // icon (v1.12.0) so the user sees what just happened. The
        // controller bar (play/pause, seek bar, download, share) is the
        // only place buttons live; the centre icon and the seek pills
        // are feedback-only overlays, never focusable, never clickable.
        // Touches on the bar's own buttons never reach this listener
        // (Android dispatches them to the button first), so tapping
        // Download or Share can never pause the video by accident.
        // controller_hide_on_touch is false in the layout, so this
        // listener owns showing the controller after every tap.
        seekBackLabel = findViewById(R.id.seekBackLabel)
        seekForwardLabel = findViewById(R.id.seekForwardLabel)
        centerPlayPauseIcon = findViewById(R.id.centerPlayPauseIcon)
        val playerGestures = GestureDetector(this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val willPlay = togglePlayPause()
                    showCenterPlayPauseIcon(willPlay)
                    playerView.showController()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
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
            })
        playerView.setOnTouchListener { _, event -> playerGestures.onTouchEvent(event) }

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
            showHome()
        }
        findViewById<View>(R.id.bottomShorts).setOnClickListener {
            selectBottomTab(TAB_SHORTS)
            loadCategory(QUERY_SHORTS, chipShorts)
        }
        findViewById<View>(R.id.bottomGame).setOnClickListener {
            selectBottomTab(TAB_GAME)
            loadCategory(QUERY_GAMING, null)
        }
        findViewById<View>(R.id.bottomFiles).setOnClickListener {
            selectBottomTab(TAB_FILES)
            openDownloadsFolder()
        }
        findViewById<View>(R.id.bottomMe).setOnClickListener {
            selectBottomTab(TAB_ME)
            showMeDialog()
        }
        selectBottomTab(TAB_HOME)
    }

    /** Keeps the controller visible while a remote user is on it
     *  (v1.11.0, P0-2): the 3-second timer only runs when no controller
     *  button holds focus. Media3: a show-timeout of 0 means never hide
     *  (verify against the 1.3.1 API at build time; fallback is a very
     *  large timeout). The currentFocus guard matters: when the controller
     *  hides, its buttons go GONE and lose focus — without the guard the
     *  loss would re-show the controller in a hide→reshow loop. */
    private fun setupControllerFocusHandling() {
        val controllerButtons = listOfNotNull(
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_play),
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_pause),
            playerView.findViewById<View>(R.id.playerDownloadButton),
            playerView.findViewById<View>(R.id.playerShareButton),
            playerView.findViewById<View>(R.id.playerFullscreenButton),
            playerView.findViewById<View>(R.id.playerSpeedButton)
        )
        val focusListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                playerView.setControllerShowTimeoutMs(0)
                playerView.showController()
            } else {
                val next = currentFocus
                // Focus moved to another control (not just lost because
                // the controller hid): restart the 3-second timer.
                if (next != null && controllerButtons.none { it === next || it.hasFocus() }) {
                    playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
                    playerView.showController()
                }
            }
        }
        controllerButtons.forEach { it.onFocusChangeListener = focusListener }
    }

    private fun cyclePlaybackSpeed() {
        currentSpeedIndex = (currentSpeedIndex + 1) % PLAYBACK_SPEEDS.size
        applyPlaybackSpeed()
    }

    private fun applyPlaybackSpeed() {
        playerManager.setPlaybackSpeed(PLAYBACK_SPEEDS[currentSpeedIndex])
        updateSpeedButton()
    }

    private fun updateSpeedButton() {
        val speed = PLAYBACK_SPEEDS[currentSpeedIndex]
        val label = if (speed == speed.toInt().toFloat()) "${speed.toInt()}×" else "${speed}×"
        playerSpeedButton.text = label
    }

    private fun resetPlaybackSpeed() {
        currentSpeedIndex = PLAYBACK_SPEEDS.indexOfFirst { it == 1f }
        playerManager.setPlaybackSpeed(1f)
        if (::playerSpeedButton.isInitialized) updateSpeedButton()
    }

    /** Fullscreen player (v1.11.0, P0-2): the player fills the screen
     *  and every other control hides; BACK or the button again exits.
     *  Layout-only (no orientation change, so no activity restart and
     *  no manifest change): the frame height is computed from the screen
     *  at runtime because a MATCH_PARENT child inside the scroll view
     *  would measure to its content height instead of the screen. */
    private fun setFullscreen(fullscreen: Boolean) {
        isFullscreen = fullscreen
        if (fullscreen) {
            // A sheet open over the player would float above fullscreen:
            // close it (it is transient — the user re-opens it with one
            // tap on the download arrow). No restore on exit.
            dismissQualitySheet()
            videoTitle.visibility = View.GONE
            videoMeta.visibility = View.GONE
            bottomNav.visibility = View.GONE
            val metrics = resources.displayMetrics
            val screenHeightDp = (metrics.heightPixels / metrics.density).toInt()
            playerFrame.layoutParams.height =
                dpToPx((screenHeightDp - 32).coerceAtLeast(PLAYER_HEIGHT_DP))
            playerFrame.requestLayout()
            playerFullscreenButton.setImageResource(R.drawable.ic_fullscreen_exit)
            hideSystemBars()
        } else {
            playerFrame.layoutParams.height = dpToPx(PLAYER_HEIGHT_DP)
            playerFrame.requestLayout()
            videoTitle.visibility = View.VISIBLE
            videoMeta.visibility = View.VISIBLE
            bottomNav.visibility = View.VISIBLE
            playerFullscreenButton.setImageResource(R.drawable.ic_fullscreen)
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
    private fun selectChip(chip: TextView?) {
        val allChips = listOf(chipAll, chipShorts, chipMusic, chipAction)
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
        if (isFullscreen) setFullscreen(false)
        dismissQualitySheet()
        playerManager.stopPlayback()
        currentStreams = null
        playerView.visibility = View.GONE
        videoTitle.text = ""
        videoMeta.text = ""
        playerSection.visibility = View.GONE
        setTopSectionHidden(false)
        feedSection.visibility = View.VISIBLE
        searchInput.requestFocus()
    }

    /**
     * HOME (chip "All" or bottom nav): clear the search field and bring
     * the cached home feed back, or reload it when there is none yet.
     */
    private fun showHome() {
        // A video playing under the feed would keep its audio going
        // (v1.11.0, P0-3): stop it first.
        if (isVideoLoaded()) closePlayer()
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
        setTopSectionHidden(false)
        selectChip(chip)
        suppressSuggestionRefresh = true
        searchInput.setText(query)
        searchInput.setSelection(query.length)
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

    /**
     * ME tab: app name, version and three actions — Settings, check for
     * updates (the existing UpdateManager, manual check) and the website.
     * A list dialog, not a new Activity (Settings itself is one).
     */
    private fun showMeDialog() {
        val version = getString(
            R.string.me_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
        val items = arrayOf(
            getString(R.string.me_settings),
            getString(R.string.me_check_updates),
            getString(R.string.me_visit_site)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setMessage(version)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openSettings()
                    1 -> {
                        (application as LiteTubeApp).updateManager.checkNow()
                        statusText.text = getString(R.string.me_checking)
                    }
                    2 -> openWeb("https://littletube.vercel.app")
                }
            }
            .setNegativeButton(R.string.me_close, null)
            .show()
    }

    /** Opens the professional Settings screen (v1.5.0). */
    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /**
     * MY FILES: open the system's Downloads folder, where the Gallery
     * downloads land. DownloadManager.ACTION_VIEW_DOWNLOADS is the
     * standard entry point; on a device with no Downloads UI (rare,
     * some TV boxes) the status line says so instead of crashing.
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
     * scroll listener now clears focus and hides suggestions first.)
     * The change is animated (AutoTransition) so it reads as a gradual
     * collapse, not an instant jump. A new feed/search always brings
     * the top back (see showHome, doSearch, loadCategory), so a short
     * list can never trap it hidden.
     */
    private fun setTopSectionHidden(hidden: Boolean) {
        if (hidden == topSectionHidden) return
        if (hidden && isKeyboardOpen()) return
        topSectionHidden = hidden
        val visibility = if (hidden) View.GONE else View.VISIBLE
        TransitionManager.beginDelayedTransition(feedSection, AutoTransition())
        topSearchRow.visibility = visibility
        chipsScroll.visibility = visibility
        shortcutsRow.visibility = visibility
    }

    /** True while the soft keyboard is actually open (the input method
     *  is accepting text). Raw search focus alone does NOT count: the
     *  field holds focus from launch for the TV remote. */
    private fun isKeyboardOpen(): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        return imm?.isAcceptingText == true
    }

    private fun selectBottomTab(index: Int) {
        val selectedColor = ContextCompat.getColor(this, R.color.lt_red)
        val idleColor = ContextCompat.getColor(this, R.color.lt_surface)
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
        sizeBytes >= 1024L * 1024L -> getString(R.string.download_size_mb, sizeBytes / (1024L * 1024L))
        else -> getString(R.string.download_size_kb, sizeBytes / 1024L)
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
     *  state change — the sheet just needs them to list qualities. */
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
        val defaultQuality = settings.defaultQuality
        // The default's selection: the row that downloads the same
        // stream gets the check (BEST and P1080 usually pick the same
        // file, so the check follows the stream, not the label).
        val defaultSelected = QualitySelector.selectVideo(streams.videoStreams, defaultQuality)
        for (option in options) {
            val row = layoutInflater.inflate(R.layout.download_quality_row, container, false)
            val label = row.findViewById<TextView>(R.id.qualityRowLabel)
            val sublabel = row.findViewById<TextView>(R.id.qualityRowSublabel)
            val check = row.findViewById<ImageView>(R.id.qualityRowCheck)
            label.text = option.label
            sublabel.text = option.sublabel
            sublabel.visibility = if (option.sublabel.isEmpty()) View.GONE else View.VISIBLE
            val isDefault = option.quality != DownloadQuality.AUDIO &&
                defaultSelected?.stream?.url == option.streamUrl
            check.visibility = if (isDefault) View.VISIBLE else View.GONE
            row.setOnClickListener {
                dialog.dismiss()
                downloadStreams(streams, option.quality)
            }
            container.addView(row)
        }
        dialog.setContentView(sheetView)
        dialog.setOnDismissListener { if (qualitySheetDialog === dialog) qualitySheetDialog = null }
        qualitySheetDialog = dialog
        dialog.show()
    }

    /** One sheet row: the quality to download, its honest label, its
     *  sublabel (actual quality + estimated size) and the stream URL
     *  (used only to match the Settings default row). */
    private data class QualityOption(
        val quality: DownloadQuality,
        val label: String,
        val sublabel: String,
        val streamUrl: String?
    )

    /**
     * Builds the sheet rows for [streams]: Best + each distinct
     * progressive height present + Audio, de-duplicated by the actual
     * stream they download (BEST and P1080 are usually the same file).
     * Rows are ordered best-first. Returns empty when there is nothing
     * downloadable at all.
     */
    private fun qualitySheetOptions(streams: StreamSet): List<QualityOption> {
        val options = mutableListOf<QualityOption>()
        val seenUrls = mutableSetOf<String>()
        for (quality in listOf(
            DownloadQuality.BEST, DownloadQuality.P1080, DownloadQuality.P720,
            DownloadQuality.P480, DownloadQuality.P360
        )) {
            val selected = QualitySelector.selectVideo(streams.videoStreams, quality) ?: continue
            val url = selected.stream.url ?: continue
            if (!seenUrls.add(url)) continue
            val size = QualitySelector.estimateVideoSizeBytes(selected.stream, streams.durationSeconds)
            val label = if (quality == DownloadQuality.BEST) {
                getString(R.string.settings_quality_best)
            } else {
                selected.actualLabel
            }
            val actual = if (quality == DownloadQuality.BEST) selected.actualLabel else ""
            val sizeText = formatEstimatedSize(size)
            val sublabel = listOf(actual, sizeText).filter { it.isNotEmpty() }.joinToString(" • ")
            options.add(QualityOption(quality, label, sublabel, url))
        }
        val audio = QualitySelector.selectAudio(streams.audioStreams)
        if (audio != null) {
            val bitrate = if (audio.averageBitrate > 0) {
                getString(R.string.download_audio_bitrate, audio.averageBitrate / 1000)
            } else {
                ""
            }
            val size = QualitySelector.estimateAudioSizeBytes(audio, streams.durationSeconds)
            val sizeText = formatEstimatedSize(size)
            val sublabel = listOf(bitrate, sizeText).filter { it.isNotEmpty() }.joinToString(" • ")
            options.add(
                QualityOption(DownloadQuality.AUDIO, getString(R.string.quality_audio), sublabel, audio.url)
            )
        }
        return options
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
                        statusText.text = getString(R.string.status_loading)
                    }
                    is VideoState.Results -> {
                        loadingBar.visibility = View.GONE
                        resultsAdapter.submit(state.items)
                        statusText.text = if (state.items.isEmpty()) {
                            getString(R.string.status_no_results)
                        } else {
                            getString(R.string.status_results_count, state.items.size)
                        }
                        // A search replaces the home feed.
                        showingHomeFeed = false
                    }
                    is VideoState.Ready -> {
                        loadingBar.visibility = View.GONE
                        currentStreams = state.streams
                        videoTitle.text = state.streams.title
                        videoMeta.text = state.streams.uploader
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
                    }
                    is VideoState.Error -> {
                        loadingBar.visibility = View.GONE
                        statusText.text = getString(R.string.status_error)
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
                    }
                    is DownloadState.Failed -> {
                        val text = "${getString(R.string.status_download_failed)} ${state.reason}"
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
                repository.loadStream(watchUrl)
            } else {
                // A real search term (not a link or video id): remember it
                // for the recent-searches list under the search bar.
                searchHistory.save(input)
                repository.search(input)
            }
        }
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
        player.seekTo((player.currentPosition + deltaMs).coerceAtLeast(0))
        showSeekFeedback(label)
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
    private fun downloadStreams(streams: StreamSet, quality: DownloadQuality) {
        if (!hasLegacyStoragePermission()) {
            requestLegacyStoragePermission()
            val text = getString(R.string.status_error)
            statusText.text = text
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            if (quality == DownloadQuality.AUDIO) {
                val audio = QualitySelector.selectAudio(streams.audioStreams)
                val audioUrl = audio?.url
                if (audioUrl == null) {
                    val text = getString(R.string.status_download_failed)
                    statusText.text = text
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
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
                    extension = QualitySelector.audioExtension(audio)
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
                    extension = QualitySelector.videoExtension(selected.stream)
                )
            }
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
            showDownloadQualitySheet(streams)
        }
    }

    /** Row ⋮ menu (VidMate-style): Download only, nothing else. */
    private fun showRowMenu(item: VideoItem, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_DOWNLOAD_ID, 0, getString(R.string.download))
        popup.setOnMenuItemClickListener { menuItem ->
            if (menuItem.itemId == MENU_DOWNLOAD_ID) {
                downloadRowVideo(item)
                true
            } else {
                false
            }
        }
        popup.show()
    }

    /**
     * Playback URL choice: best progressive stream first (audio included),
     * otherwise the DASH manifest (Media3 plays DASH natively with audio),
     * otherwise the first video stream as a last resort.
     */
    private fun playBestStream(streams: StreamSet) {
        // New video starts at 1× speed (v1.11.0, P0-2): Media3 keeps the
        // speed across media items.
        resetPlaybackSpeed()
        val progressive = QualitySelector.selectVideo(streams.videoStreams, DownloadQuality.P1080)
        val url = progressive?.stream?.url
            ?: streams.dashMpdUrl
            ?: streams.videoStreams.firstOrNull()?.url
            ?: return
        playerManager.playUrl(url)
    }

    /**
     * Accepts a full watch URL, a youtu.be short link, or a bare 11-character
     * video id. Anything else is treated as a search term (returns null).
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
        if (input.contains("youtube.com/watch")) {
            return input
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

    override fun onResume() {
        super.onResume()
        // Returning from the "Install unknown apps" settings screen?
        // Install the already-downloaded update at once, no re-download.
        (application as LiteTubeApp).updateManager.installPendingUpdate()
    }

    override fun onPause() {
        super.onPause()
        // Never leave the mic open while the activity is not visible:
        // clear `listening` first so the cancel's late onError is ignored.
        listening = false
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        playerManager.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        speechRecognizer = null
        playerManager.release()
    }
}
