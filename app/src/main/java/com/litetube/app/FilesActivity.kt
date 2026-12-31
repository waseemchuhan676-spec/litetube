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
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.DateFormat
import java.util.Date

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
 * "convert to music" and the private / locked folder.
 */
class FilesActivity : AppCompatActivity() {

    data class LocalFile(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateAddedSeconds: Long,
        val isAudio: Boolean
    )

    private enum class Tab { DOWNLOADS, VIDEOS, MUSIC }

    private var currentTab = Tab.DOWNLOADS
    private val files = mutableListOf<LocalFile>()
    private lateinit var adapter: FilesAdapter
    private lateinit var emptyText: TextView
    private lateinit var tabDownloads: Button
    private lateinit var tabVideos: Button
    private lateinit var tabMusic: Button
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
        setContentView(R.layout.activity_files)

        tabDownloads = findViewById(R.id.filesTabDownloads)
        tabVideos = findViewById(R.id.filesTabVideos)
        tabMusic = findViewById(R.id.filesTabMusic)
        tabDownloads.setOnClickListener { selectTab(Tab.DOWNLOADS) }
        tabVideos.setOnClickListener { selectTab(Tab.VIDEOS) }
        tabMusic.setOnClickListener { selectTab(Tab.MUSIC) }

        activeScroll = findViewById(R.id.filesActiveScroll)
        activeContainer = findViewById(R.id.filesActiveDownloads)
        emptyText = findViewById(R.id.filesEmptyText)
        val list = findViewById<RecyclerView>(R.id.filesList)
        list.layoutManager = LinearLayoutManager(this)
        adapter = FilesAdapter(
            files,
            onPlay = { playFile(it) },
            onMenu = { file, anchor -> showFileMenu(file, anchor) }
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
        // (v1.15.30) Pill tab bar: red gradient selected, clear idle.
        val selectedText = ContextCompat.getColor(this, R.color.lt_surface)
        val idleText = ContextCompat.getColor(this, R.color.lt_text_primary)
        val tabs = listOf(
            tabDownloads to Tab.DOWNLOADS,
            tabVideos to Tab.VIDEOS,
            tabMusic to Tab.MUSIC
        )
        for ((button, tab) in tabs) {
            val selected = tab == currentTab
            button.setBackgroundResource(
                if (selected) R.drawable.lt_tab_selected else R.drawable.lt_tab_idle
            )
            button.setTextColor(if (selected) selectedText else idleText)
        }
    }

