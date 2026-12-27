package com.litetube.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One watched video + where the user left off. */
data class WatchHistoryEntry(
    val videoId: String,
    val pageUrl: String,
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationSeconds: Long,
    val positionSeconds: Long,
    val updatedAt: Long
)

/**
 * Local watch history + resume position (v1.13.0, §4): the same
 * capped-SharedPreferences pattern as SearchHistory — one JSON list,
 * newest first, no account, nothing leaves the device. Written on
 * pause / close and every HISTORY_SAVE_INTERVAL_MS while playing
 * (throttled — never every frame). A finished video's entry is
 * removed, so "Continue watching" never offers a video that ended.
 */
class WatchHistory(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<WatchHistoryEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                WatchHistoryEntry(
                    videoId = obj.optString("videoId"),
                    pageUrl = obj.optString("pageUrl"),
                    title = obj.optString("title"),
                    uploader = obj.optString("uploader"),
                    thumbnailUrl = obj.optString("thumbnailUrl"),
                    durationSeconds = obj.optLong("durationSeconds"),
                    positionSeconds = obj.optLong("positionSeconds"),
                    updatedAt = obj.optLong("updatedAt")
                )
            }.filter { it.pageUrl.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Save (or refresh) the position for a video. Positions under
     *  MIN_SAVE_POSITION_SECONDS are not worth remembering; a position
     *  within END_MARGIN_SECONDS of the end removes the entry (the
     *  video is finished). */
    fun save(
        pageUrl: String,
        title: String,
        uploader: String,
        thumbnailUrl: String,
        durationSeconds: Long,
        positionSeconds: Long,
        force: Boolean = false
    ) {
        if (pageUrl.isEmpty()) return
        val current = load().toMutableList()
        if ((!force && positionSeconds < MIN_SAVE_POSITION_SECONDS) ||
            (durationSeconds > 0 && positionSeconds >= durationSeconds - END_MARGIN_SECONDS)
        ) {
            // Too early to matter, or finished: drop any old entry.
            saveAll(current.filter { it.pageUrl != pageUrl })
            return
        }
        val entry = WatchHistoryEntry(
            videoId = extractVideoId(pageUrl),
            pageUrl = pageUrl,
            title = title,
            uploader = uploader,
            thumbnailUrl = thumbnailUrl,
            durationSeconds = durationSeconds,
            positionSeconds = positionSeconds,
            updatedAt = System.currentTimeMillis()
        )
        val updated = (listOf(entry) + current.filter { it.pageUrl != pageUrl })
            .take(MAX_ENTRIES)
        saveAll(updated)
    }

    fun find(pageUrl: String): WatchHistoryEntry? =
        load().firstOrNull { it.pageUrl == pageUrl }

    fun clear() {
        prefs.edit().remove(KEY_ENTRIES).apply()
    }

    private fun saveAll(entries: List<WatchHistoryEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject().apply {
                put("videoId", entry.videoId)
                put("pageUrl", entry.pageUrl)
                put("title", entry.title)
                put("uploader", entry.uploader)
                put("thumbnailUrl", entry.thumbnailUrl)
                put("durationSeconds", entry.durationSeconds)
                put("positionSeconds", entry.positionSeconds)
                put("updatedAt", entry.updatedAt)
            })
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "litetube_watch_history"
        private const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 50
        /** Positions shorter than this are not saved (just opened). */
        const val MIN_SAVE_POSITION_SECONDS = 5L
        /** A position this close to the end counts as finished. */
        const val END_MARGIN_SECONDS = 10L
        /** Resume only when the saved position is past this point and
         *  not within END_MARGIN_SECONDS of the end. */
        const val MIN_RESUME_POSITION_SECONDS = 10L
        /** Periodic save while playing (throttled, never per-frame). */
        const val HISTORY_SAVE_INTERVAL_MS = 15_000L

        /** The 11-char id inside a watch URL ("" when it has none). */
        fun extractVideoId(pageUrl: String): String {
            val afterV = pageUrl.substringAfter("v=", "")
            if (afterV.isEmpty()) return ""
            return afterV.substringBefore("&").substringBefore("?")
                .takeIf { it.length == 11 } ?: ""
        }
    }
}
