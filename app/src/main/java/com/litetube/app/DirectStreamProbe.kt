package com.litetube.app

import java.io.IOException

/**
 * Pure-Kotlin first-bytes verdicts for direct (non-SABR) streams
 * (v1.15.6). The Guzarish 3003 on v1.15.5 proved the failing bytes
 * never reach the SABR diagnostics: the source is direct (the
 * long-press toast says "not a SABR stream"), and the direct path
 * had no byte capture at all. The recording data source
 * (PlayerManager) calls these on the first bytes ExoPlayer actually
 * reads; the overlay and the log then name the real bytes instead
 * of the opaque 3003. No Android classes here, so the unit tests
 * run on a plain JVM.
 */
object DirectStreamProbe {

    /** First [max] bytes as lowercase hex, no separators. */
    fun firstBytesHex(bytes: ByteArray, max: Int = 16): String =
        bytes.take(max).joinToString("") { "%02x".format(it) }

    /** Printable-ASCII snippet of the first bytes (v1.15.7): keeps
     *  bytes 0x20..0x7E, maps the rest to '.', so an XML document
     *  reads as text — `<?xml version="1.0" ...?><MPD` vs an error
     *  document — while binary bytes stay visible as dots. Capped
     *  at [max] bytes; the recording data source accumulates up to
     *  128 so the snippet names the document instead of only "<?x". */
    fun asciiSnippet(bytes: ByteArray, max: Int = 48): String =
        bytes.take(max).joinToString("") { b ->
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) c.toChar().toString() else "."
        }

    /** Headline of a text error body (v1.15.8): the XML declaration
     *  up to the first "?>" plus the root opening tag — `<?xml
     *  version="1.0" encoding="UTF-8"?><errors>` vs `...?><MPD`
     *  vs `...?><tt` — so the overlay names the document instead
     *  of only proving "<?xml". Falls back to the first 64
     *  printable chars when there is no XML declaration (HTML /
     *  JSON error). Capped at [max] chars so the overlay stays
     *  readable; the full snippet stays in the log line. */
    fun xmlHeadline(bytes: ByteArray, max: Int = 128): String {
        val text = asciiSnippet(bytes, max)
        if (!text.startsWith("<?xml")) return text.take(64)
        val declEnd = text.indexOf("?>")
        if (declEnd < 0) return text.take(64)
        val after = text.substring(declEnd + 2)
        val tagEnd = after.indexOf('>')
        if (tagEnd >= 0) {
            return text.substring(0, declEnd + 2) + after.substring(0, tagEnd + 1)
        }
        // Root tag opened but its '>' is past the captured bytes
        // (attributes, e.g. <MPD xmlns=...): name the tag alone.
        val name = after.removePrefix("<").takeWhile {
            it.isLetterOrDigit() || it == '_' || it == '-' || it == ':'
        }
        return if (name.isEmpty()) text.substring(0, declEnd + 2)
        else text.substring(0, declEnd + 2) + "<" + name + ">"
    }

    /** True when [bytes] start like a video container: an MP4 box
     *  (`ftyp` / `moov` / `moof` / `mdat` / `styp` at offset 4), a
     *  WebM EBML header, an FLV header, or MP3 audio (`ID3` / frame
     *  sync). Anything else — including a short read — is NOT video;
     *  [looksLikeText] separates the diagnosable text case. A short
     *  read is never video either, but it is also never text, so a
     *  truncated first read is passed through, not thrown. */
    fun looksLikeVideo(bytes: ByteArray): Boolean {
        if (bytes.size >= 8) {
            val box = String(bytes, 4, 4, Charsets.US_ASCII)
            if (box == "ftyp" || box == "moov" || box == "moof" ||
                box == "mdat" || box == "styp"
            ) return true
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        ) return true // WebM EBML header
        if (bytes.size >= 3 && bytes[0] == 'F'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() && bytes[2] == 'V'.code.toByte()
        ) return true // FLV
        if (bytes.size >= 3 && bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
        ) return true // MP3 ID3
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() &&
            (bytes[1].toInt() and 0xE0) == 0xE0
        ) return true // MP3 frame sync
        return false
    }

    /** True when [bytes] start like a text error body: `<` (HTML /
     *  XML) or `{` (JSON error). No video container starts with
     *  either, so this is a confident non-video verdict — the
     *  recording data source fails fast on it instead of letting
     *  ExoPlayer surface the opaque 3003. */
    fun looksLikeText(bytes: ByteArray): Boolean =
        bytes.isNotEmpty() &&
            (bytes[0] == '<'.code.toByte() || bytes[0] == '{'.code.toByte())
}

/** The recording data source throws this when the direct stream's
 *  first bytes are provably not video (a text error body) or the
 *  response is empty: ExoPlayer would otherwise surface the opaque
 *  3003, and the cause chain now names the bytes instead. The
 *  onPlayerError ladder treats it as a direct-parse failure and
 *  tries a SABR source once. */
class DirectNonVideoBytesException(message: String) : IOException(message)
