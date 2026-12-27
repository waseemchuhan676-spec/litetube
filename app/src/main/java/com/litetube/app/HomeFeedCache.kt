package com.litetube.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Last home feed on disk (v1.13.2, mobile UX fix, Issue 1): the home
 * shows the cached feed instantly on launch and refreshes it in the
 * background, so a slow network no longer means an empty home. Same
 * SharedPreferences pattern as SearchHistory/WatchHistory — plain
 * JSON, at most MAX_CACHED_ITEMS entries, in feed order. A stale
 * entry is fine: it is only ever a placeholder until the fresh feed
 * arrives, and the thumbnails are re-fetched by the thumbnail loader.
 * Nothing leaves the device.
 */
class HomeFeedCache(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The last saved feed, or empty on first launch / corrupt data. */
    fun load(): List<VideoItem> {
        val raw = prefs.getString(KEY_FEED, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                VideoItem(
                    title = o.optString("title"),
                    uploader = o.optString("uploader"),
                    durationSeconds = o.optLong("duration"),
                    url = o.optString("url"),
                    thumbnailUrl = o.optString("thumb"),
                    viewCount = o.optLong("views", -1),
                    uploadAge = o.optString("age")
                )
            }.filter { it.url.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Save a fresh feed (overwrites the previous one). */
    fun save(items: List<VideoItem>) {
        val arr = JSONArray()
        for (item in items.take(MAX_CACHED_ITEMS)) {
            arr.put(
                JSONObject().apply {
                    put("title", item.title)
                    put("uploader", item.uploader)
                    put("duration", item.durationSeconds)
                    put("url", item.url)
                    put("thumb", item.thumbnailUrl)
                    put("views", item.viewCount)
                    put("age", item.uploadAge)
                }
            )
        }
        prefs.edit().putString(KEY_FEED, arr.toString()).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_FEED).apply()
    }

    companion object {
        private const val PREFS_NAME = "litetube_home_feed_cache"
        private const val KEY_FEED = "cached_feed"
        const val MAX_CACHED_ITEMS = 20
    }
}
