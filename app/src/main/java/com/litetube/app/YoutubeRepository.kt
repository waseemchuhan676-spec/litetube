package com.litetube.app

import android.util.Base64
import android.util.Log
import com.litetube.app.sabr.parser.ReloadedSabrInfo
import com.litetube.app.sabr.parser.SabrClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrRequest
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrSession
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.SubtitlesStream
import org.schabi.newpipe.extractor.stream.VideoStream

/** One row in the search results list. [thumbnailUrl] is a 16:9
 *  thumbnail for the video card (v1.6.0) — the smallest 16:9 image the
 *  extractor returned (usually mqdefault.jpg, 320x180) — empty when the
 *  extractor gave none, in which case the card shows the light-grey
 *  placeholder instead. */
data class VideoItem(
    val title: String,
    val uploader: String,
    val durationSeconds: Long,
    val url: String,
    val thumbnailUrl: String = "",
    /** View count from the extractor, -1 when unknown (v1.15.21). */
    val viewCount: Long = -1,
    /** Relative upload age text ("5 days ago"), empty when unknown. */
    val uploadAge: String = "",
    /** Channel photo URL from the extractor, empty when none
     *  (v1.15.23); the row falls back to the coloured letter. */
    val uploaderAvatarUrl: String = ""
)

/** Stable video id from any YouTube URL shape (v1.15.24): the same
 *  video arrives as watch?v=, youtu.be/, /shorts/ or /live/ links
 *  from different feeds, so dedupe must key on the id, never the
 *  raw URL. Unknown shapes fall back to the trimmed URL itself. */
fun videoIdOf(url: String): String {
    val text = url.trim()
    Regex("[?&]v=([A-Za-z0-9_-]{6,})").find(text)?.let { return it.groupValues[1] }
    Regex("(?:youtu\\.be/|/shorts/|/live/|/embed/)([A-Za-z0-9_-]{6,})")
        .find(text)?.let { return it.groupValues[1] }
    return text
}

/** Drops repeats by [videoIdOf], keeping first occurrence order. */
fun dedupeVideos(items: List<VideoItem>): List<VideoItem> {
    val seen = HashSet<String>()
    return items.filter { seen.add(videoIdOf(it.url)) }
}

/** One fetched playlist page-set (v1.13.7): the videos collected
 *  plus whether the playlist continues past the batch cap. */
data class PlaylistFetchResult(
    val items: List<VideoItem>,
    /** True when the playlist has more videos than the batch cap
     *  (the caller tells the user only the first N are queued). */
    val hasMore: Boolean
)
data class StreamSet(
    val title: String,
    val uploader: String,
    val durationSeconds: Long,
    val pageUrl: String,
    val dashMpdUrl: String?,
    val videoStreams: List<VideoStream>,
    val audioStreams: List<AudioStream>,
    /** (Phase 2, v1.15.16) Direct + SABR video-only streams exactly
     *  as the extractor returned them. [videoStreams] deliberately
     *  excludes DIRECT video-only streams (playback firstOrNull
     *  semantics), which hid real 1080p/1440p/2160p DASH downloads
     *  from the quality sheet and the queue worker. Download code
     *  reads [downloadableVideoStreams] instead. */
    val videoOnlyStreams: List<VideoStream> = emptyList(),
    /** SABR streams among [videoStreams]/[audioStreams] (Phase 1):
     *  count of streams whose delivery method is SABR. The overlay
     *  shows "(sabr)" when either count is > 0; 0 means the
     *  extractor gave only direct-URL streams. */
    val sabrVideoCount: Int = 0,
    val sabrAudioCount: Int = 0,
    /** Subtitle tracks the extractor found (v1.13.0, §6b): language,
     *  format and URL per track; empty when the video has no captions. */
    val subtitles: List<SubtitlesStream> = emptyList(),
    /** Videos YouTube lists as related to this one (empty when none). */
    val relatedItems: List<VideoItem> = emptyList(),
    /** (v1.14.0) The raw extractor info this set was built from, so
     *  the player can build a SabrManifest from it (the manifest ctor
     *  takes a StreamInfo, not a StreamSet). Null for sets built
     *  without an extractor resolve (local files). */
    val streamInfo: StreamInfo? = null,
    /** (v1.14.3 Stage II, item 27) True when the set is SABR-only and
     *  the shared YoutubeSabrInfo carried no poToken at resolve time
     *  (minting failed or the WebView was unavailable). A SABR-only
     *  set has no direct-URL fallback, so the player shows an honest
     *  "token unavailable" error instead of a generic playback
     *  failure. False for mixed sets — the direct path can still play.
     *  The set stays Ready (no VideoState.Error at resolve time). */
    val sabrTokenMissing: Boolean = false,
    /** (v1.14.3 Stage II, item 29) The extractor's stream type for
     *  this set (VIDEO_STREAM, LIVE_STREAM, POST_LIVE_STREAM, ...).
     *  Field only — the SABR live exclusion in sabrSourceFor is
     *  Stage IV. Null for sets built without an extractor resolve. */
    val streamType: StreamType? = null,
    /** Real counts from the extractor; -1 / empty when unknown.
     *  Never invent a number for the player UI (v1.15.21). */
    val viewCount: Long = -1,
    val likeCount: Long = -1,
    val uploadAge: String = ""
)

sealed interface VideoState {
    data object Idle : VideoState
    data object Loading : VideoState
    data class Results(val items: List<VideoItem>) : VideoState
    data class Ready(val streams: StreamSet) : VideoState
    data class Error(val message: String) : VideoState
}

/**
 * All NewPipeExtractor access lives here, always on Dispatchers.IO
 * (every extractor call is blocking network I/O).
 * NewPipe is initialized exactly once for the whole process.
 */
class YoutubeRepository {

    private val _state = MutableStateFlow<VideoState>(VideoState.Idle)
    val state: StateFlow<VideoState> = _state.asStateFlow()

    /** Load-more session for the last tracked search/category
     *  (v1.15.24): the extractor + the next unfetched page, plus any
     *  items already fetched beyond the first batch cap. Guarded by
     *  [pagingLock] because feed fetches run on IO in parallel. */
    private val pagingLock = Any()
    private var pagingExtractor: ListExtractor<StreamInfoItem>? = null
    private var pagingNextPage: Page? = null
    private var pagingPending: List<VideoItem> = emptyList()

