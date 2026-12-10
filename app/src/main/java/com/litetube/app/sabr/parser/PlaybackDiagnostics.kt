/*
 * (v1.15.10) Playback diagnostics — the PERSISTED debug snapshot.
 *
 * Why this exists: the mistakes audit (9 Dec 2026) found that every
 * ladder rebuild constructs a fresh SabrClient, whose init resets
 * the companion debug snapshot — so the facts of a failed play were
 * wiped before anyone could read them. v1.15.9's SabrProbe fixed
 * the in-memory half (it survives client resets), but a probe still
 * dies with the process. This object is the durable half: every
 * probe/error/video update is written to a file in app internal
 * storage at once, and the "Copy diagnostics" button reads that
 * file back — never a fresh in-memory client.
 *
 * Contents are diagnostics only: error code + cause class, video
 * id + title, selected itags, the segment facts the probe recorded
 * (first bytes hex, sizes, compression, init flag, guard refusal),
 * the manifest representation list, the attempt trail, the branch
 * that played, app + config versions, Android version, timestamp.
 * (v1.15.11) Plus three path markers: merged subtitle count,
 * chunk-source entry, and open() attempt — so the next capture
 * shows WHERE a failure lives, not just that it happened.
 * NO token, NO URL, NO media bytes, NO account info, NO user data.
 * No network, no analytics, no new permissions.
 */