    private fun loadFiles() {
        files.clear()
        files.addAll(queryLiteTubeFiles(currentTab))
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
        val items = DownloadQueue(this).load()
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
            activeContainer.addView(TextView(this).apply {
                text = getString(R.string.files_active_downloads)
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@FilesActivity, R.color.lt_text_primary))
                setPadding(4, 0, 0, 10)
            })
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
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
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
        val cursor = contentResolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
        ) ?: return result
        cursor.use {
            val idIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            val sizeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            val dateIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val typeIndex = it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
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
                        isAudio = mediaType == audioType
                    )
                )
            }
        }
        return result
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

    /** One queue row (dialog + inline active section share this):
     *  title, status with progress/speed, bar, Pause/Resume/Remove. */
    private fun bindQueueRow(
        item: QueueItem,
        parent: ViewGroup,
        refresh: () -> Unit
    ): View {
        val queue = DownloadQueue(this)
        val row = LayoutInflater.from(this)
            .inflate(R.layout.item_queue, parent, false)
        val titleView = row.findViewById<TextView>(R.id.queueTitle)
        val actionButton = row.findViewById<Button>(R.id.queueActionButton)
        val removeButton = row.findViewById<Button>(R.id.queueRemoveButton)
        titleView.text = item.title
        updateQueueRowProgress(row, item)
        when (item.status) {
            QueueStatus.QUEUED, QueueStatus.DOWNLOADING -> {
                actionButton.text = getString(R.string.queue_pause)
                actionButton.setOnClickListener {
                    // The drain worker sees PAUSED at the next
                    // buffer and aborts, keeping the .part file.
                    queue.update(item.id) {
                        it.copy(status = QueueStatus.PAUSED, speedBytesPerSec = 0)
                    }
                    refresh()
                }
            }
            QueueStatus.PAUSED, QueueStatus.FAILED -> {
                actionButton.text = getString(R.string.queue_resume)
                actionButton.setOnClickListener {
                    queue.update(item.id) {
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
                    refresh()
                }
            }
            QueueStatus.DONE -> {
                actionButton.visibility = View.GONE
            }
        }
        removeButton.setOnClickListener {
            // Removing the downloading item also cancels its
            // engine run (the row disappears under it).
            queue.remove(item.id)
            DownloadNotifications.cancel(this, item.id)
            refresh()
        }
        return row
    }

    /** Progress-only refresh of an existing queue row (v1.15.32):
     *  status line, big percent and bar — buttons untouched, so a
     *  tap in progress is never eaten by the 1 s refresh. Paused
     *  keeps its percent/bar/MB instead of going blank. */
    private fun updateQueueRowProgress(row: View, item: QueueItem) {
        row.findViewById<TextView>(R.id.queueStatus).text =
            queueStatusText(item)
        val percentView = row.findViewById<TextView>(R.id.queuePercent)
        val progressBar =
            row.findViewById<android.widget.ProgressBar>(R.id.queueProgress)
        val showProgress = item.status == QueueStatus.DOWNLOADING ||
            item.status == QueueStatus.PAUSED
        if (showProgress && item.totalBytes > 0) {
            val percent =
                (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                    .coerceIn(0, 100)
            percentView.text = "$percent%"
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = false
            progressBar.progress = percent
        } else if (item.status == QueueStatus.DOWNLOADING) {
            percentView.text = ""
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = true
        } else {
            percentView.text = ""
            progressBar.visibility = View.GONE
        }
    }

    private fun queueStatusText(item: QueueItem): String {
        return when (item.status) {
            QueueStatus.QUEUED -> getString(R.string.queue_queued)
            QueueStatus.DOWNLOADING -> {
                // (v1.15.29) Percent + downloaded/total + speed.
                // Unknown total: downloaded + speed only, never a
                // made-up percent.
                if (item.totalBytes > 0) {
                    val percent =
                        (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                            .coerceIn(0, 100)
                    getString(
                        R.string.queue_downloading_detail,
                        percent,
                        formatBytes(item.bytesDownloaded),
                        formatBytes(item.totalBytes),
                        formatBytes(item.speedBytesPerSec)
                    )
                } else {
                    getString(
                        R.string.queue_downloading_unknown_total,
                        formatBytes(item.bytesDownloaded),
                        formatBytes(item.speedBytesPerSec)
                    )
                }
            }
            QueueStatus.PAUSED -> if (item.totalBytes > 0) {
                getString(
                    R.string.queue_paused_detail,
                    (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                        .coerceIn(0, 100),
                    formatBytes(item.bytesDownloaded),
                    formatBytes(item.totalBytes)
                )
            } else {
                getString(R.string.queue_paused)
            }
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
        private val onMenu: (LocalFile, View) -> Unit
    ) : RecyclerView.Adapter<FilesAdapter.FileViewHolder>() {

        class FileViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.fileTitle)
            val meta: TextView = view.findViewById(R.id.fileMeta)
            val menuButton: ImageButton = view.findViewById(R.id.fileMenuButton)
            val thumbIcon: android.widget.ImageView =
                view.findViewById(R.id.fileThumbIcon)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_file, parent, false)
            return FileViewHolder(view)
        }

        override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
            val file = files[position]
            holder.title.text = file.displayName
            val size = formatFileSize(file.sizeBytes)
            val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
                .format(Date(file.dateAddedSeconds * 1000))
            holder.meta.text = "$size • $date"
            // (v1.15.30) Thumbnail box: navy + play for video,
            // red/orange + music note for audio.
            if (file.isAudio) {
                holder.thumbIcon.setBackgroundResource(R.drawable.lt_thumb_audio)
                holder.thumbIcon.setImageResource(R.drawable.ic_music_note)
            } else {
                holder.thumbIcon.setBackgroundResource(R.drawable.lt_thumb_video)
                holder.thumbIcon.setImageResource(R.drawable.ic_play_white)
            }
            holder.itemView.setOnClickListener { onPlay(file) }
            holder.menuButton.setOnClickListener { onMenu(file, it) }
        }

        override fun getItemCount(): Int = files.size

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
