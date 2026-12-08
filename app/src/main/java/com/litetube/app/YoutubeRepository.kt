package com.litetube.app

import android.util.Log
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
import org.schabi.newpipe.extractor.NewPipe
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
    val thumbnailUrl: String = ""
)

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
    val streamInfo: StreamInfo? = null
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
                NewPipe.setYoutubePlayerClient("mweb")
                // (Phase 1) Register the poToken resolver the fork
                // extractor calls for MWEB player requests: the
                // resolver mints the token in a WebView running
                // YouTube's BotGuard (see PoTokenGenerator). On mint
                // failure it returns an empty token (never null) so
                // getInfo() still surfaces streams.
                NewPipe.setYoutubePoTokenResolver { videoId ->
                    PoTokenGenerator.resolve(videoId)
                }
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
            VideoState.Results(fetchSearchItems(query, MAX_SEARCH_RESULTS))
        } catch (e: Exception) {
            // (v1.14.0, G15) Log the failure: search() used to swallow
            // it with no Log call, so a search failure and a
            // video-load failure were indistinguishable in a report.
            Log.e(TAG, "search failed for \"$query\": ${e.javaClass.simpleName}: ${e.message}", e)
            VideoState.Error(e.message ?: "Search failed")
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
    private suspend fun fetchSearchItems(query: String, maxResults: Int): List<VideoItem> {
        return withContext(Dispatchers.IO) {
            val extractor = ServiceList.YouTube.getSearchExtractor(query)
            extractor.fetchPage()
            val found = mutableListOf<VideoItem>()
            var page = extractor.initialPage
            var pagesFetched = 0
            // The initial page alone often holds only a handful of videos
            // (YouTube's layout changes break single-page parsing), so keep
            // fetching following pages until we have enough or run out.
            // The page cap stops an endless walk if a page keeps coming
            // back empty but still claims a next page.
            while (found.size < maxResults && pagesFetched < MAX_SEARCH_PAGES) {
                pagesFetched++
                found += page.items
                    .filterIsInstance<StreamInfoItem>()
                    .map { item ->
                        VideoItem(
                            title = item.name,
                            uploader = item.uploaderName,
                            durationSeconds = item.duration,
                            url = item.url,
                            thumbnailUrl = cardThumbnail(item)
                        )
                    }
                val nextPage = try {
                    if (page.hasNextPage()) page.nextPage else null
                } catch (e: Exception) {
                    null
                } ?: break
                page = try {
                    extractor.getPage(nextPage)
                } catch (e: Exception) {
                    // A failed next-page fetch must not throw away the
                    // results already gathered: stop here and return them.
                    break
                }
            }
            found.take(maxResults)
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
                if (seen.add(item.url)) merged += item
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
                extractor.initialPage.items
                    .filterIsInstance<StreamInfoItem>()
                    .take(MAX_HOME_FEED_ITEMS)
                    .map { item ->
                        VideoItem(
                            title = item.name,
                            uploader = item.uploaderName,
                            durationSeconds = item.duration,
                            url = item.url,
                            thumbnailUrl = cardThumbnail(item)
                        )
                    }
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
            val info = fetchStreamInfo(pageUrl)
            // (v1.13.13) Log the stream counts — a phone test proves
            // whether the extractor returned anything at all.
            // (Phase 1) Also log the SABR breakdown so the phone test
            // proves the MWEB client returned SABR streams.
            Log.i(TAG, "resolveStream client=${NewPipe.getYoutubePlayerClient()} video=${info.videoStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${info.videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"} sabr=${sabrSummary(info.videoStreams, info.audioStreams)}")
            StreamSet(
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
                videoStreams = info.videoStreams,
                audioStreams = info.audioStreams,
                sabrVideoCount = info.videoStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                sabrAudioCount = info.audioStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                subtitles = info.subtitles.orEmpty(),
                streamInfo = info
            )
        } catch (e: Exception) {
            // v1.13.9: log the real cause — the caller only ever saw
            // a null, so no report was ever diagnosable.
            Log.e(TAG, "resolveStream failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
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
                            thumbnailUrl = cardThumbnail(item)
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
            Log.w(TAG, "fetchStreamInfo: transient failure for $pageUrl, retrying once: ${e.javaClass.simpleName}: ${e.message}")
            delay(1000)
            withContext(Dispatchers.IO) {
                StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
            }
        } catch (e: ExtractionException) {
            // (v1.13.12) Extraction/parsing failures can also be
            // transient server-side — retry once the same way.
            // ParsingException is a subclass of ExtractionException,
            // so it is covered here.
            Log.w(TAG, "fetchStreamInfo: extractor failure for $pageUrl, retrying once: ${e.javaClass.simpleName}: ${e.message}")
            delay(1000)
            withContext(Dispatchers.IO) {
                StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
            }
        }
    }

    suspend fun loadStream(pageUrl: String) {
        _state.value = VideoState.Loading
        _state.value = try {
            val info = fetchStreamInfo(pageUrl)
            // (v1.13.13) Log the stream counts — a phone test proves
            // whether the extractor returned anything at all.
            // (Phase 1) Also log the SABR breakdown so the phone test
            // proves the MWEB client returned SABR streams.
            Log.i(TAG, "loadStream client=${NewPipe.getYoutubePlayerClient()} video=${info.videoStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${info.videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"} sabr=${sabrSummary(info.videoStreams, info.audioStreams)}")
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
                    videoStreams = info.videoStreams,
                    audioStreams = info.audioStreams,
                    sabrVideoCount = info.videoStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                    sabrAudioCount = info.audioStreams.count { it.deliveryMethod == DeliveryMethod.SABR },
                    subtitles = info.subtitles.orEmpty(),
                    relatedItems = info.relatedItems.orEmpty()
                        .filterIsInstance<StreamInfoItem>()
                        .take(MAX_RELATED_ITEMS)
                        .map { item ->
                            VideoItem(
                                title = item.name,
                                uploader = item.uploaderName,
                                durationSeconds = item.duration,
                                url = item.url,
                                thumbnailUrl = cardThumbnail(item)
                            )
                        },
                    streamInfo = info
                )
            // (Phase 1) SABR session probe — fire-and-forget, so the
            // Ready state is not delayed. Runs once per video.
            probeSabrSessionAsync(streamSet)
            VideoState.Ready(streamSet)
        } catch (e: Exception) {
            // v1.13.9: log the real cause — the UI only ever showed the
            // generic "Check your connection" string, so no report was
            // ever diagnosable.
            Log.e(TAG, "loadStream failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
            VideoState.Error("${e.javaClass.simpleName}: ${e.message ?: "Could not load this video"}")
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
                Log.i(TAG, "probeSabr videoId=${info.videoId} segments=${result.segmentCount} backoffMs=${result.backoffMs} deferred=${result.isDeferred} protection=${result.protectionStatus} firstBytes=$firstBytes parts=[${seen.joinToString("; ")}]")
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
