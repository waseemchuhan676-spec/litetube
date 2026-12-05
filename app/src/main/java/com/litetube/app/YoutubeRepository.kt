package com.litetube.app

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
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
    /** Subtitle tracks the extractor found (v1.13.0, §6b): language,
     *  format and URL per track; empty when the video has no captions. */
    val subtitles: List<SubtitlesStream> = emptyList(),
    /** Videos YouTube lists as related to this one (empty when none). */
    val relatedItems: List<VideoItem> = emptyList()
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
                // (v1.13.13, tv_samsung test) YouTube is retiring the
                // VISIONOS client — it now returns no usable streams.
                // tv_samsung uses direct formats (no SABR, no poToken),
                // so playback uses plain URLs again. If this works, the
                // permanent fix is the PipePipe fork + SABR port.
                NewPipe.setYoutubePlayerClient("tv_samsung")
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
            Log.i(TAG, "resolveStream client=${NewPipe.getYoutubePlayerClient()} video=${info.videoStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${info.videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"}")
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
                subtitles = info.subtitles.orEmpty()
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
            Log.i(TAG, "loadStream client=${NewPipe.getYoutubePlayerClient()} video=${info.videoStreams.size} audio=${info.audioStreams.size} blankVideoUrls=${info.videoStreams.count { it.url.isNullOrBlank() }} blankAudioUrls=${info.audioStreams.count { it.url.isNullOrBlank() }} dash=${if (info.dashMpdUrl.isBlank()) "none" else "present"}")
            VideoState.Ready(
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
                        }
                )
            )
        } catch (e: Exception) {
            // v1.13.9: log the real cause — the UI only ever showed the
            // generic "Check your connection" string, so no report was
            // ever diagnosable.
            Log.e(TAG, "loadStream failed for $pageUrl: ${e.javaClass.simpleName}: ${e.message}", e)
            VideoState.Error("${e.javaClass.simpleName}: ${e.message ?: "Could not load this video"}")
        }
    }

    /**
     * The card thumbnail for a video (v1.6.0): the video cards are
     * large 16:9, so prefer the smallest 16:9 image the extractor
     * returned — usually mqdefault.jpg (320x180), a big look without
     * a big download. Fallbacks: a "mqdefault.jpg" URL, then the
     * smallest image of any shape, then the first image. Empty when
     * the extractor gave no thumbnails at all (the card then shows
     * the placeholder). Never throws.
     */
    private fun cardThumbnail(item: StreamInfoItem): String {
        val images = try {
            item.thumbnails
        } catch (e: Exception) {
            emptyList()
        }
        if (images.isEmpty()) return ""
        // 16:9 is a width/height ratio of ~1.78; accept 1.70–1.85 so
        // slightly off sizes still count as wide.
        val wide = images
            .filter { it.width > 0 && it.height > 0 }
            .filter { it.width.toDouble() / it.height in 1.70..1.85 }
            .minByOrNull { it.width * it.height }
        if (wide != null) return wide.url
        return images.firstOrNull { it.url.contains("mqdefault.jpg") }?.url
            ?: images.filter { it.width > 0 && it.height > 0 }
                .minByOrNull { it.width * it.height }?.url
            ?: images.firstOrNull()?.url
            ?: ""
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
