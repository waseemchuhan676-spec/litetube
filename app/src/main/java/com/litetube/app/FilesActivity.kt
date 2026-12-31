package com.litetube.app

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.graphics.Bitmap
import android.util.LruCache
import android.util.Size
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * My Files (v1.13.0, §2, CORE): the app's own Downloads / Videos /
 * Music, listed from MediaStore — no more blind intent to the system
 * Downloads UI, which does not exist on some TV boxes.
 *
 * Tabs: Downloads (every LiteTube file, newest first), Videos
 * (Movies/LittleTube), Music (Music/LittleTube). Per-file ⋮ menu: Play,
 * Play as Music, Rename, Delete, Share.
 *
 * Only the app's own library is listed. Downloads land in
 * Movies/LittleTube or Music/LittleTube by default (Settings can pick
 * "Videos" or no subfolder), so on API 29+ the query matches the
 * LittleTube relative paths OR this app's owner package — the owner
 * match also covers the non-default subfolder choices. (v1.15.28:
 * this query previously matched "Movies/LiteTube%", a folder
 * downloads never used, so My Files was always empty.) DATA path
 * match on API 21–28. Subtitle .vtt files are excluded — they are not
 * playable. Deleting also drops the file from the local download
 * index (§2/§5) so a deleted file never shows as downloaded again.
 *
 * NOT built here (audit follow-ups, pending a user decision):
 * "convert to music" and the private / locked folder — so there
 * is deliberately no Private tab (v1.15.33): a tab with no real
 * function behind it must not ship.
 */
class FilesActivity : AppCompatActivity() {

