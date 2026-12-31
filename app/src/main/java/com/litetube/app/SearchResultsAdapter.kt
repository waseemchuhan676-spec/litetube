package com.litetube.app

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Formats seconds as H:MM:SS (or M:SS under one hour) for result rows. */
fun formatDuration(totalSeconds: Long): String {
    if (totalSeconds <= 0) return ""
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/**
 * Search results adapter. Each video is a flat YouTube-style row
 * (v1.13.9 — was a vertical CARD, v1.6.0 VidMate reference): a
 * full-width 16:9 thumbnail on top, then the channel avatar + title
 * + channel • duration below, and a download icon + ⋮ button on the
 * meta line. No card container, no border, no box background. The
 * whole row is one tap target (a single tap starts playback at once);
 * the download icon and the ⋮ button are two extra focus stops per row.
 *
 * Focus chain per row: row --RIGHT--> download button --RIGHT-->
 * ⋮ button; LEFT walks back the same way (handled in code below,
 * because a button cannot resolve its parent row by id —
 * findViewById only searches downwards). UP/DOWN fall through to the
 * list's normal geometric row-to-row movement.
 *
 * Thumbnails (v1.4.0, 16:9 rows in v1.6.0): each row shows the
 * video's 16:9 thumbnail (usually mqdefault.jpg, 320x180), loaded by
 * the shared [thumbnailLoader] (one 12 MB cache for both lists,
 * v1.13.10). The loader tags the ImageView with the URL, so a
 * recycled row never shows a stale image; an empty/failed thumbnail
 * leaves the light-grey placeholder background visible. In-flight
 * loads are cancelled in onViewRecycled (v1.13.10), so a fast scroll
 * never queues stale downloads behind the visible rows.
 *
 * Avatar (v1.13.9): no avatar URL exists in the data, so the avatar
 * is the channel's first letter on a grey circle.
 */
class SearchResultsAdapter(
    private val onItemClick: (VideoItem) -> Unit,
    private val onMenuClick: (VideoItem, View) -> Unit,
    private val onDownloadClick: (VideoItem) -> Unit,
    private val thumbnailLoader: ThumbnailLoader
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<VideoItem> = emptyList()
    /** "Continue watching" section (v1.13.0, §4): header text + the
     *  history cards above the feed. Empty when there is no history. */
    private var headerText: String? = null
    private var headerItems: List<VideoItem> = emptyList()

    fun submit(newItems: List<VideoItem>) {
        headerText = null
        headerItems = emptyList()
        skeletonCount = 0
        items = newItems
        notifyDataSetChanged()
    }

    /** Feed with a header section on top (v1.13.0, §4). */
    fun submitWithHeader(
        header: String,
        headerItems: List<VideoItem>,
        newItems: List<VideoItem>
    ) {
        headerText = header
        this.headerItems = headerItems
        skeletonCount = 0
        items = newItems
        notifyDataSetChanged()
    }

    /** Endless scroll (v1.15.24): appends one load-more batch with
     *  a range insert (no full rebind, scroll position untouched).
     *  Repeats by video id are dropped here too, so a caller bug
     *  can never show the same video twice. Returns how many rows
     *  were actually added. */
    fun appendItems(newItems: List<VideoItem>): Int {
        if (skeletonCount > 0) return 0
        val seen = currentVideoIds().toHashSet()
        val fresh = newItems.filter { seen.add(videoIdOf(it.url)) }
        if (fresh.isEmpty()) return 0
        val start = itemCount
        items = items + fresh
        notifyItemRangeInserted(start, fresh.size)
        return fresh.size
    }

    /** Video ids currently on screen (header section included). */
    fun currentVideoIds(): Set<String> =
        (headerItems + items).mapTo(HashSet()) { videoIdOf(it.url) }

    /** Skeleton loading cards (v1.13.2, Issue 1): grey placeholder rows
     *  while the home feed loads and there is no cached feed to show.
     *  Cleared by any submit()/submitWithHeader() or hideSkeletons(). */
    private var skeletonCount = 0

    fun showSkeletons(count: Int) {
        headerText = null
        headerItems = emptyList()
        items = emptyList()
        skeletonCount = count
        notifyDataSetChanged()
    }

    fun hideSkeletons() {
        if (skeletonCount == 0) return
        skeletonCount = 0
        notifyDataSetChanged()
    }

    class ResultViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val thumbnail: ImageView = view.findViewById(R.id.resultThumbnail)
        val avatar: TextView = view.findViewById(R.id.resultAvatar)
        val avatarImage: ImageView = view.findViewById(R.id.resultAvatarImage)
        val title: TextView = view.findViewById(R.id.resultTitle)
        val meta: TextView = view.findViewById(R.id.resultMeta)
        val durationBadge: TextView = view.findViewById(R.id.resultDurationBadge)
        val viewsBadge: TextView = view.findViewById(R.id.resultViewsBadge)
        val downloadButton: ImageButton = view.findViewById(R.id.rowDownloadButton)
        val menuButton: ImageButton = view.findViewById(R.id.rowMenuButton)
    }

    class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.sectionHeaderTitle)
    }

    /** Skeleton placeholder row (v1.13.2): static grey layout, no views
     *  to bind and no listeners — onBindViewHolder returns early. */
    class SkeletonViewHolder(view: View) : RecyclerView.ViewHolder(view)

    /** The video at [position], or null for the header row itself. */
    private fun itemAt(position: Int): VideoItem? {
        val headerCount = if (headerText != null) 1 else 0
        return when {
            position < headerCount -> null
            position < headerCount + headerItems.size ->
                headerItems[position - headerCount]
            else -> items.getOrNull(position - headerCount - headerItems.size)
        }
    }

    override fun getItemViewType(position: Int): Int =
        when {
            skeletonCount > 0 -> VIEW_TYPE_SKELETON
            headerText != null && position == 0 -> VIEW_TYPE_HEADER
            else -> VIEW_TYPE_ITEM
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            VIEW_TYPE_HEADER -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_section_header, parent, false)
                HeaderViewHolder(view)
            }
            VIEW_TYPE_SKELETON -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_skeleton, parent, false)
                SkeletonViewHolder(view)
            }
            else -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_result, parent, false)
                ResultViewHolder(view)
            }
        }
    }

    /** Cancel the row's in-flight thumbnail load when the row is
     *  recycled (v1.13.10): a fast scroll used to queue stale
     *  downloads behind the visible rows' thumbnails, so rows sat on
     *  the grey placeholder while re-fetching. */
    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is ResultViewHolder) {
            thumbnailLoader.cancel(holder.thumbnail)
            thumbnailLoader.cancel(holder.avatarImage)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        // Skeleton rows are static placeholders: nothing to bind, no
        // listeners — a tap on one does nothing.
        if (holder is SkeletonViewHolder) return
        if (holder is HeaderViewHolder) {
            holder.title.text = headerText
            return
        }
        val resultHolder = holder as ResultViewHolder
        val item = itemAt(position) ?: return
        thumbnailLoader.load(item.thumbnailUrl, resultHolder.thumbnail)
        // Avatar (v1.13.9): the channel's first letter — no avatar URL
        // exists in the data.
        resultHolder.avatar.text =
            item.uploader.firstOrNull()?.uppercaseChar()?.toString() ?: ""
        // (v1.15.21) No channel photo in the data: a stable colour
        // per channel name instead of the same grey for everyone.
        resultHolder.avatar.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(avatarColor(item.uploader))
        }
        // (v1.15.23) Real channel photo on top of the letter when
        // the data has one; letter stays as the fallback.
        if (item.uploaderAvatarUrl.isNotBlank()) {
            resultHolder.avatarImage.visibility = View.VISIBLE
            thumbnailLoader.load(item.uploaderAvatarUrl, resultHolder.avatarImage)
        } else {
            thumbnailLoader.cancel(resultHolder.avatarImage)
            resultHolder.avatarImage.setImageDrawable(null)
            resultHolder.avatarImage.visibility = View.GONE
        }
        resultHolder.title.text = item.title
        val duration = formatDuration(item.durationSeconds)
        resultHolder.durationBadge.text = duration
        resultHolder.durationBadge.visibility =
            if (duration.isEmpty()) View.GONE else View.VISIBLE
        // (v1.15.34, user screenshot) Views live on the thumbnail's
        // bottom-left badge ("18M views"), duration bottom-right;
        // meta below shows channel • age only.
        val views = formatViewCount(item.viewCount)
        resultHolder.viewsBadge.text = views
        resultHolder.viewsBadge.visibility =
            if (views.isEmpty()) View.GONE else View.VISIBLE
        resultHolder.meta.text = listOf(
            item.uploader,
            formatUploadAge(item.uploadAge)
        ).filter { it.isNotBlank() }.joinToString(" • ")
        resultHolder.itemView.setOnClickListener { onItemClick(item) }
        resultHolder.downloadButton.setOnClickListener { onDownloadClick(item) }
        resultHolder.menuButton.setOnClickListener { onMenuClick(item, it) }
        // D-Pad: RIGHT walks row -> download icon -> ⋮ button (the XML
        // nextFocusRight is the same route; this is the deterministic
        // fallback). LEFT walks back the same way.
        resultHolder.itemView.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                event.action == KeyEvent.ACTION_DOWN
            ) {
                resultHolder.downloadButton.requestFocus()
                true
            } else {
                false
            }
        }
        resultHolder.downloadButton.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    resultHolder.menuButton.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    resultHolder.itemView.requestFocus()
                    true
                }
                else -> false
            }
        }
        resultHolder.menuButton.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                event.action == KeyEvent.ACTION_DOWN
            ) {
                resultHolder.downloadButton.requestFocus()
                true
            } else {
                false
            }
        }
    }

    override fun getItemCount(): Int =
        if (skeletonCount > 0) skeletonCount
        else items.size + headerItems.size + if (headerText != null) 1 else 0

    companion object {
        private val AVATAR_COLORS = intArrayOf(
            0xFFC62828.toInt(), 0xFF6A1B9A.toInt(), 0xFF1565C0.toInt(),
            0xFF00838F.toInt(), 0xFF2E7D32.toInt(), 0xFFEF6C00.toInt(),
            0xFF4E342E.toInt(), 0xFF37474F.toInt()
        )

        fun avatarColor(name: String): Int =
            if (name.isBlank()) Color.GRAY
            else AVATAR_COLORS[(name.hashCode() and Int.MAX_VALUE) % AVATAR_COLORS.size]

        /** "7d ago" / "2 weeks ago" (v1.15.22): extractor sometimes
         *  gives a raw ISO date ("2026-12-19T21:30:10-08:00") instead
         *  of "7 days ago" — parse it, never show the raw string.
         *  Already-human text passes through unchanged. */
        fun formatUploadAge(raw: String): String {
            val text = raw.trim()
            if (text.isEmpty()) return ""
            val iso = Regex("""(\d{4})-(\d{2})-(\d{2})""").find(text)
                ?: return shortenAge(text)
            return try {
                val cal = java.util.Calendar.getInstance()
                cal.set(
                    iso.groupValues[1].toInt(),
                    iso.groupValues[2].toInt() - 1,
                    iso.groupValues[3].toInt(), 0, 0, 0
                )
                val days = ((System.currentTimeMillis() - cal.timeInMillis) /
                    86_400_000L).coerceAtLeast(0)
                when {
                    days <= 0L -> "today"
                    days == 1L -> "1d ago"
                    days < 7 -> "${days}d ago"
                    days < 30 -> "${days / 7}w ago"
                    days < 365 -> "${days / 30}mo ago"
                    else -> "${days / 365}y ago"
                }
            } catch (e: Exception) {
                ""
            }
        }

        /** Shortens extractor age text so the meta line fits
         *  (v1.15.24): "3 years ago" -> "3y ago", "Streamed 2 days
         *  ago" -> "2d ago". Unrecognised text passes through. */
        fun shortenAge(text: String): String {
            val m = Regex(
                """(\d+)\s*(second|minute|hour|day|week|month|year)s?\s+ago""",
                RegexOption.IGNORE_CASE
            ).find(text) ?: return text
            val unit = when (m.groupValues[2].lowercase()) {
                "second" -> "s"
                "minute" -> "m"
                "hour" -> "h"
                "day" -> "d"
                "week" -> "w"
                "month" -> "mo"
                else -> "y"
            }
            return "${m.groupValues[1]}$unit ago"
        }

        private fun trimZero(text: String): String =
            if (text.endsWith(".0")) text.dropLast(2) else text

        /** "703K views" / "18M views"; empty when unknown. */
        fun formatViewCount(count: Long): String = when {
            count < 0 -> ""
            count >= 1_000_000_000 -> trimZero("%.1f".format(count / 1e9)) + "B views"
            count >= 1_000_000 -> trimZero("%.1f".format(count / 1e6)) + "M views"
            count >= 1_000 -> "%dK views".format(count / 1_000)
            else -> "$count views"
        }

        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_ITEM = 1
        private const val VIEW_TYPE_SKELETON = 2
    }
}
