package com.litetube.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One item in the sequential download queue (v1.13.0, §5). */
enum class QueueStatus { QUEUED, DOWNLOADING, PAUSED, DONE, FAILED }

data class QueueItem(
    /** Stable id: the video id (or a UUID for a pasted link). */
    val id: String,
    val pageUrl: String,
    val title: String,
    val quality: DownloadQuality,
    /** File name: the safe title at enqueue time; the worker fills in
     *  the real extension once the stream is resolved. */
    val fileName: String,
    /** Subfolder at enqueue time (the Settings value). */
    val subfolder: String,
    val status: QueueStatus,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val error: String?,
    /** Playlist batch this item belongs to (v1.13.7): one UUID per
     *  "Download all", so the queue dialog can summarise a batch
     *  (downloaded / failed / remaining). Blank for single
     *  downloads and for rows written by older builds. */
    val batchId: String = "",
    /** (v1.15.29) Rename typed in the download sheet, blank for
     *  the title. Separate from [fileName], which the worker
     *  overwrites with the real extension — reusing it would
     *  orphan .part files on retry/resume. */
    val fileNameOverride: String = "",
    /** (v1.15.29) Exact audio stream the user picked in the sheet
     *  (itag), -1 for "best audio" (playlist rows). */
    val audioItag: Int = -1,
    /** (v1.15.29) Live download speed, bytes/sec, written by the
     *  worker with its throttled progress updates. 0 when not
     *  downloading. */
    val speedBytesPerSec: Long = 0
)

/**
 * The download queue (v1.13.0, §5): a SharedPreferences JSON list,
 * same pattern as SearchHistory / WatchHistory / DownloadIndex.
 * Cap: 100 active items (QUEUED / DOWNLOADING / PAUSED / FAILED);
 * DONE items are history and do not count — the queue dialog's
 * "Clear finished" removes them. One item per video id: enqueueing
 * the same video twice is a no-op. The cap is 100 (was 20 before
 * v1.13.7) so a whole playlist batch fits: the drain is sequential,
 * so only one file downloads at a time and the JSON list stays
 * small even at the cap.
 *
 * The queue stores the page URL, NOT the stream URL: stream URLs
 * expire, so the worker resolves fresh streams when the item's turn
 * comes. Progress (bytesDownloaded / totalBytes) is written by the
 * worker, throttled to ~2 s / 5% steps so the JSON is not rewritten
 * on every 64 KB buffer.
 */
class DownloadQueue(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // (v1.15.32) One lock for ALL instances: every caller builds a
    // fresh DownloadQueue, so @Synchronized on the instance locked
    // nothing — the worker's 1 s progress write could overwrite the
    // user's PAUSED/RESUME/Remove written in between, and Pause
    // randomly "did not work".
    fun load(): List<QueueItem> = synchronized(LOCK) { loadLocked() }

    private fun loadLocked(): List<QueueItem> {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            List(array.length()) { i -> fromJson(array.getJSONObject(i)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Adds [item]; false when the video is already queued or the
     *  active cap (20) is reached. */
    fun enqueue(item: QueueItem): Boolean = synchronized(LOCK) {
        val items = loadLocked().toMutableList()
        if (items.any { it.id == item.id && it.status != QueueStatus.DONE }) {
            return@synchronized false
        }
        val active = items.count { it.status != QueueStatus.DONE }
        if (active >= MAX_ITEMS) return@synchronized false
        // (v1.15.29) Re-downloading a finished video replaces its
        // DONE row: two rows with one id made update/remove and
        // the worker's isCancelled check read the old DONE row and
        // cancel the new download at once.
        items.removeAll { it.id == item.id && it.status == QueueStatus.DONE }
        items.add(item)
        save(items)
        true
    }

    fun update(id: String, transform: (QueueItem) -> QueueItem) {
        synchronized(LOCK) {
            val items = loadLocked().toMutableList()
            val index = items.indexOfFirst { it.id == id }
            if (index < 0) return
            items[index] = transform(items[index])
            save(items)
        }
    }

    fun remove(id: String) {
        synchronized(LOCK) {
            save(loadLocked().filterNot { it.id == id })
        }
    }

    /** Removes DONE items (the queue dialog's "Clear finished"). */
    fun clearFinished() {
        synchronized(LOCK) {
            save(loadLocked().filterNot { it.status == QueueStatus.DONE })
        }
    }

    private fun save(items: List<QueueItem>) {
        val array = JSONArray()
        for (item in items) array.put(toJson(item))
        prefs.edit().putString(KEY_QUEUE, array.toString()).apply()
    }

    private fun toJson(item: QueueItem): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("pageUrl", item.pageUrl)
        put("title", item.title)
        put("quality", item.quality.name)
        put("fileName", item.fileName)
        put("subfolder", item.subfolder)
        put("status", item.status.name)
        put("bytesDownloaded", item.bytesDownloaded)
        put("totalBytes", item.totalBytes)
        put("batchId", item.batchId)
        put("fileNameOverride", item.fileNameOverride)
        put("audioItag", item.audioItag)
        put("speedBytesPerSec", item.speedBytesPerSec)
        if (item.error != null) put("error", item.error)
    }

    private fun fromJson(json: JSONObject): QueueItem = QueueItem(
        id = json.optString("id"),
        pageUrl = json.optString("pageUrl"),
        title = json.optString("title"),
        quality = try {
            DownloadQuality.valueOf(json.optString("quality", "BEST"))
        } catch (e: IllegalArgumentException) {
            DownloadQuality.BEST
        },
        fileName = json.optString("fileName"),
        subfolder = json.optString("subfolder"),
        status = try {
            QueueStatus.valueOf(json.optString("status", "QUEUED"))
        } catch (e: IllegalArgumentException) {
            QueueStatus.QUEUED
        },
        bytesDownloaded = json.optLong("bytesDownloaded"),
        totalBytes = json.optLong("totalBytes"),
        error = if (json.has("error")) json.optString("error") else null,
        batchId = json.optString("batchId", ""),
        fileNameOverride = json.optString("fileNameOverride", ""),
        audioItag = json.optInt("audioItag", -1),
        speedBytesPerSec = json.optLong("speedBytesPerSec", 0)
    )

    companion object {
        private val LOCK = Any()
        private const val PREFS_NAME = "litetube_download_queue"
        private const val KEY_QUEUE = "queue"
        const val MAX_ITEMS = 100
    }
}