    init {
        synchronized(NewPipeInitLock) {
            if (!NewPipeInitLock.initialized) {
                NewPipe.init(OkHttpDownloader())
                // (Phase 1, hybrid SABR port) MWEB is the client whose
                // player response carries SABR streams
                // (serverAbrStreamingUrl + videoPlaybackUstreamerConfig
                // + poToken). tv_samsung gave direct URLs only and is
                // borrowed time; VISIONOS is retired. Direct-URL
                // playback stays as the fallback until the SABR
                // player lands (Phase 3).
                // (v1.15.0, signed config) The player client comes
                // from the active signed config (cached/remote) or
                // the baked-in default "mweb" — RemoteConfig.start()
                // in MainActivity/PlaybackService onCreate loads the
                // cached config before this runs. v1 signs mweb, so
                // this changes nothing until a later signed config
                // says otherwise; an unknown client value keeps the
                // current client (resolved in RemoteConfig).
                NewPipe.setYoutubePlayerClient(RemoteConfig.activeClient())
                RemoteConfig.markClientApplied(RemoteConfig.activeClient())
                // (Phase 1) Register the poToken resolver the fork
                // extractor calls for MWEB player requests: the
                // resolver mints the token in a WebView running
                // YouTube's BotGuard (see PoTokenGenerator). On mint
                // failure it returns an empty token (never null) so
                // getInfo() still surfaces streams.
                NewPipe.setYoutubePoTokenResolver { videoId ->
                    PoTokenGenerator.resolve(videoId)
                }
                // (v1.14.3 Stage II, reloader wiring) The playback
                // SabrClient's RELOAD hot-swap provider (Stage I
                // defined the contract: SabrClient.setInfoReloader /
                // ReloadedSabrInfo). Set once, here, so every SabrClient
                // created afterwards can hot-swap a fresh endpoint +
                // ustreamer config + poToken in place on a
                // RELOAD_PLAYER_RESPONSE instead of failing. Runs on the
                // SabrClient's IO dispatcher — never the main thread —
                // because fetchSabrInfoForReload mints a poToken
                // synchronously. Null/throw returns null, and the
                // client then throws the old reload error (Stage I).
                // The fork's reload call takes (videoId, reloadToken);
                // Stage I does not parse the RELOAD part's own token, so
                // "" is passed — the fork documents "" as "the server
                // provided none". The probe session's own reloader below
                // is unchanged.
                SabrClient.setInfoReloader { videoId ->
                    try {
                        val reloaded = YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, "")
                        val url = reloaded.serverAbrStreamingUrl?.takeIf { it.isNotBlank() }
                        val config = reloaded.videoPlaybackUstreamerConfig?.takeIf { it.isNotBlank() }
                        if (url == null || config == null) {
                            Log.w(TAG, "playback reloader: reloaded info incomplete for $videoId (url=${url != null} config=${config != null})")
                            null
                        } else {
                            val configBytes = decodeBase64UrlBytes(config)
                            if (configBytes == null) {
                                Log.w(TAG, "playback reloader: ustreamerConfig base64url decode failed for $videoId")
                                null
                            } else {
                                // The fork's YoutubeSabrInfo.poToken is
                                // already raw bytes (decoded by the
                                // extractor); null means the reload
                                // minted none — empty bytes, not a null.
                                ReloadedSabrInfo(
                                    url = url,
                                    ustreamerConfig = configBytes,
                                    poToken = reloaded.poToken ?: ByteArray(0)
                                )
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "playback reloader failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                        null
                    }
                }
                Log.i(TAG, "SabrClient playback reloader wired (fetchSabrInfoForReload)")
                NewPipeInitLock.initialized = true
            }
        }
    }

    private object NewPipeInitLock {
        var initialized: Boolean = false
    }

    suspend fun search(query: String) {
        _state.value = VideoState.Loading
        _state.value = try {
            VideoState.Results(fetchSearchItems(query, MAX_SEARCH_RESULTS, trackPaging = true))
        } catch (e: CancellationException) {
            // (v1.15.2, P0-7) A cancelled search must not surface as
            // an Error state.
            throw e
        } catch (e: Exception) {
            // (v1.14.0, G15) Log the failure: search() used to swallow
            // it with no Log call, so a search failure and a
            // video-load failure were indistinguishable in a report.
            // (v1.15.2, P0-2) Log the active player client too: the
            // search extractor runs under it. The fork's exception
            // carries no HTTP status, so there is none to log here.
            Log.e(TAG, "search failed for \"$query\": ${e.javaClass.simpleName}: ${e.message} (client=${NewPipe.getYoutubePlayerClient()})", e)
            // (v1.15.2, P0-2) Carry the exception class in the Error
            // message itself, the way loadStream does — the UI shows
            // it as the detail line under the generic error.
            VideoState.Error("${e.javaClass.simpleName}: ${e.message ?: "Search failed"}")
        }
    }

    /**
     * The search fetch itself, without touching the shared state flow:
     * initial page + following pages until [maxResults] are gathered (or
     * the pages run out). Throws on a first-page failure, exactly like
     * search() used to; callers that must not fail (the home feed) catch
     * per term. A failed next-page fetch keeps the results gathered so
     * far instead of throwing them away.
     */
    private suspend fun fetchSearchItems(
        query: String,
        maxResults: Int,
        trackPaging: Boolean = false
    ): List<VideoItem> {
        return withContext(Dispatchers.IO) {
            // (v1.15.4, P0-1) The fork's YoutubeFilters.evaluateSelectedFilters
            // throws RuntimeException("we have a problem here") when a search is
            // built with NO content filter — and the no-arg
            // getSearchExtractor(query) passes an empty filter list, so every
            // search died before any network request (the on-screen detail on
            // v1.15.3 proved it: plain RuntimeException, no HTTP status, no
            // response parsing involved). Pass the factory's default "all"
            // content filter explicitly — the exact instance registered in
            // the fork's contentFilterTypeMap, so the map lookup matches by
            // identity. Fall back to the no-arg call only if the factory
            // exposes no filter at all.
            val extractor = run {
                val groups = ServiceList.YouTube.getSearchQHFactory()
                    .getAvailableContentFilter()?.filterGroups.orEmpty()
                val defaultFilter = groups.flatMap { it.filterItems.asList() }
                    .firstOrNull { it.name == "all" } // YoutubeFilters.ALL
                    ?: groups.firstOrNull()?.filterItems?.firstOrNull()
                if (defaultFilter != null) {
                    ServiceList.YouTube.getSearchExtractor(
                        query, listOf(defaultFilter), null)
                } else {
                    ServiceList.YouTube.getSearchExtractor(query)
                }
            }
            // (v1.15.2, P0-3) Mirror fetchStreamInfo(): one retry of
            // the first page on a transient failure, with the cached
            // poToken invalidated first so the retry mints fresh.
            try {
                extractor.fetchPage()
            } catch (e: IOException) {
                PoTokenGenerator.invalidateCachedToken()
                Log.w(TAG, "fetchSearchItems: first page failed for \"$query\", retrying once: ${e.javaClass.simpleName}: ${e.message}")
                delay(1000)
                extractor.fetchPage()
            } catch (e: ExtractionException) {
                PoTokenGenerator.invalidateCachedToken()
                Log.w(TAG, "fetchSearchItems: first page failed for \"$query\", retrying once: ${e.javaClass.simpleName}: ${e.message}")
                delay(1000)
                extractor.fetchPage()
            }
            val found = mutableListOf<VideoItem>()
            val seenIds = HashSet<String>()
            var page = extractor.initialPage
            var pagesFetched = 0
            // (v1.15.24) The page after the last one we consumed, kept
            // for load-more instead of being fetched and thrown away.
            var nextUnfetched: Page? = null
            // The initial page alone often holds only a handful of videos
            // (YouTube's layout changes break single-page parsing), so keep
            // fetching following pages until we have enough or run out.
            // The page cap stops an endless walk if a page keeps coming
            // back empty but still claims a next page. Bigger batches
            // (load-more by query) get a proportionally bigger cap.
            val pageCap = MAX_SEARCH_PAGES + maxResults / 15
            while (found.size < maxResults && pagesFetched < pageCap) {
                pagesFetched++
                for (item in page.items.filterIsInstance<StreamInfoItem>()) {
                    // (v1.15.24) Dedupe by video id across pages: the
                    // same video repeats between search pages.
                    if (!seenIds.add(videoIdOf(item.url))) continue
                    found += VideoItem(
                        title = item.name,
                        uploader = item.uploaderName,
                        durationSeconds = item.duration,
                        url = item.url,
                        thumbnailUrl = cardThumbnail(item),
                        viewCount = item.viewCount,
                        uploadAge = item.textualUploadDate.orEmpty(),
                        uploaderAvatarUrl = uploaderAvatar(item)
                    )
                }
                nextUnfetched = try {
                    if (page.hasNextPage()) page.nextPage else null
                } catch (e: Exception) {
                    null
                }
                if (found.size >= maxResults) break
                val nextPage = nextUnfetched ?: break
                page = try {
                    extractor.getPage(nextPage)
                } catch (e: Exception) {
                    // (v1.14.3 Stage II, item 30) Log the swallowed
                    // next-page failure instead of silently returning
                    // a short list: the results gathered so far are
                    // still returned. (v1.15.24) The failed page is
                    // not kept for load-more; retrying it would fail
                    // the same way.
                    Log.w(TAG, "fetchSearchItems: next page failed for \"$query\": ${e.javaClass.simpleName}: ${e.message} (returning ${found.size} results so far)")
                    nextUnfetched = null
                    break
                }
                nextUnfetched = null
            }
            // (v1.14.3 Stage II, item 30) Log the empty case with the
            // pages-fetched count, so an empty search and a failed
            // search are distinguishable in a report (search() already
            // logs the exception when the fetch itself throws).
            if (found.isEmpty()) {
                Log.i(TAG, "fetchSearchItems: no results for \"$query\" after $pagesFetched page(s)")
            }
            if (trackPaging) {
                synchronized(pagingLock) {
                    @Suppress("UNCHECKED_CAST")
                    pagingExtractor =
                        extractor as ListExtractor<StreamInfoItem>
                    pagingNextPage = nextUnfetched
                    // Overflow past the batch cap is already fetched:
                    // hand it out on the next load-more, no refetch.
                    pagingPending = found.drop(maxResults)
                }
            }
            found.take(maxResults)
        }
    }

    /**
     * Next load-more batch for the last tracked search/category
     * (v1.15.24): already-fetched overflow first, then following
     * extractor pages. [excludeIds] are the video ids already on
     * screen; repeats are dropped. Empty = truly exhausted (or no
     * tracked search). Never throws: a failed page ends paging.
     */
    suspend fun searchMore(excludeIds: Set<String>): List<VideoItem> {
        return withContext(Dispatchers.IO) {
            val batch = mutableListOf<VideoItem>()
            val seen = HashSet(excludeIds)
            synchronized(pagingLock) {
                val rest = mutableListOf<VideoItem>()
                for (item in pagingPending) {
                    if (batch.size < LOAD_MORE_BATCH &&
                        seen.add(videoIdOf(item.url))
                    ) {
                        batch += item
                    } else if (videoIdOf(item.url) !in excludeIds) {
                        rest += item
                    }
                }
                pagingPending = rest
            }
            var pages = 0
            while (batch.size < LOAD_MORE_BATCH && pages < MAX_SEARCH_PAGES) {
                val extractor: ListExtractor<StreamInfoItem>?
                val next: Page?
                synchronized(pagingLock) {
                    extractor = pagingExtractor
                    next = pagingNextPage
                    pagingNextPage = null
                }
                if (extractor == null || next == null) break
                pages++
                val page = try {
                    extractor.getPage(next)
                } catch (e: Exception) {
                    Log.w(TAG, "searchMore: page failed: ${e.javaClass.simpleName}: ${e.message}")
                    break
                }
                val overflow = mutableListOf<VideoItem>()
                for (item in page.items.filterIsInstance<StreamInfoItem>()) {
                    if (!seen.add(videoIdOf(item.url))) continue
                    val video = VideoItem(
                        title = item.name,
                        uploader = item.uploaderName,
                        durationSeconds = item.duration,
                        url = item.url,
                        thumbnailUrl = cardThumbnail(item),
                        viewCount = item.viewCount,
                        uploadAge = item.textualUploadDate.orEmpty(),
                        uploaderAvatarUrl = uploaderAvatar(item)
                    )
                    if (batch.size < LOAD_MORE_BATCH) batch += video
                    else overflow += video
                }
                synchronized(pagingLock) {
                    pagingPending = overflow + pagingPending
                    pagingNextPage = try {
                        if (page.hasNextPage()) page.nextPage else null
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            batch
        }
    }

    /** True while the tracked search still has unfetched pages or
     *  fetched overflow waiting (v1.15.24). */
    fun hasSearchMore(): Boolean = synchronized(pagingLock) {
        pagingPending.isNotEmpty() || pagingNextPage != null
    }

    /**
     * Load-more by a fresh query (v1.15.24): home-feed and related
     * endless scroll. Fetches a deep batch for [query] and returns
     * only videos whose id is not in [excludeIds]. Never throws.
     */
    suspend fun fetchMoreByQuery(
        query: String,
        excludeIds: Set<String>,
        deep: Int = 60
    ): List<VideoItem> {
        return try {
            fetchSearchItems(query, deep)
                .filter { videoIdOf(it.url) !in excludeIds }
                .take(LOAD_MORE_BATCH)
        } catch (e: Exception) {
            Log.w(TAG, "fetchMoreByQuery failed for \"$query\": ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    /**
     * Personalized home feed (v1.4.0): videos related to the user's OWN
     * searches, not generic live videos. The caller passes the saved
     * recent searches (newest first); the most recent terms are searched
     * (a few results each), merged in term order and deduped by video
     * URL. A term whose fetch fails is skipped, never crashing the feed;
     * an empty result here means the caller falls back (to the live
     * kiosk feed when there is no history, to the idle text otherwise).
     * Parallel fetches (v1.13.2, Issue 1): the old loop ran the terms
     * one after another — up to 12 sequential round trips on a cold
     * start. Three concurrent searches are still light on 1 GB TVs and
     * slow connections, and the wall-clock wait drops to the slowest
     * single term instead of the sum.
     */
    suspend fun loadPersonalizedFeed(terms: List<String>): List<VideoItem> = coroutineScope {
        val deferred = terms.take(MAX_FEED_TERMS).map { term ->
            async(Dispatchers.IO) {
                try {
                    fetchSearchItems(term, MAX_PERSONALIZED_PER_TERM)
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }
        val seen = LinkedHashSet<String>()
        val merged = mutableListOf<VideoItem>()
        for (deferredItems in deferred) {
            for (item in deferredItems.await()) {
                if (merged.size >= MAX_HOME_FEED_ITEMS) break
                if (seen.add(videoIdOf(item.url))) merged += item
            }
            if (merged.size >= MAX_HOME_FEED_ITEMS) break
        }
        merged.take(MAX_HOME_FEED_ITEMS)
    }

    /**
     * Home feed (v1.3.0): YouTube's suggested videos for the app's home
     * screen, so the main page is not empty like VidMate/YouTube.
     *
     * API (NewPipeExtractor v0.26.5, read from the extractor's own source
     * at that tag): ServiceList.YouTube.getKioskList() returns a KioskList;
     * KioskList.getDefaultKioskExtractor() returns the default kiosk's
     * extractor (KioskExtractor extends ListExtractor, so fetchPage() and
     * initialPage work exactly like the search extractor). NOTE — the
     * default kiosk is NOT "Trending": YoutubeService.getKioskList()
     * registers Trending as deprecated ("removed from the interface of
     * YouTube since July 21, 2025") and calls
     * setDefaultKiosk(YoutubeLiveLinkHandlerFactory.KIOSK_ID) — i.e. the
     * default feed is the currently-live videos (KIOSK_ID = "live"). The
     * old "Trending" kiosk is therefore NOT used; using the default keeps
     * the feed working whatever YouTube's default kiosk is. There is no
     * getKioskExtractorById() in v0.26.5 (the method is getExtractorById).
     *
     * Returns an empty list on any failure (no network, YouTube blocks
     * it, empty kiosk): the caller falls back to the idle text, never
     * an error state. Only the initial page is fetched — light enough
     * for 1 GB TVs, and the list is capped like search results.
     */
    suspend fun loadHomeFeed(): List<VideoItem> {
        return try {
            withContext(Dispatchers.IO) {
                val extractor = ServiceList.YouTube.getKioskList()
                    .getDefaultKioskExtractor()
                    ?: return@withContext emptyList()
                extractor.fetchPage()
                dedupeVideos(extractor.initialPage.items
                    .filterIsInstance<StreamInfoItem>()
                    .take(MAX_HOME_FEED_ITEMS)
                    .map { item ->
                        VideoItem(
                            title = item.name,
                            uploader = item.uploaderName,
                            durationSeconds = item.duration,
                            url = item.url,
                            thumbnailUrl = cardThumbnail(item),
                            viewCount = item.viewCount,
                            uploadAge = item.textualUploadDate.orEmpty(),
                            uploaderAvatarUrl = uploaderAvatar(item)
                        )
                    })
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Resolves a list item's page URL to its streams WITHOUT touching the
     * shared state flow, so a row Download never starts playback or
     * changes what the screen shows. Returns null when resolution fails.
     * Only the streams are needed here (related items are left empty).
     */
    suspend fun resolveStream(pageUrl: String): StreamSet? {
        return try {
            val info = fetchWithLadder(pageUrl)
            buildStreamSet(info, pageUrl)
        } catch (e: Exception) {
            // v1.13.9: log the real cause — the caller only ever saw
            // a null, so no report was ever diagnosable.
            Log.e(TAG, "resolveStream failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
    }

    /** StreamSet from extractor info (shared by resolve paths). */
    private fun buildStreamSet(info: StreamInfo, pageUrl: String): StreamSet {
            // (v1.13.13) Log the stream counts — a phone test proves
            // whether the extractor returned anything at all.
            // (Phase 1) Also log the SABR breakdown so the phone test
            // proves the MWEB client returned SABR streams.
            // (v1.15.1) Merge the SABR video-only streams in (see
            // mergeSabrVideoOnly): they carry no URL, so every
            // direct-URL branch still skips them. The videoOnly count
            // in this log line is the diagnostic: video=0 with
            // videoOnly>0 means the extractor gave video that this
            // merge restores; video=0 with videoOnly=0 means the
            // extractor gave no video.
            val videoStreams = mergeSabrVideoOnly(info)
            Log.i(TAG, "resolveStream client=${NewPipe.getYoutubePlayerClient()} video=${videoStreams.size} videoOnly=${info.videoOnlyStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"} sabr=${sabrSummary(videoStreams, info.audioStreams)}")
            // (v1.14.3 Stage II, item 27) SABR-only set with no
            // resolve-time poToken: flag it (WARN with the videoId)
            // so the player can show an honest "token unavailable"
            // error; the set itself still resolves normally.
            val tokenMissingVideoId = sabrTokenMissingVideoId(info, pageUrl)
            if (tokenMissingVideoId != null) {
                Log.w(TAG, "resolveStream: SABR-only set with missing poToken for videoId=$tokenMissingVideoId (pageUrl=$pageUrl)")
            }
            return StreamSet(
                title = info.name,
                uploader = info.uploaderName,
                durationSeconds = info.duration,
                pageUrl = pageUrl,
                // (v1.13.12) The extractor returns "" (not null) when
                // no DASH manifest exists; "" is non-null, so
                // playbackSourceFor() handed ExoPlayer an empty URL
                // ("Malformed URL", code 1004). Map blank to null so
                // the merged-pair branch is reachable.
                dashMpdUrl = info.dashMpdUrl.takeIf { it.isNotBlank() },
                videoStreams = videoStreams,
                audioStreams = info.audioStreams,
                videoOnlyStreams = info.videoOnlyStreams.orEmpty(),
                sabrVideoCount = videoStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                sabrAudioCount = info.audioStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                subtitles = info.subtitles.orEmpty(),
                streamInfo = info,
                sabrTokenMissing = tokenMissingVideoId != null,
                streamType = info.streamType
            )
    }

    /** (v1.15.25) Fresh re-resolve for a failed download: start at
     *  the NEXT ladder client (attempt 1 = second client, wrapping)
     *  so the retry gets URLs minted by a different client, then
     *  fall through the rest of the ladder. Null when all fail. */
    suspend fun resolveStreamFresh(pageUrl: String, attempt: Int): StreamSet? {
        val clients = RemoteConfig.ladderClients()
        if (clients.isEmpty()) return resolveStream(pageUrl)
        val previous = NewPipe.getYoutubePlayerClient()
        var sabrOnly: StreamInfo? = null
        try {
            for (i in clients.indices) {
                val client = clients[(attempt + i) % clients.size]
                try {
                    NewPipe.setYoutubePlayerClient(client)
                    val info = fetchStreamInfo(pageUrl)
                    val hasDirect = (info.videoStreams + info.videoOnlyStreams +
                        info.audioStreams).any {
                        it.deliveryMethod != DeliveryMethod.SABR &&
                            !it.url.isNullOrBlank()
                    }
                    Log.i(TAG, "download re-resolve client=$client direct=$hasDirect")
                    if (hasDirect) return buildStreamSet(info, pageUrl)
                    if (sabrOnly == null) sabrOnly = info
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "download re-resolve $client failed: ${e.message}")
                }
            }
        } finally {
            NewPipe.setYoutubePlayerClient(previous)
        }
        return sabrOnly?.let { buildStreamSet(it, pageUrl) }
    }

    /**
     * Playlist videos (v1.13.0, §5; full pagination in v1.13.7):
     * the whole YouTube playlist as VideoItems, walking the
     * extractor's pages exactly like [fetchSearchItems] does —
     * initial page, then each next page until the batch cap or the
     * pages run out. Returns null when the URL is not a playlist or
     * the first page fails; a failed later page keeps the videos
     * gathered so far instead of throwing them away. [hasMore] is
     * true when the playlist continues past the cap, so the caller
     * can say so honestly instead of silently dropping videos.
     *
     * API (NewPipeExtractor v0.27.1, verified against the
     * extractor source at that tag): StreamingService
     * .getPlaylistExtractor(String) returns a PlaylistExtractor
     * (a ListExtractor, so fetchPage() / initialPage / getPage()
     * work exactly like the search extractor's).
     */
    suspend fun getPlaylistItems(playlistUrl: String): PlaylistFetchResult? {
        return try {
            withContext(Dispatchers.IO) {
                val extractor = ServiceList.YouTube.getPlaylistExtractor(playlistUrl)
                extractor.fetchPage()
                val found = mutableListOf<VideoItem>()
                var page = extractor.initialPage
                var pagesFetched = 0
                var hasMore = false
                while (found.size < MAX_PLAYLIST_BATCH_ITEMS &&
                    pagesFetched < MAX_PLAYLIST_PAGES
                ) {
                    pagesFetched++
                    val pageItems = page.items.filterIsInstance<StreamInfoItem>()
                    var consumed = 0
                    for (item in pageItems) {
                        if (found.size >= MAX_PLAYLIST_BATCH_ITEMS) break
                        found += VideoItem(
                            title = item.name,
                            uploader = item.uploaderName,
                            durationSeconds = item.duration,
                            url = item.url,
                            thumbnailUrl = cardThumbnail(item),
                            viewCount = item.viewCount,
                            uploadAge = item.textualUploadDate.orEmpty(),
                            uploaderAvatarUrl = uploaderAvatar(item)
                        )
                        consumed++
                    }
                    if (found.size >= MAX_PLAYLIST_BATCH_ITEMS) {
                        // Stopped at the cap: more remain when this
                        // page still had uncollected items or a
                        // next page exists.
                        hasMore = consumed < pageItems.size || hasNextPage(page)
                        break
                    }
                    val nextPage = try {
                        if (page.hasNextPage()) page.nextPage else null
                    } catch (e: Exception) {
                        null
                    } ?: break
                    page = try {
                        extractor.getPage(nextPage)
                    } catch (e: Exception) {
                        // A failed next-page fetch must not throw
                        // away the videos already gathered.
                        break
                    }
                }
                // Page cap hit while a next page still exists: the
                // playlist continues past what was fetched.
                if (!hasMore && pagesFetched >= MAX_PLAYLIST_PAGES) {
                    hasMore = hasNextPage(page)
                }
                PlaylistFetchResult(found, hasMore)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Whether [page] claims a next page — never throws. */
    private fun hasNextPage(page: org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage<StreamInfoItem>): Boolean {
        return try {
            page.hasNextPage()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * YouTube's autocomplete keywords for [query] — what other apps show
     * under the search bar while typing. Returns an empty list when the
     * service has no suggestion extractor or the request fails; callers
     * treat that as "no suggestions", never as an error.
     *
     * API (NewPipeExtractor, stable for years and used by the NewPipe app
     * itself): StreamingService.getSuggestionExtractor() returns a
     * SuggestionExtractor (nullable); SuggestionExtractor.suggestionList(query)
     * returns List<String>.
     */
    suspend fun suggestions(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        return try {
            withContext(Dispatchers.IO) {
                ServiceList.YouTube.getSuggestionExtractor()
                    ?.suggestionList(query)
                    .orEmpty()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Resolve [pageUrl] to its [StreamInfo], retrying ONCE on a
     * transient I/O failure (v1.13.9): a single dropped packet or a
     * slow read during resolution used to be an instant error screen —
     * the player already retries once on transient errors, the resolve
     * path never did. (v1.13.12) Extractor/parsing failures are
     * retried once too — they can be transient server-side.
     */
    private suspend fun fetchStreamInfo(pageUrl: String): StreamInfo {
        return try {
            withContext(Dispatchers.IO) {
                StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
            }
        } catch (e: IOException) {
            // (v1.14.3 Stage II, item 28) Invalidate the cached token
            // FIRST so the retry mints fresh instead of reusing the
            // token the failed request used.
            PoTokenGenerator.invalidateCachedToken()
            Log.w(TAG, "fetchStreamInfo: transient failure for $pageUrl, cached poToken invalidated, retrying once: ${e.javaClass.simpleName}: ${e.message}")
            delay(1000)
            val retried = withContext(Dispatchers.IO) {
                StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
            }
            Log.i(TAG, "fetchStreamInfo: retry used fresh poToken=${PoTokenGenerator.getCachedWebClientPoToken().isNotEmpty()} for $pageUrl")
            retried
        } catch (e: ExtractionException) {
            // (v1.13.12) Extraction/parsing failures can also be
            // transient server-side — retry once the same way.
            // ParsingException is a subclass of ExtractionException,
            // so it is covered here.
            // (v1.14.3 Stage II, item 28) Invalidate the cached token
            // FIRST, same as the transient-failure retry above.
            PoTokenGenerator.invalidateCachedToken()
            Log.w(TAG, "fetchStreamInfo: extractor failure for $pageUrl, cached poToken invalidated, retrying once: ${e.javaClass.simpleName}: ${e.message}")
            delay(1000)
            val retried = withContext(Dispatchers.IO) {
                StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
            }
            Log.i(TAG, "fetchStreamInfo: retry used fresh poToken=${PoTokenGenerator.getCachedWebClientPoToken().isNotEmpty()} for $pageUrl")
            retried
        }
    }

    /**
     * (v1.15.13) Resolve once through an alternate player client
     * (visionos = direct URLs, no PO token), then restore the
     * configured client. Used when SABR attestation is refused even
     * after a fresh-minter refresh, so playback still proceeds.
     */
    suspend fun loadStreamWithClient(pageUrl: String, client: String) {
        val previous = NewPipe.getYoutubePlayerClient()
        try {
            NewPipe.setYoutubePlayerClient(client)
            Log.i(TAG, "loadStreamWithClient: $previous -> $client for $pageUrl")
            loadStream(pageUrl)
        } finally {
            NewPipe.setYoutubePlayerClient(previous)
            Log.i(TAG, "loadStreamWithClient: restored client=$previous")
        }
    }

    /** (v1.15.18 ladder) Direct-URL clients first; accept first resolve
     *  with direct (non-SABR) URLs. SABR-only/failed fall through, mweb last.
     *  SABR-only kept as last resort. */
    private suspend fun fetchWithLadder(pageUrl: String): StreamInfo {
        val previous = NewPipe.getYoutubePlayerClient()
        var sabrOnly: StreamInfo? = null
        var lastError: Exception? = null
        try {
            for (client in RemoteConfig.ladderClients()) {
                try {
                    NewPipe.setYoutubePlayerClient(client)
                    val info = fetchStreamInfo(pageUrl)
                    val hasDirect = (info.videoStreams + info.videoOnlyStreams + info.audioStreams)
                        .any { it.deliveryMethod != DeliveryMethod.SABR && !it.url.isNullOrBlank() }
                    Log.i(TAG, "ladder client=$client direct=$hasDirect for $pageUrl")
                    if (hasDirect) return info
                    if (sabrOnly == null) sabrOnly = info
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "ladder client=$client failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        } finally { NewPipe.setYoutubePlayerClient(previous) }
        return sabrOnly ?: throw (lastError ?: IllegalStateException("ladder: no client resolved $pageUrl"))
    }

    suspend fun loadStream(pageUrl: String) {
        _state.value = VideoState.Loading
        _state.value = try {
            val info = fetchWithLadder(pageUrl)
            // (v1.13.13) Log the stream counts — a phone test proves
            // whether the extractor returned anything at all.
            // (Phase 1) Also log the SABR breakdown so the phone test
            // proves the MWEB client returned SABR streams.
            // (v1.15.1) Merge the SABR video-only streams in here too
            // (see mergeSabrVideoOnly).
            val videoStreams = mergeSabrVideoOnly(info)
            Log.i(TAG, "loadStream client=${NewPipe.getYoutubePlayerClient()} video=${videoStreams.size} videoOnly=${info.videoOnlyStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"} sabr=${sabrSummary(videoStreams, info.audioStreams)}")
            // (v1.14.3 Stage II, item 27) SABR-only set with no
            // resolve-time poToken: flag it (WARN with the videoId).
            // The state stays Ready — no VideoState.Error here; the
            // player shows the honest "token unavailable" error when
            // it would otherwise attempt the SABR source.
            val tokenMissingVideoId = sabrTokenMissingVideoId(info, pageUrl)
            if (tokenMissingVideoId != null) {
                Log.w(TAG, "loadStream: SABR-only set with missing poToken for videoId=$tokenMissingVideoId (pageUrl=$pageUrl)")
            }
            val streamSet = StreamSet(
                    title = info.name,
                    uploader = info.uploaderName,
                    durationSeconds = info.duration,
                    pageUrl = pageUrl,
                    // (v1.13.12) The extractor returns "" (not null) when
                    // no DASH manifest exists; "" is non-null, so
                    // playbackSourceFor() handed ExoPlayer an empty URL
                    // ("Malformed URL", code 1004). Map blank to null so
                    // the merged-pair branch is reachable.
                    dashMpdUrl = info.dashMpdUrl.takeIf { it.isNotBlank() },
                    videoStreams = videoStreams,
                    audioStreams = info.audioStreams,
                    videoOnlyStreams = info.videoOnlyStreams.orEmpty(),
                    sabrVideoCount = videoStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                    sabrAudioCount = info.audioStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                    subtitles = info.subtitles.orEmpty(),
                    relatedItems = dedupeVideos(info.relatedItems.orEmpty()
                        .filterIsInstance<StreamInfoItem>()
                        .filter { videoIdOf(it.url) != videoIdOf(pageUrl) }
                        .take(MAX_RELATED_ITEMS)
                        .map { item ->
                            VideoItem(
                                title = item.name,
                                uploader = item.uploaderName,
                                durationSeconds = item.duration,
                                url = item.url,
                                thumbnailUrl = cardThumbnail(item),
                                viewCount = item.viewCount,
                                uploadAge = item.textualUploadDate.orEmpty(),
                                uploaderAvatarUrl = uploaderAvatar(item)
                            )
                        }),
                    streamInfo = info,
                    sabrTokenMissing = tokenMissingVideoId != null,
                    streamType = info.streamType,
                    viewCount = info.viewCount,
                    likeCount = info.likeCount,
                    uploadAge = info.textualUploadDate.orEmpty()
                )
            // (Phase 1) SABR session probe — fire-and-forget, so the
            // Ready state is not delayed. Runs once per video.
            // (v1.15.18) Diagnostic SABR probe disabled: it competed with
            // playback for bandwidth/CPU on every SABR video.
            // probeSabrSessionAsync(streamSet)
            VideoState.Ready(streamSet)
        } catch (e: CancellationException) {
            // (v1.15.2, P0-7) A cancelled load (user closed the player
            // while resolving) must not surface as an Error state.
            throw e
        } catch (e: Exception) {
            // v1.13.9: log the real cause — the UI only ever showed the
            // generic "Check your connection" string, so no report was
            // ever diagnosable.
            Log.e(TAG, "loadStream failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
            VideoState.Error("${e.javaClass.simpleName}: ${e.message ?: "Could not load this video"}")
        }
    }

    /**
     * (v1.14.3 Stage II, item 27) The videoId when [info] is a
     * SABR-only set whose shared YoutubeSabrInfo carries no poToken
     * (the sabrSummary "info=missing" case, empty poToken), else null.
     * SABR-only means every stream uses the SABR delivery method — a
     * mixed set is not flagged, because the direct-URL path can still
     * play. The returned id is the shared info's videoId, or [pageUrl]
     * when no SABR stream carries an info at all. Never throws.
     */
    private fun sabrTokenMissingVideoId(info: StreamInfo, pageUrl: String): String? {
        return try {
            // (v1.15.3, P1-1) Include videoOnlyStreams: a SABR video
            // that is video-only carries the shared info, and a set
            // whose audio is direct-URL would otherwise look like it
            // has no SABR info at all.
            val all = info.videoStreams + info.audioStreams + info.videoOnlyStreams.orEmpty()
            if (all.isEmpty()) return null
            if (!all.all { it.deliveryMethod == DeliveryMethod.SABR }) return null
            val sabrInfo = all.mapNotNull { it.deliveryMethodInfo as? YoutubeSabrInfo }.firstOrNull()
            if (sabrInfo?.poToken?.isEmpty() ?: true) sabrInfo?.videoId ?: pageUrl else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * (v1.14.3 Stage II, reloader wiring) Base64url-decodes [value]
     * into raw bytes, pad-first (fork padBase64 style — the same
     * decoding Stage I's SabrClient.decodePoTokenBytes uses for
     * poTokens). Returns null on decode failure instead of falling
     * back to UTF-8 bytes: a ustreamer config is protobuf, so garbage
     * bytes would fail later with a confusing error — the reloader
     * returns null and the reload fails honestly instead.
     */
    private fun decodeBase64UrlBytes(value: String): ByteArray? {
        val cleaned = value.trim()
        return try {
            val remainder = cleaned.length % 4
            val padded = if (remainder == 0) cleaned else cleaned + "=".repeat(4 - remainder)
            Base64.decode(padded, Base64.URL_SAFE)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * SABR diagnostics (Phase 1): how many of the given streams use
     * the SABR delivery method, and whether a SABR stream carries a
     * usable YoutubeSabrInfo (serverAbrStreamingUrl + poToken).
     * Returns "none" when no stream is SABR. Never throws.
     */
    private fun sabrSummary(video: List<VideoStream>, audio: List<AudioStream>): String {
        return try {
            val sabr = (video + audio).filter { it.deliveryMethod == DeliveryMethod.SABR }
            if (sabr.isEmpty()) return "none"
            val info = sabr.firstNotNullOfOrNull { it.deliveryMethodInfo as? YoutubeSabrInfo }
            val usable = info != null && !info.serverAbrStreamingUrl.isNullOrBlank() &&
                info.poToken?.isNotEmpty() == true
            "count=${sabr.size} info=${if (usable) "usable" else "missing"}"
        } catch (e: Exception) {
            "unknown"
        }
    }

    /**
     * SABR session probe (Phase 1, diagnostics only — NOT playback):
     * fire-and-forget, once per video. Creates a YoutubeSabrSession
     * from the first SABR stream's info, sets the poToken, and sends
     * one preparation request (first video + first audio format) to
     * prove the session returns timelines + init segments. Logs the
     * segment count, backoff, deferral, protection status, the first
     * segment bytes (hex, first 16 bytes only) and a per-segment
     * summary. No data is retained and nothing is wired into the
     * player; playback branches are untouched.
     *
     * (v1.14.3 Stage II, item 31) This probes the fork's
     * YoutubeSabrSession, NOT the SabrClient that plays — a green
     * probe does not prove the playback path.
     */
    private var probedSabrPageUrl: String? = null

    private fun probeSabrSessionAsync(streams: StreamSet) {
        if (probedSabrPageUrl == streams.pageUrl) return
        probedSabrPageUrl = streams.pageUrl
        CoroutineScope(Dispatchers.IO).launch {
            probeSabrSession(streams)
        }
    }

    private suspend fun probeSabrSession(streams: StreamSet) {
        withContext(Dispatchers.IO) {
            try {
                val sabrVideo = streams.videoStreams.firstOrNull { it.deliveryMethod == DeliveryMethod.SABR }
                val sabrAudio = streams.audioStreams.firstOrNull { it.deliveryMethod == DeliveryMethod.SABR }
                val info = (sabrVideo?.deliveryMethodInfo as? YoutubeSabrInfo)
                    ?: (sabrAudio?.deliveryMethodInfo as? YoutubeSabrInfo)
                if (info == null) {
                    Log.i(TAG, "probeSabr: no YoutubeSabrInfo for ${streams.pageUrl}")
                    return@withContext
                }
                val token = info.poToken
                if (token == null || token.isEmpty()) {
                    Log.w(TAG, "probeSabr: SabrInfo has no poToken (minting failed or empty) videoId=${info.videoId}")
                    return@withContext
                }
                val videoFormat = info.formats.firstOrNull { it.isVideo }
                val audioFormat = info.formats.firstOrNull { it.isAudio }
                val chosen = listOfNotNull(videoFormat, audioFormat)
                if (chosen.isEmpty()) {
                    Log.w(TAG, "probeSabr: SabrInfo has no formats videoId=${info.videoId}")
                    return@withContext
                }
                val session = YoutubeSabrSession(info)
                session.setPoToken(token)
                // (v1.14.0) Real reloader: on a RELOAD_PLAYER_RESPONSE
                // control part the session re-extracts a fresh
                // YoutubeSabrInfo (new streaming URL, ustreamer config
                // and poToken) for the same video and hot-swaps it in,
                // so the session resumes in place. It runs on the
                // session's request thread — never the main thread —
                // because it mints a poToken synchronously. A soft
                // failure returns null (the session then throws
                // SabrReloadException) instead of throwing here.
                session.setInfoReloader { videoId, reloadToken ->
                    try {
                        YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, reloadToken)
                    } catch (e: Exception) {
                        Log.w(TAG, "probeSabr reloader failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                        null
                    }
                }
                val seen = mutableListOf<String>()
                var firstBytes = ""
                val result = session.requestOnce(YoutubeSabrRequest.preparation(0L, chosen)) { segment ->
                    val header = segment.header
                    val data = segment.data
                    if (firstBytes.isEmpty() && data != null && data.isNotEmpty()) {
                        firstBytes = data.take(16).joinToString("") { "%02x".format(it) }
                    }
                    seen.add("itag=${header.itag} init=${header.isInitSegment} seq=${header.sequenceNumber} len=${segment.length}")
                }
                // (v1.14.3 Stage II, item 31) Session probe only: the
                // log name says so — this is the fork's
                // YoutubeSabrSession, NOT the SabrClient that plays,
                // so a green probe does not prove the playback path.
                Log.i(TAG, "probeSabr(session): videoId=${info.videoId} segments=${result.segmentCount} backoffMs=${result.backoffMs} deferred=${result.isDeferred} protection=${result.protectionStatus} firstBytes=$firstBytes parts=[${seen.joinToString("; ")}]")
            } catch (e: Exception) {
                Log.e(TAG, "probeSabr failed: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    /**
     * The card thumbnail for a video (v1.6.0): the fork's InfoItem
     * carries a single thumbnail URL (thumbnailUrl), so return it
     * when present. Empty when the extractor gave no thumbnail at
     * all (the card then shows the placeholder). Never throws.
     */
    /** Channel photo URL (v1.15.23), empty when the extractor
     *  gave none — the row then shows the coloured letter. */
    private fun uploaderAvatar(item: StreamInfoItem): String {
        return try {
            item.uploaderAvatarUrl?.takeIf { it.isNotBlank() } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    private fun cardThumbnail(item: StreamInfoItem): String {
        return try {
            item.thumbnailUrl?.takeIf { it.isNotBlank() } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    companion object {
        private const val TAG = "YoutubeRepository"
        /** How many search results to gather (initial page + next pages). */
        private const val MAX_SEARCH_RESULTS = 30
        /** One endless-scroll batch (v1.15.24). */
        private const val LOAD_MORE_BATCH = 20
        /** Page-fetch cap for one search, so an empty-but-paged result set
         *  cannot loop forever. Initial page + up to 3 following pages. */
        private const val MAX_SEARCH_PAGES = 4
        /** How many related videos to keep for one loaded video. */
        private const val MAX_RELATED_ITEMS = 20
        /** How many videos the home feed shows (initial kiosk page only). */
        private const val MAX_HOME_FEED_ITEMS = 20
        /** How many of the user's most recent search terms the
         *  personalized home feed is built from. */
        private const val MAX_FEED_TERMS = 3
        /** How many videos each feed term contributes at most. */
        private const val MAX_PERSONALIZED_PER_TERM = 8
        /** How many videos one playlist batch holds at most
         *  (v1.13.7): matches the queue cap, so a whole batch can
         *  actually be queued; a playlist's first page alone
         *  already holds up to ~100 videos. */
        private const val MAX_PLAYLIST_BATCH_ITEMS = 100
        /** Page-fetch cap for one playlist, so an endless
         *  next-page chain cannot loop forever. Initial page + up
         *  to 9 following pages. */
        private const val MAX_PLAYLIST_PAGES = 10
    }
}

/**
 * (v1.15.1, P1-48) Merge the fork's SABR video-only streams into the
 * playback video list: the fork puts SABR video streams in
 * StreamInfo.videoOnlyStreams, never videoStreams, so a SABR-only
 * video resolved as video=0. Direct video-only streams are NOT
 * merged: their URLs would change firstOrNull() and the download
 * sheet's DASH rows. Pure — unit-tested.
 */
internal fun mergeSabrVideoOnly(info: StreamInfo): List<VideoStream> =
    info.videoStreams +
        info.videoOnlyStreams.filter { it.deliveryMethod == DeliveryMethod.SABR }

/**
 * (v1.14.0) The shared [YoutubeSabrInfo] attached to the SABR
 * streams of [streams] — the fork attaches the same instance to
 * every SABR stream, so the first one found wins — or null when no
 * SABR stream carries one. Shared by the Activity (video SABR
 * source) and PlaybackService (audio-only SABR source).
 */
internal fun sabrInfoOf(streams: StreamSet): YoutubeSabrInfo? =
    (streams.videoStreams + streams.audioStreams).asSequence()
        .filter { it.deliveryMethod == DeliveryMethod.SABR }
        .mapNotNull { it.deliveryMethodInfo as? YoutubeSabrInfo }
        .firstOrNull()

/**
 * (Phase 2, v1.15.16) Every video stream a download may pick from:
 * progressive + SABR-merged ([StreamSet.videoStreams]) plus the
 * direct video-only DASH streams mergeSabrVideoOnly keeps out of
 * playback. De-duplicated by itag + delivery + URL so the SABR
 * video-only streams present in both lists appear once.
 */
internal fun StreamSet.downloadableVideoStreams(): List<VideoStream> =
    (videoStreams + videoOnlyStreams).distinctBy {
        "${it.itag}|${it.deliveryMethod}|${it.url.orEmpty()}"
    }
