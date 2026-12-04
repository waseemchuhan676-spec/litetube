package com.litetube.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.WeakHashMap

/**
 * Lightweight video thumbnails (v1.4.0, VidMate-style landing page;
 * v1.6.0: cards are large 16:9, so images are downsampled to ~320x180
 * instead of ~120x90).
 *
 * No image library: plain OkHttp + BitmapFactory, one shared in-memory
 * LRU cache capped at 12 MB (v1.13.10 — was 4 MB, which held only ~17
 * thumbnails while the 20-item feed needs ~4.6 MB, so scrolling back
 * up re-downloaded the top rows), every image downsampled to ~320x180
 * before it is kept. A 320x180 bitmap is ~230 KB, so the cache holds
 * the whole feed plus the related list — safe on 1 GB TVs. The loader
 * is created once in MainActivity and shared by both results adapters
 * (home/search list and related list) so there is only ever one cache.
 *
 * Each load tags the ImageView with the URL it asked for; a late result
 * is only applied if the tag still matches, so a recycled row never
 * shows another video's thumbnail. A failed fetch (or an empty URL)
 * leaves the placeholder background visible — never a crash, never a
 * broken image. Fetches run on Dispatchers.IO; the bitmap is set on the
 * main thread. The caller's lifecycleScope is used, so in-flight loads
 * are cancelled when the activity dies.
 *
 * (v1.13.10) In-flight loads are tracked per ImageView and cancelled
 * on rebind/recycle (see [cancel], called from the adapter's
 * onViewRecycled): before, every load ran to completion even after
 * its row had been recycled for another video, so fast scrolling
 * queued stale downloads behind the visible rows' thumbnails. */
class ThumbnailLoader(
    private val client: OkHttpClient,
    private val scope: CoroutineScope
) {

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** In-flight load per ImageView (v1.13.10): cancelled when the row
     *  is rebound or recycled, so stale downloads never queue behind
     *  the visible rows. Weak keys — a detached ImageView is dropped
     *  instead of leaking. Guarded by the main thread: load()/cancel()
     *  are always called from the adapter's bind/recycle path. */
    private val jobs = WeakHashMap<ImageView, Job>()

    /**
     * Show the thumbnail for [url] in [target]. Empty URL: placeholder
     * only. Cached: shown at once. Otherwise the placeholder stays while
     * the image downloads in the background.
     */
    fun load(url: String, target: ImageView) {
        // A previous load for this row is stale now — cancel it first,
        // so a fast scroll never stacks downloads for one ImageView.
        jobs.remove(target)?.cancel()
        if (url.isEmpty()) {
            target.tag = null
            target.setImageDrawable(null)
            return
        }
        target.tag = url
        cache.get(url)?.let { bitmap ->
            target.setImageBitmap(bitmap)
            return
        }
        target.setImageDrawable(null)
        jobs[target] = scope.launch(Dispatchers.IO) {
            val bitmap = fetchThumbnail(url)
            if (bitmap != null) cache.put(url, bitmap)
            withContext(Dispatchers.Main) {
                // Row recycled for another video meanwhile? Ignore.
                if (target.tag == url && bitmap != null) {
                    target.setImageBitmap(bitmap)
                }
            }
        }
    }

    /** Cancel any in-flight load for [target] (v1.13.10): called from
     *  the adapter's onViewRecycled, and implicitly by load() on
     *  rebind. Safe to call when nothing is loading. */
    fun cancel(target: ImageView) {
        jobs.remove(target)?.cancel()
        target.tag = null
    }

    private fun fetchThumbnail(url: String): Bitmap? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) LittleTube/1.0")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body?.bytes() ?: return null
                decodeDownsampled(bytes)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Decode at the smallest power-of-two sample that still covers
     * 320x180. A 320x180 mqdefault decodes at sample 1; a 1280x720
     * maxresdefault at sample 4 — either way the kept bitmap is a
     * 16:9 card thumbnail, never a full-size image.
     */
    private fun decodeDownsampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= THUMB_WIDTH_PX &&
            bounds.outHeight / (sample * 2) >= THUMB_HEIGHT_PX
        ) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    companion object {
        /** Whole in-memory thumbnail cache: 12 MB, shared by both lists
         *  (v1.13.10 — was 4 MB: the 20-item feed alone needs ~4.6 MB,
         *  so scrolling back up re-downloaded thumbnails). */
        private const val MAX_CACHE_BYTES = 12 * 1024 * 1024
        private const val THUMB_WIDTH_PX = 320
        private const val THUMB_HEIGHT_PX = 180
    }
}
