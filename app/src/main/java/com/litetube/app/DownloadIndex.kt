package com.litetube.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One finished download: the file name + the video it came from. */
data class DownloadIndexEntry(
    val pageUrl: String,
    val title: String,
    val fileName: String,
    val isAudio: Boolean,
    val downloadedAt: Long
)

/**
 * Local index of finished downloads (v1.13.0, §2): MediaStore rows do
 * not carry the source video URL, so My Files cannot offer Play from
 * MediaStore alone. Same capped-SharedPreferences pattern as
 * SearchHistory / WatchHistory — no Room for a list this small.
 * Nothing leaves the device.
 */
class DownloadIndex(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<DownloadIndexEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                DownloadIndexEntry(
                    pageUrl = obj.optString("pageUrl"),
                    title = obj.optString("title"),
                    fileName = obj.optString("fileName"),
                    isAudio = obj.optBoolean("isAudio"),
                    downloadedAt = obj.optLong("downloadedAt")
                )
            }.filter { it.pageUrl.isNotEmpty() && it.fileName.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Record a finished download: newest first, one entry per file
     *  name (a re-download replaces the old entry), capped. */
    fun record(pageUrl: String, title: String, fileName: String, isAudio: Boolean) {
        if (pageUrl.isEmpty() || fileName.isEmpty()) return
        val entry = DownloadIndexEntry(
            pageUrl = pageUrl,
            title = title,
            fileName = fileName,
            isAudio = isAudio,
            downloadedAt = System.currentTimeMillis()
        )
        val updated = (listOf(entry) + load().filter { it.fileName != fileName })
            .take(MAX_ENTRIES)
        save(updated)
    }

    /** The entry for a file name, if the app downloaded it. */
    fun findByFileName(fileName: String): DownloadIndexEntry? =
        load().firstOrNull { it.fileName == fileName }

    fun removeByFileName(fileName: String) {
        save(load().filter { it.fileName != fileName })
    }

    private fun save(entries: List<DownloadIndexEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject().apply {
                put("pageUrl", entry.pageUrl)
                put("title", entry.title)
                put("fileName", entry.fileName)
                put("isAudio", entry.isAudio)
                put("downloadedAt", entry.downloadedAt)
            })
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "litetube_download_index"
        private const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 200
    }
}
