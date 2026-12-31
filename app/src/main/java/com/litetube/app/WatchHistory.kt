package com.litetube.app

import android.content.Context

/**
 * Resume playback was removed in v1.15.40 (user order): positions
 * are no longer saved and every video starts from the beginning.
 * Only the one-time purge of positions saved by older versions and
 * the video-id helper remain.
 */
object WatchHistory {

    private const val PREFS_NAME = "litetube_watch_history"
    private const val KEY_ENTRIES = "entries"

    /** Deletes positions saved by older versions. Safe to call on
     *  every launch: after the first call there is nothing left. */
    fun clearSavedPositions(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_ENTRIES)) {
            prefs.edit().remove(KEY_ENTRIES).apply()
        }
    }

    /** The 11-char id inside a watch URL ("" when it has none). */
    fun extractVideoId(pageUrl: String): String {
        val afterV = pageUrl.substringAfter("v=", "")
        if (afterV.isEmpty()) return ""
        return afterV.substringBefore("&").substringBefore("?")
            .takeIf { it.length == 11 } ?: ""
    }
}