    data class LocalFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateAddedSeconds: Long,
        val isAudio: Boolean,
        /** (v1.15.33) Real file facts for the thumbnail overlays;
         *  0 when MediaStore has none — the overlay then hides,
         *  nothing is invented. */
        val durationMs: Long = 0,
        val width: Int = 0,
        val height: Int = 0
    )

    private enum class Tab { DOWNLOADS, VIDEOS, MUSIC }

    private var currentTab = Tab.DOWNLOADS
    private val files = mutableListOf<LocalFile>()
    private lateinit var adapter: FilesAdapter
    private lateinit var emptyText: TextView
    private lateinit var tabDownloads: Button
    private lateinit var tabVideos: Button
    private lateinit var tabMusic: Button
    private lateinit var tabLines: Map<Tab, View>
    private lateinit var downloadedTitle: TextView
    private lateinit var downloadedCount: TextView
    private lateinit var filterButton: Button
    /** (v1.15.33) "All Files" filter on the Downloads tab: a real
     *  filter over the same MediaStore list. */
    private enum class FileFilter { ALL, VIDEOS, MUSIC }
    private var fileFilter = FileFilter.ALL
    /** (v1.15.33) MediaStore thumbnails, small LRU (rows are
     *  128x72dp; 24 bitmaps is plenty and TV-safe). */
    private val thumbCache = LruCache<String, Bitmap>(24)
    /** Queue dialog (§5): refreshed every 2 s while open, so the
     *  % and status lines track the drain worker. */
    private var queueDialog: AlertDialog? = null
    private var queueContainer: LinearLayout? = null
    /** (v1.15.29) Inline active-downloads section above the file
     *  list, refreshed every 2 s while this screen is resumed. */
    private lateinit var activeScroll: ScrollView
    private lateinit var activeContainer: LinearLayout
    private var lastActiveIds: Set<String> = emptySet()
    /** (v1.15.32) Active rows kept and updated in place: rebuilding
     *  every row each second ate Pause/Remove taps mid-rebuild. */
    private val activeRows = mutableMapOf<String, View>()
    private var activeRowSignature: String = ""
    private val activeRefreshRunnable = object : Runnable {
        override fun run() {
            refreshActiveDownloads()
            queueRefreshHandler.postDelayed(this, 1000)
        }
    }
    private val queueRefreshHandler = Handler(Looper.getMainLooper())
    private val queueRefreshRunnable = object : Runnable {
        override fun run() {
            if (queueDialog?.isShowing == true) {
                refreshQueueList()
                queueRefreshHandler.postDelayed(this, 2000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // (v1.15.35) Diagnostics: proves this screen really opened.
        Toast.makeText(this, "My Files khul gaya", Toast.LENGTH_SHORT).show()
        setContentView(R.layout.activity_files)

        tabDownloads = findViewById(R.id.filesTabDownloads)
        tabVideos = findViewById(R.id.filesTabVideos)
        tabMusic = findViewById(R.id.filesTabMusic)
        tabDownloads.setOnClickListener { selectTab(Tab.DOWNLOADS) }
        tabVideos.setOnClickListener { selectTab(Tab.VIDEOS) }
        tabMusic.setOnClickListener { selectTab(Tab.MUSIC) }
        tabLines = mapOf(
            Tab.DOWNLOADS to findViewById(R.id.filesTabDownloadsLine),
            Tab.VIDEOS to findViewById(R.id.filesTabVideosLine),
            Tab.MUSIC to findViewById(R.id.filesTabMusicLine)
        )
        downloadedTitle = findViewById(R.id.filesDownloadedTitle)
        downloadedCount = findViewById(R.id.filesDownloadedCount)
        filterButton = findViewById(R.id.filesFilterButton)
        filterButton.setOnClickListener { showFilterMenu(it) }

        activeScroll = findViewById(R.id.filesActiveScroll)
        activeContainer = findViewById(R.id.filesActiveDownloads)
        emptyText = findViewById(R.id.filesEmptyText)
        val list = findViewById<RecyclerView>(R.id.filesList)
        list.layoutManager = LinearLayoutManager(this)
        adapter = FilesAdapter(
            files,
            onPlay = { playFile(it) },
            onMenu = { file, anchor -> showFileMenu(file, anchor) },
            onThumb = { file, image, icon -> loadFileThumbnail(file, image, icon) }
        )
        list.adapter = adapter

        // Fallback: the system Downloads UI, for files outside the
        // app's own library (same intent MainActivity used before).
        findViewById<ImageButton>(R.id.filesOverflowButton).setOnClickListener {
            openSystemDownloads()
        }

        // Download queue (§5): per-item status + Pause/Resume/Remove.
        findViewById<Button>(R.id.filesQueueButton).setOnClickListener {
            showQueueDialog()
        }

        selectTab(Tab.DOWNLOADS)
    }

    override fun onResume() {
        super.onResume()
        // A file deleted / renamed elsewhere (or a download finished
        // while this screen was open) shows up on return.
        loadFiles()
        refreshActiveDownloads()
        queueRefreshHandler.removeCallbacks(activeRefreshRunnable)
        queueRefreshHandler.postDelayed(activeRefreshRunnable, 1000)
    }

    override fun onPause() {
        super.onPause()
        queueRefreshHandler.removeCallbacks(activeRefreshRunnable)
    }

    private fun selectTab(tab: Tab) {
        currentTab = tab
        updateTabButtons()
        loadFiles()
        refreshActiveDownloads()
    }

    private fun updateTabButtons() {
        // (v1.15.33) Screenshot tabs: plain text, selected bold
        // dark with a red underline, idle grey.
        val selectedText = ContextCompat.getColor(this, R.color.lt_text_primary)
        val idleText = ContextCompat.getColor(this, R.color.lt_text_secondary)
        val tabs = listOf(
            tabDownloads to Tab.DOWNLOADS,
            tabVideos to Tab.VIDEOS,
            tabMusic to Tab.MUSIC
        )
        for ((button, tab) in tabs) {
            val selected = tab == currentTab
            button.setTextColor(if (selected) selectedText else idleText)
            button.setTypeface(
                button.typeface,
                if (selected) android.graphics.Typeface.BOLD
                else android.graphics.Typeface.NORMAL
            )
            tabLines[tab]?.visibility =
                if (selected) View.VISIBLE else View.INVISIBLE
        }
        // The All Files filter only makes sense on Downloads,
        // where videos and music are mixed.
        if (::filterButton.isInitialized) {
            filterButton.visibility =
                if (currentTab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        }
    }

    /** (v1.15.33) All Files dropdown: real filter, same list. */
    private fun showFilterMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, getString(R.string.files_filter_all))
        popup.menu.add(0, 2, 1, getString(R.string.files_filter_videos))
        popup.menu.add(0, 3, 2, getString(R.string.files_filter_music))
        popup.setOnMenuItemClickListener { item ->
            fileFilter = when (item.itemId) {
                2 -> FileFilter.VIDEOS
                3 -> FileFilter.MUSIC
                else -> FileFilter.ALL
            }
            filterButton.text = when (fileFilter) {
                FileFilter.ALL -> getString(R.string.files_filter_all)
                FileFilter.VIDEOS -> getString(R.string.files_filter_videos)
                FileFilter.MUSIC -> getString(R.string.files_filter_music)
            }
            loadFiles()
            true
        }
        popup.show()
    }

    private fun loadFiles() {
        files.clear()
        val all = queryLiteTubeFiles(currentTab)
        files.addAll(
            if (currentTab != Tab.DOWNLOADS) all else when (fileFilter) {
                FileFilter.ALL -> all
                FileFilter.VIDEOS -> all.filter { !it.isAudio }
                FileFilter.MUSIC -> all.filter { it.isAudio }
            }
        )
        if (::downloadedTitle.isInitialized) {
            downloadedTitle.text = getString(R.string.files_downloaded_section)
            downloadedCount.text = files.size.toString()
        }
        adapter.notifyDataSetChanged()
        // (v1.15.29) No "empty" text while a download is running
        // above the list — the screen is not empty.
        val activeShowing = ::activeScroll.isInitialized &&
            activeScroll.visibility == View.VISIBLE
        emptyText.visibility =
            if (files.isEmpty() && !activeShowing) View.VISIBLE else View.GONE
    }

    /**
     * (v1.15.29) Active queue rows inline above the finished
     * files: progress bar, percent, downloaded/total and speed,
     * with the same Pause/Resume/Remove as the queue dialog.
     * Only on the DOWNLOADS tab; a row that finishes triggers a
     * file-list reload so the finished file appears at once.
     */
    private fun refreshActiveDownloads() {
        if (!::activeContainer.isInitialized) return
        val items = try {
            DownloadQueue(this).load()
        } catch (e: Exception) {
            emptyList()
        }
            .filter { it.status != QueueStatus.DONE }
        val activeIds = items.map { it.id }.toSet()
        if (currentTab != Tab.DOWNLOADS || items.isEmpty()) {
            activeScroll.visibility = View.GONE
            activeRowSignature = ""
            activeRows.clear()
            if (lastActiveIds.isNotEmpty() && activeIds.isEmpty()) loadFiles()
            lastActiveIds = activeIds
            return
        }
        activeScroll.visibility = View.VISIBLE
        // Rebuild only when the item set or a status changed (the
        // Pause/Resume button depends on status); progress-only
        // ticks update the existing rows so taps are never eaten.
        val signature = items.joinToString("|") { "${it.id}:${it.status}" }
        if (signature != activeRowSignature) {
            activeRowSignature = signature
            activeRows.clear()
            activeContainer.removeAllViews()
            // (v1.15.33) "Downloading  N" section header + count
            // badge, screenshot style.
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(4))
            }
            header.addView(TextView(this).apply {
                text = getString(R.string.files_downloading_section)
                textSize = 19f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@FilesActivity, R.color.lt_text_primary))
            })
            header.addView(TextView(this).apply {
                text = items.size.toString()
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@FilesActivity, R.color.lt_text_secondary))
                setBackgroundResource(R.drawable.lt_count_badge)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
            activeContainer.addView(header)
            for (item in items) {
                val row = bindQueueRow(item, activeContainer) {
                    refreshActiveDownloads()
                }
                activeRows[item.id] = row
                activeContainer.addView(row)
            }
        } else {
            for (item in items) {
                activeRows[item.id]?.let { updateQueueRowProgress(it, item) }
            }
        }
        if (lastActiveIds.isNotEmpty() && !activeIds.containsAll(lastActiveIds)) {
            loadFiles()
        }
        lastActiveIds = activeIds
        if (files.isEmpty()) emptyText.visibility = View.GONE
    }

    /** MediaStore query for the current tab (see the class doc). */
    private fun queryLiteTubeFiles(tab: Tab): List<LocalFile> {
        val result = mutableListOf<LocalFile>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }
        // (v1.15.33) duration + dimensions for the thumbnail
        // overlays, API 29+ only: the pre-29 Files view does not
        // carry those columns and the query would throw. Older
        // devices simply show no quality/duration overlay.
        val baseProjection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            baseProjection + arrayOf(
                MediaStore.MediaColumns.DURATION,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT
            )
        } else {
            baseProjection
        }
        val videoType = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        val audioType = MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO
        val selection: String
        val args: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // RELATIVE_PATH exists from API 29. Downloads write to
            // Movies/LittleTube / Music/LittleTube (AppSettings
            // SUBFOLDER_DEFAULT), or Movies/Videos / no subfolder if
            // the user changed it — the owner_package_name match
            // covers every subfolder choice, the path match covers
            // files whose owner row is missing. The trailing %
            // covers the per-quality subfolders (Movies/LittleTube/720p).
            val owner = "owner_package_name = ?"
            when (tab) {
                Tab.DOWNLOADS -> {
                    selection = "((relative_path LIKE ? OR relative_path LIKE ?) " +
                        "OR $owner) AND media_type IN (?, ?)"
                    args = arrayOf(
                        "Movies/LittleTube%", "Music/LittleTube%",
                        packageName,
                        videoType.toString(), audioType.toString()
                    )
                }
                Tab.VIDEOS -> {
                    selection = "(relative_path LIKE ? OR $owner) AND media_type = ?"
                    args = arrayOf(
                        "Movies/LittleTube%", packageName, videoType.toString()
                    )
                }
                Tab.MUSIC -> {
                    selection = "(relative_path LIKE ? OR $owner) AND media_type = ?"
                    args = arrayOf(
                        "Music/LittleTube%", packageName, audioType.toString()
                    )
                }
            }
        } else {
            // API 21–28: no RELATIVE_PATH; match the file path.
            when (tab) {
                Tab.DOWNLOADS -> {
                    selection = "(data LIKE ? OR data LIKE ?) AND media_type IN (?, ?)"
                    args = arrayOf(
                        "%/Movies/LittleTube/%", "%/Music/LittleTube/%",
                        videoType.toString(), audioType.toString()
                    )
                }
                Tab.VIDEOS -> {
                    selection = "data LIKE ? AND media_type = ?"
                    args = arrayOf("%/Movies/LittleTube/%", videoType.toString())
                }
                Tab.MUSIC -> {
                    selection = "data LIKE ? AND media_type = ?"
                    args = arrayOf("%/Music/LittleTube/%", audioType.toString())
                }
            }
        }
        // (v1.15.35) The v1.15.33 duration/width/height projection
        // can throw on some devices' Files provider (invalid
        // column / permission), and an uncaught throw here killed
        // this screen the moment it opened. Fall back to the base
        // projection, then to an empty list with the reason shown.
        val cursor = try {
            contentResolver.query(
                collection,
                projection,
                selection,
                args,
                "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
            )
        } catch (e: Exception) {
            try {
                contentResolver.query(
                    collection,
                    baseProjection,
                    selection,
                    args,
                    "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
                )
            } catch (e2: Exception) {
                Toast.makeText(
                    this,
                    "My Files list nahi mili: " +
                        (e2.message ?: e2.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
                null
            }
        } ?: return result
        cursor.use {
            val idIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            val sizeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            val dateIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val typeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val durationIndex = it.getColumnIndex(MediaStore.MediaColumns.DURATION)
            val widthIndex = it.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightIndex = it.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            while (it.moveToNext()) {
                val id = it.getLong(idIndex)
                val mediaType = it.getInt(typeIndex)
                result.add(
                    LocalFile(
                        uri = ContentUris.withAppendedId(collection, id),
                        displayName = it.getString(nameIndex) ?: "",
                        mimeType = it.getString(mimeIndex) ?: "",
                        sizeBytes = it.getLong(sizeIndex),
                        dateAddedSeconds = it.getLong(dateIndex),
                        isAudio = mediaType == audioType,
                        durationMs = if (durationIndex >= 0 && !it.isNull(durationIndex))
                            it.getLong(durationIndex) else 0,
                        width = if (widthIndex >= 0 && !it.isNull(widthIndex))
                            it.getInt(widthIndex) else 0,
                        height = if (heightIndex >= 0 && !it.isNull(heightIndex))
                            it.getInt(heightIndex) else 0
                    )
                )
            }
        }
        return result
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * (v1.15.33) Real thumbnail from the file itself (MediaStore),
     * loaded off the main thread into a small LRU. The play/music
     * icon stays until a bitmap lands; a file with no thumbnail
     * (some audio) keeps the icon box. Tag check stops a recycled
     * row showing another file's thumbnail.
     */
    private fun loadFileThumbnail(file: LocalFile, image: ImageView, icon: ImageView) {
        val key = file.uri.toString()
        image.tag = key
        thumbCache.get(key)?.let {
            image.setImageBitmap(it)
            icon.visibility = View.GONE
            return
        }
        image.setImageDrawable(null)
        icon.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(file.uri, Size(384, 216), null)
                } else {
                    val id = ContentUris.parseId(file.uri)
                    @Suppress("DEPRECATION")
                    if (file.isAudio) {
                        null
                    } else {
                        MediaStore.Video.Thumbnails.getThumbnail(
                            contentResolver, id,
                            MediaStore.Video.Thumbnails.MINI_KIND, null
                        )
                    }
                }
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) {
                thumbCache.put(key, bitmap)
                withContext(Dispatchers.Main) {
                    if (image.tag == key) {
                        image.setImageBitmap(bitmap)
                        icon.visibility = View.GONE
                    }
                }
            }
        }
    }

    /** Tap a file: video plays in MainActivity, audio goes straight
     *  to the background service (§1). */
    private fun playFile(file: LocalFile) {
        if (file.isAudio) {
            playFileAsMusic(file)
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_LOCAL_URI, file.uri.toString())
            putExtra(MainActivity.EXTRA_LOCAL_TITLE, file.displayName)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
        finish()
    }

    /** A video file's audio, played in the background (§1): the
     *  service's audio-only track selection strips the video track. */
    private fun playFileAsMusic(file: LocalFile) {
        val intent = Intent(this, PlaybackService::class.java).apply {
            putExtra(PlaybackService.EXTRA_AUDIO_URL, file.uri.toString())
            putExtra(PlaybackService.EXTRA_TITLE, file.displayName)
            putExtra(PlaybackService.EXTRA_PAGE_URL, file.uri.toString())
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, R.string.background_audio_playing, Toast.LENGTH_SHORT).show()
    }

    private fun showFileMenu(file: LocalFile, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_PLAY_ID, 0, getString(R.string.files_play))
        popup.menu.add(0, MENU_PLAY_AS_MUSIC_ID, 1, getString(R.string.play_as_music))
        popup.menu.add(0, MENU_RENAME_ID, 2, getString(R.string.files_rename))
        popup.menu.add(0, MENU_DELETE_ID, 3, getString(R.string.files_delete))
        popup.menu.add(0, MENU_SHARE_ID, 4, getString(R.string.files_share))
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_PLAY_ID -> {
                    playFile(file)
                    true
                }
                MENU_PLAY_AS_MUSIC_ID -> {
                    playFileAsMusic(file)
                    true
                }
                MENU_RENAME_ID -> {
                    renameFile(file)
                    true
                }
                MENU_DELETE_ID -> {
                    deleteFile(file)
                    true
                }
                MENU_SHARE_ID -> {
                    shareFile(file)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun renameFile(file: LocalFile) {
        val dot = file.displayName.lastIndexOf('.')
        val base = if (dot > 0) file.displayName.substring(0, dot) else file.displayName
        val ext = if (dot > 0) file.displayName.substring(dot) else ""
        val input = EditText(this).apply {
            setText(base)
            setSelection(base.length)
        }
        val container = android.widget.FrameLayout(this).apply {
            setPadding(48, 16, 48, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.files_rename_title)
            .setView(container)
            .setPositiveButton(R.string.files_rename) { _, _ ->
                val newBase = input.text.toString().trim()
                if (newBase.isEmpty() || newBase == base) return@setPositiveButton
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, newBase + ext)
                }
                val updated = contentResolver.update(file.uri, values, null, null)
                if (updated > 0) {
                    Toast.makeText(this, R.string.files_renamed, Toast.LENGTH_SHORT).show()
                    loadFiles()
                }
            }
            .setNegativeButton(R.string.files_cancel, null)
            .show()
    }

    private fun deleteFile(file: LocalFile) {
        AlertDialog.Builder(this)
            .setTitle(R.string.files_delete_title)
            .setMessage(file.displayName)
            .setPositiveButton(R.string.files_delete_confirm) { _, _ ->
                val deleted = contentResolver.delete(file.uri, null, null)
                if (deleted > 0) {
                    // Our own files: ContentResolver.delete needs no
                    // user consent on any API. Also drop the download
                    // index entry so it never shows as downloaded.
                    DownloadIndex(this).removeByFileName(file.displayName)
                    Toast.makeText(this, R.string.files_deleted, Toast.LENGTH_SHORT).show()
                    loadFiles()
                }
            }
            .setNegativeButton(R.string.files_cancel, null)
            .show()
    }

    private fun shareFile(file: LocalFile) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = file.mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, file.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.files_share)))
    }

    /** Fallback (the old My Files behaviour): the system Downloads UI. */
    private fun openSystemDownloads() {
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.status_no_file_manager, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Download queue dialog (§5) ----

    private fun showQueueDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 16)
        }
        queueContainer = container
        val scroll = ScrollView(this).apply { addView(container) }
        queueDialog = AlertDialog.Builder(this)
            .setTitle(R.string.files_queue)
            .setView(scroll)
            .setNeutralButton(R.string.queue_clear_finished) { _, _ ->
                DownloadQueue(this).clearFinished()
                refreshQueueList()
            }
            .setNegativeButton(R.string.files_cancel, null)
            .setOnDismissListener {
                queueRefreshHandler.removeCallbacks(queueRefreshRunnable)
                queueDialog = null
                queueContainer = null
            }
            .show()
        refreshQueueList()
        queueRefreshHandler.postDelayed(queueRefreshRunnable, 2000)
    }

    private fun refreshQueueList() {
        val container = queueContainer ?: return
        container.removeAllViews()
        val queue = DownloadQueue(this)
        val items = queue.load()
        if (items.isEmpty()) {
            container.addView(TextView(this).apply {
                text = getString(R.string.queue_empty)
                setPadding(0, 16, 0, 16)
            })
            return
        }
        // Batch summary (v1.13.7): one line per playlist batch in
        // the queue — downloaded / failed / remaining — so the user
        // sees how a whole "Download all" is going without opening
        // every row. Single downloads have no batch id and show no
        // line here.
        val batchIds = items.mapNotNull { it.batchId.ifBlank { null } }.distinct()
        for (batchId in batchIds) {
            val batchItems = items.filter { it.batchId == batchId }
            val done = batchItems.count { it.status == QueueStatus.DONE }
            val failed = batchItems.count { it.status == QueueStatus.FAILED }
            val remaining = batchItems.size - done - failed
            container.addView(TextView(this).apply {
                text = getString(
                    R.string.playlist_batch_summary, done, failed, remaining
                )
                setPadding(0, 8, 0, 8)
            })
        }
        for (item in items) {
            container.addView(bindQueueRow(item, container) { refreshQueueList() })
        }
    }

    /** One queue row (dialog + inline active section share this),
     *  v1.15.33 screenshot style: thumbnail, title, downloaded /
     *  total, thin bar, status line. No big PAUSE button — tapping
     *  the row or the status line toggles pause/resume (the whole
     *  row is the target, so a tap cannot miss), and the menu dots
     *  carry Pause/Resume + Cancel/Remove. Rows are updated in
     *  place every second (v1.15.32), so taps are never eaten. */
    private fun bindQueueRow(
        item: QueueItem,
        parent: ViewGroup,
        refresh: () -> Unit
    ): View {
        val row = LayoutInflater.from(this)
            .inflate(R.layout.item_queue, parent, false)
        row.findViewById<TextView>(R.id.queueTitle).text = item.title
        // Quality overlay from the chosen download quality; BEST
        // has no fixed height, so no label rather than a guess.
        val qualityLabel = when (item.quality.name) {
            "P144" -> "144P"
            "P360" -> "360P"
            "P480" -> "480P"
            "P720" -> "720P"
            "P1080" -> "1080P"
            else -> null
        }
        row.findViewById<TextView>(R.id.queueQuality).apply {
            text = qualityLabel ?: ""
            visibility = if (qualityLabel != null) View.VISIBLE else View.GONE
        }
        loadQueueThumbnail(item, row)
        updateQueueRowProgress(row, item)
        val toggle = View.OnClickListener { toggleQueueItem(item, refresh) }
        row.setOnClickListener(toggle)
        row.findViewById<View>(R.id.queueStatusRow).setOnClickListener(toggle)
        row.findViewById<ImageButton>(R.id.queueMenuButton)
            .setOnClickListener { showQueueMenu(item, it, refresh) }
        return row
    }

    /** Pause a running/queued item, resume a paused/failed one.
     *  Reads the item fresh from the queue so a stale row copy
     *  can never toggle the wrong way. */
    private fun toggleQueueItem(item: QueueItem, refresh: () -> Unit) {
        val queue = DownloadQueue(this)
        val fresh = queue.load().firstOrNull { it.id == item.id } ?: return
        when (fresh.status) {
            QueueStatus.QUEUED, QueueStatus.DOWNLOADING -> {
                // The drain worker sees PAUSED at the next buffer
                // and aborts, keeping the .part file.
                queue.update(fresh.id) {
                    it.copy(status = QueueStatus.PAUSED, speedBytesPerSec = 0)
                }
            }
            QueueStatus.PAUSED, QueueStatus.FAILED -> {
                queue.update(fresh.id) {
                    it.copy(
                        status = QueueStatus.QUEUED,
                        error = null,
                        speedBytesPerSec = 0
                    )
                }
                DownloadNotifications.requestPermissionIfNeeded(this)
                DownloadWorker.enqueueDrainWork(
                    this, AppSettings(this).wifiOnlyDownloads
                )
            }
            QueueStatus.DONE -> return
        }
        refresh()
    }

    private fun showQueueMenu(item: QueueItem, anchor: View, refresh: () -> Unit) {
        val queue = DownloadQueue(this)
        val fresh = queue.load().firstOrNull { it.id == item.id } ?: item
        val popup = PopupMenu(this, anchor)
        when (fresh.status) {
            QueueStatus.QUEUED, QueueStatus.DOWNLOADING ->
                popup.menu.add(0, 1, 0, getString(R.string.queue_pause))
            QueueStatus.PAUSED, QueueStatus.FAILED ->
                popup.menu.add(0, 1, 0, getString(R.string.queue_resume))
            QueueStatus.DONE -> {}
        }
        popup.menu.add(0, 2, 1, getString(R.string.queue_cancel))
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> {
                    toggleQueueItem(fresh, refresh)
                    true
                }
                2 -> {
                    // Removing the downloading item also cancels
                    // its engine run and its notification.
                    queue.remove(fresh.id)
                    DownloadNotifications.cancel(this, fresh.id)
                    refresh()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /** Queue thumbnail: the video's own YouTube thumbnail when the
     *  queue id is a video id; otherwise the download icon box
     *  stays. Never a fake image. */
    private fun loadQueueThumbnail(item: QueueItem, row: View) {
        if (!item.id.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        val image = row.findViewById<ImageView>(R.id.queueThumb)
        val icon = row.findViewById<ImageView>(R.id.queueThumbIcon)
        val url = "https://i.ytimg.com/vi/${item.id}/hqdefault.jpg"
        image.tag = url
        thumbCache.get(url)?.let {
            image.setImageBitmap(it)
            icon.visibility = View.GONE
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                java.net.URL(url).openStream().use {
                    android.graphics.BitmapFactory.decodeStream(it)
                }
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) {
                thumbCache.put(url, bitmap)
                withContext(Dispatchers.Main) {
                    if (image.tag == url) {
                        image.setImageBitmap(bitmap)
                        icon.visibility = View.GONE
                    }
                }
            }
        }
    }

    /** Progress-only refresh of an existing queue row: size line,
     *  bar and status line — the row and its tap targets are never
     *  rebuilt, so a tap in progress is never eaten by the 1 s
     *  refresh. Paused keeps size/bar and shows the pause icon +
     *  red "Paused", screenshot style. */
    private fun updateQueueRowProgress(row: View, item: QueueItem) {
        val sizeView = row.findViewById<TextView>(R.id.queueSize)
        sizeView.text = when {
            item.totalBytes > 0 ->
                "${formatBytes(item.bytesDownloaded)} / ${formatBytes(item.totalBytes)}"
            item.bytesDownloaded > 0 -> formatBytes(item.bytesDownloaded)
            else -> ""
        }
        val statusView = row.findViewById<TextView>(R.id.queueStatus)
        statusView.text = queueStatusText(item)
        val statusIcon = row.findViewById<ImageView>(R.id.queueStatusIcon)
        when (item.status) {
            QueueStatus.PAUSED, QueueStatus.FAILED -> {
                // Ruki hui: pause icon + laal "Paused" (screenshot).
                statusIcon.setImageResource(R.drawable.ic_pause_red)
                statusIcon.visibility = View.VISIBLE
                statusView.setTextColor(
                    ContextCompat.getColor(this, R.color.lt_red)
                )
            }
            QueueStatus.DOWNLOADING, QueueStatus.QUEUED -> {
                // Chal rahi: play icon = tap to pause is one tap
                // away; status carries percent + speed.
                statusIcon.setImageResource(R.drawable.ic_play_red)
                statusIcon.visibility = View.VISIBLE
                statusView.setTextColor(
                    ContextCompat.getColor(this, R.color.lt_text_secondary)
                )
            }
            QueueStatus.DONE -> {
                statusIcon.visibility = View.GONE
                statusView.setTextColor(
                    ContextCompat.getColor(this, R.color.lt_text_secondary)
                )
            }
        }
        val progressBar =
            row.findViewById<android.widget.ProgressBar>(R.id.queueProgress)
        val showProgress = item.status == QueueStatus.DOWNLOADING ||
            item.status == QueueStatus.PAUSED
        if (showProgress && item.totalBytes > 0) {
            val percent =
                (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                    .coerceIn(0, 100)
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = false
            progressBar.progress = percent
        } else if (item.status == QueueStatus.DOWNLOADING) {
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = true
        } else {
            progressBar.visibility = View.GONE
        }
    }

    private fun queueStatusText(item: QueueItem): String {
        return when (item.status) {
            QueueStatus.QUEUED -> getString(R.string.queue_queued)
            QueueStatus.DOWNLOADING -> {
                // Percent + speed on the status line; the MB line
                // above carries downloaded / total. Unknown total:
                // speed only, never a made-up percent.
                if (item.totalBytes > 0) {
                    val percent =
                        (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                            .coerceIn(0, 100)
                    "Downloading\u2026 $percent% \u2022 " +
                        "${formatBytes(item.speedBytesPerSec)}/s"
                } else {
                    "Downloading\u2026 ${formatBytes(item.speedBytesPerSec)}/s"
                }
            }
            QueueStatus.PAUSED -> getString(R.string.queue_paused)
            QueueStatus.DONE -> getString(R.string.queue_done)
            QueueStatus.FAILED -> getString(
                R.string.queue_failed, item.error ?: "?"
            )
        }
    }

    /** "62.0 MB" / "850 KB" for progress + speed lines. */
    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.0f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    private class FilesAdapter(
        private val files: List<LocalFile>,
        private val onPlay: (LocalFile) -> Unit,
        private val onMenu: (LocalFile, View) -> Unit,
        private val onThumb: (LocalFile, ImageView, ImageView) -> Unit
    ) : RecyclerView.Adapter<FilesAdapter.FileViewHolder>() {

        class FileViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.fileTitle)
            val meta: TextView = view.findViewById(R.id.fileMeta)
            val menuButton: ImageButton = view.findViewById(R.id.fileMenuButton)
            val thumb: ImageView = view.findViewById(R.id.fileThumb)
            val thumbIcon: ImageView = view.findViewById(R.id.fileThumbIcon)
            val quality: TextView = view.findViewById(R.id.fileQuality)
            val duration: TextView = view.findViewById(R.id.fileDuration)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_file, parent, false)
            return FileViewHolder(view)
        }

        override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
            val file = files[position]
            holder.title.text = file.displayName
            // Screenshot meta: "62.0 MB | MP4 | 2026-12-31" — all
            // from the real file; a missing piece is left out.
            val ext = file.displayName.substringAfterLast('.', "")
                .uppercase(Locale.US)
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(Date(file.dateAddedSeconds * 1000))
            holder.meta.text = listOf(
                formatFileSize(file.sizeBytes), ext, date
            ).filter { it.isNotBlank() }.joinToString(" | ")
            // Thumbnail box fallback icon, then the real thumbnail
            // loads over it (v1.15.33).
            if (file.isAudio) {
                holder.thumb.setBackgroundResource(R.drawable.lt_thumb_audio)
                holder.thumbIcon.setImageResource(R.drawable.ic_music_note)
            } else {
                holder.thumb.setBackgroundResource(R.drawable.lt_thumb_video)
                holder.thumbIcon.setImageResource(R.drawable.ic_play_white)
            }
            onThumb(file, holder.thumb, holder.thumbIcon)
            // Quality overlay from the file's real height.
            val qualityLabel = qualityLabel(file.height)
            holder.quality.text = qualityLabel ?: ""
            holder.quality.visibility =
                if (qualityLabel != null) View.VISIBLE else View.GONE
            val durationLabel = durationLabel(file.durationMs)
            holder.duration.text = durationLabel ?: ""
            holder.duration.visibility =
                if (durationLabel != null) View.VISIBLE else View.GONE
            holder.itemView.setOnClickListener { onPlay(file) }
            holder.menuButton.setOnClickListener { onMenu(file, it) }
        }

        override fun getItemCount(): Int = files.size

        private fun qualityLabel(height: Int): String? = when {
            height >= 2160 -> "4K"
            height >= 1440 -> "1440P"
            height >= 1080 -> "1080P"
            height >= 720 -> "720P"
            height >= 480 -> "480P"
            height >= 360 -> "360P"
            height > 0 -> "${height}P"
            else -> null
        }

        private fun durationLabel(durationMs: Long): String? {
            if (durationMs <= 0) return null
            val totalSeconds = durationMs / 1000
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) {
                "%d:%02d:%02d".format(hours, minutes, seconds)
            } else {
                "%d:%02d".format(minutes, seconds)
            }
        }

        private fun formatFileSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return "%.1f KB".format(kb)
            val mb = kb / 1024.0
            if (mb < 1024) return "%.1f MB".format(mb)
            return "%.2f GB".format(mb / 1024.0)
        }
    }

    companion object {
        private const val MENU_PLAY_ID = 1
        private const val MENU_PLAY_AS_MUSIC_ID = 2
        private const val MENU_RENAME_ID = 3
        private const val MENU_DELETE_ID = 4
        private const val MENU_SHARE_ID = 5
    }
}