package com.litetube.app.sabr.parser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import com.litetube.app.BuildConfig
import com.litetube.app.R
import com.litetube.app.RemoteConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PlaybackDiagnostics {
    private const val FILE_NAME = "litetube-diagnostics.txt"
    private const val TMP_NAME = "litetube-diagnostics.tmp"
    const val NO_DIAGNOSTICS_TEXT = "No playback diagnostics yet."

    private val lock = Any()

    /** App internal storage dir, set once from LiteTubeApp.onCreate.
     *  Null until then: persist() is a no-op and the text is built
     *  from the in-memory fields only. */
    @Volatile
    private var storageDir: File? = null

    @Volatile
    var videoId: String? = null
        private set
    @Volatile
    var videoTitle: String? = null
        private set
    @Volatile
    var manifestReps: String? = null
        private set
    @Volatile
    var branch: String? = null
        private set
    @Volatile
    var lastErrorCode: Int? = null
        private set
    @Volatile
    var lastErrorName: String? = null
        private set
    @Volatile
    var lastErrorCause: String? = null
        private set
    @Volatile
    var trail: String? = null
        private set
    /** (v1.15.11) How many subtitle sources were merged into the
     *  current attempt (0 when subtitles are off) — recorded in
     *  playSource, so a failing attempt shows whether a subtitle
     *  child source was even in play. */
    @Volatile
    var subtitleCount: Int? = null
        private set
    @Volatile
    var lastUpdatedMs: Long = 0L
        private set

    fun init(context: Context) {
        storageDir = context.applicationContext.filesDir
    }

    /** A new video owns the snapshot: blank values never overwrite
     *  a known id/title (e.g. the SABR branch knows the id but not
     *  the title — the title recorded in playBestStream survives). */
    fun recordVideo(id: String?, title: String?) {
        if (!id.isNullOrBlank()) videoId = id
        if (!title.isNullOrBlank()) videoTitle = title
        persist()
    }

    fun recordManifestReps(reps: String?) {
        if (!reps.isNullOrBlank()) manifestReps = reps
        persist()
    }

    fun recordBranch(value: String?) {
        if (!value.isNullOrBlank()) branch = value
        persist()
    }

    fun recordError(code: Int, name: String, cause: String?) {
        lastErrorCode = code
        lastErrorName = name
        lastErrorCause = cause
        persist()
    }

    fun recordTrail(value: String?) {
        trail = value
        persist()
    }

    fun recordSubtitleMerged(count: Int) {
        subtitleCount = count
        persist()
    }

    /** True when any playback fact has been recorded at all. */
    fun hasAnything(): Boolean = videoId != null || videoTitle != null ||
        manifestReps != null || branch != null || lastErrorCode != null ||
        trail != null || subtitleCount != null ||
        SabrProbe.chunkSourceCalled || SabrProbe.openAttemptItag != null ||
        SabrProbe.videoItag != null ||
        SabrProbe.audioItag != null || SabrProbe.firstBytes != null

    /** The full diagnostics text, built from the in-memory fields
     *  plus the live probe. Unknown fields render as "unknown" —
     *  never invented. */
    fun buildText(): String {
        val timeMs = if (lastUpdatedMs > 0) lastUpdatedMs else System.currentTimeMillis()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))
        val config = RemoteConfig.active
        val out = StringBuilder()
        out.appendLine("LiteTube diagnostics")
        out.appendLine("app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        out.appendLine(
            "config: cfg=v${config.version} client=${config.client} " +
                "fallback=[${config.fallbackOrder.joinToString(", ")}]"
        )
        out.appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        out.appendLine("time: $time")
        out.appendLine("video: ${videoTitle ?: "unknown"} (id=${videoId ?: "unknown"})")
        out.appendLine("branch: ${branch ?: "unknown"}")
        out.appendLine("subs: ${subtitleCount ?: "unknown"}")
        out.appendLine("trail: ${trail?.takeIf { it.isNotBlank() } ?: "none"}")
        if (lastErrorCode != null) {
            out.appendLine(
                "error: $lastErrorCode ${lastErrorName ?: ""}".trimEnd() +
                    (lastErrorCause?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            )
        } else {
            out.appendLine("error: none recorded")
        }
        val probeVideo = SabrProbe.videoItag
        val probeAudio = SabrProbe.audioItag
        val sabr = StringBuilder("sabr:")
        if (probeVideo != null) sabr.append(" videoItag=$probeVideo")
        if (probeAudio != null) sabr.append(" audioItag=$probeAudio")
        if (SabrProbe.compression != null) sabr.append(" compression=${SabrProbe.compression}")
        if (SabrProbe.declaredCompression != null) {
            sabr.append(" declared=${SabrProbe.declaredCompression}")
        }
        if (SabrProbe.lastSegmentSequence != null) sabr.append(" seq=${SabrProbe.lastSegmentSequence}")
        if (SabrProbe.firstBytes != null) sabr.append(" firstBytes=${SabrProbe.firstBytes}")
        if (SabrProbe.segmentBytes != null) sabr.append(" segBytes=${SabrProbe.segmentBytes}")
        if (SabrProbe.segmentIsInit == true) sabr.append(" init=true")
        if (SabrProbe.refusedNonMedia) sabr.append(" refused=non-media")
        // (v1.15.11) Path markers: did chunk loading start at all,
        // and was an open() attempted — shown only when they fired,
        // so their absence stays readable as "never reached".
        if (SabrProbe.chunkSourceCalled) sabr.append(" chunkSource=true")
        if (SabrProbe.openAttemptItag != null) {
            sabr.append(" openItag=${SabrProbe.openAttemptItag}")
            if (SabrProbe.openAttemptSeq != null) sabr.append(" openSeq=${SabrProbe.openAttemptSeq}")
        }
        out.appendLine(if (sabr.length > "sabr:".length) sabr.toString() else "sabr: no facts recorded")
        out.appendLine("manifest: ${manifestReps?.takeIf { it.isNotBlank() } ?: "none"}")
        return out.toString().trimEnd()
    }

    /** Write the current diagnostics text to app storage (temp file
     *  + rename, so a reader never sees a half-written snapshot).
     *  Never throws: diagnostics must never crash playback — a
     *  failed write just leaves the previous snapshot in place. */
    fun persist() {
        val dir = storageDir ?: return
        synchronized(lock) {
            lastUpdatedMs = System.currentTimeMillis()
            try {
                val tmp = File(dir, TMP_NAME)
                tmp.writeText(buildText())
                tmp.renameTo(File(dir, FILE_NAME))
            } catch (_: Exception) {
                // Leave the previous snapshot in place.
            }
        }
    }

    /** The diagnostics text for the button: the persisted snapshot
     *  file when it exists, the in-memory build when it does not,
     *  "No playback diagnostics yet." when nothing was ever
     *  recorded. Never a fresh in-memory client. */
    fun readDiagnosticsText(): String {
        val dir = storageDir
        if (dir != null) {
            try {
                val file = File(dir, FILE_NAME)
                if (file.exists()) {
                    val text = file.readText()
                    if (text.isNotBlank()) return text
                }
            } catch (_: Exception) {
                // Fall through to the in-memory build.
            }
        }
        return if (hasAnything()) buildText() else NO_DIAGNOSTICS_TEXT
    }

    /**
     * Copy the persisted diagnostics to the clipboard and open the
     * Android share sheet, so the user can send the text on
     * WhatsApp. Returns false when there is nothing to share yet —
     * the caller shows the "none yet" toast instead. No network.
     */
    fun copyAndShare(context: Context): Boolean {
        val text = readDiagnosticsText()
        if (text == NO_DIAGNOSTICS_TEXT) return false
        try {
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("LiteTube diagnostics", text))
        } catch (_: Exception) {
            // Clipboard unavailable: the share sheet still carries
            // the text.
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(
            Intent.createChooser(intent, context.getString(R.string.share_diagnostics))
        )
        Toast.makeText(context, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
        return true
    }
}
