/*
 * (v1.14.3 Stage I, spec items 11/12/13/19) Pure SABR segment helpers.
 *
 * Deliberately free of Android, Media3 and logging dependencies so
 * they are unit-testable on the JVM: the SABR client wraps them with
 * the log lines the spec requires. The decompression behaviour is the
 * v1.14.2 round-2 fix, extended by the Stage I sniffing/fallback rules
 * (spec item 12) — see [maybeDecompressData].
 */
package com.litetube.app.sabr.parser

import misc.Common.CompressionType
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** Gzip magic bytes `1F 8B` (spec item 12). */
internal fun hasGzipMagic(bytes: ByteArray): Boolean =
    bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

/**
 * (v1.15.5) True when [bytes] start like a real segment the player
 * can already use — broader than [startsWithContainerMagic], which
 * only recognises init segments. Init segments start with an MP4
 * `ftyp` box or a WebM EBML header (`1A 45 DF A3`); media segments
 * start with an MP4 `moof`/`styp`/`moov` box or a WebM Cluster
 * (`1F 43 B6 75`). A segment starting with any of these is already
 * playable bytes and must never be fed to the brotli sniffer.
 */
internal fun startsWithSegmentMagic(bytes: ByteArray): Boolean {
    if (bytes.size >= 4 &&
        ((bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()) ||
            (bytes[0] == 0x1F.toByte() && bytes[1] == 0x43.toByte() &&
                bytes[2] == 0xB6.toByte() && bytes[3] == 0x75.toByte()))
    ) return true
    return boxTypeIs(bytes, "ftyp") || boxTypeIs(bytes, "moof") ||
        boxTypeIs(bytes, "styp") || boxTypeIs(bytes, "moov")
}

private fun boxTypeIs(bytes: ByteArray, type: String): Boolean =
    bytes.size >= 8 &&
        bytes[4] == type[0].code.toByte() && bytes[5] == type[1].code.toByte() &&
        bytes[6] == type[2].code.toByte() && bytes[7] == type[3].code.toByte()

/**
 * (v1.15.5) Cap on brotli-sniff output: one segment is a few MB at
 * most, so a decompression that expands past this is corrupt input,
 * not a video — abort instead of ballooning memory.
 */
internal const val MAX_BROTLI_SNIFF_OUTPUT_BYTES = 64 * 1024 * 1024

/**
 * (v1.15.5) Brotli-decodes [bytes], or null when the input is not a
 * valid brotli stream or the output would exceed [maxBytes]. Never
 * throws — the sniffer treats any failure as "not brotli".
 */
internal fun brotliBytesCapped(bytes: ByteArray, maxBytes: Int = MAX_BROTLI_SNIFF_OUTPUT_BYTES): ByteArray? {
    return try {
        val output = ByteArrayOutputStream()
        BrotliInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            var total = 0
            while (input.read(buffer).also { read = it } != -1) {
                total += read
                if (total > maxBytes) return null
                output.write(buffer, 0, read)
            }
        }
        output.toByteArray()
    } catch (e: IOException) {
        null
    }
}

/**
 * (v1.15.5) Brotli-sniff fallback for UNKNOWN-compression segments.
 * Brotli has no magic, so an unflagged brotli segment cannot be
 * detected by sniffing — except by trying: decode it and accept the
 * result ONLY when it starts like a real segment
 * ([startsWithSegmentMagic]). Returns the decoded bytes, or null
 * when the input already looks like a segment, is not brotli, or
 * decodes to something that is not a segment. Never throws; null
 * means "pass the original bytes through", exactly as before.
 */
/**
 * (Phase 2, v1.15.16) True when [bytes] clearly start as a text
 * error document — XML/HTML (`<`), JSON (`{`/`[`) — optionally
 * after whitespace or a UTF-8 BOM. Such payloads are never brotli
 * media; feeding them to the sniffer only burns CPU (up to the
 * 64 MB output cap) before requireSegmentMagic rejects them with
 * the real reason. Pure — unit-tested.
 */
internal fun looksLikeTextErrorPayload(bytes: ByteArray): Boolean {
    var i = 0
    // UTF-8 BOM
    if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) i = 3
    while (i < bytes.size &&
        (bytes[i] == ' '.code.toByte() || bytes[i] == '\t'.code.toByte() ||
            bytes[i] == '\n'.code.toByte() || bytes[i] == '\r'.code.toByte())
    ) i++
    if (i >= bytes.size) return false
    val first = bytes[i]
    return first == '<'.code.toByte() || first == '{'.code.toByte() ||
        first == '['.code.toByte()
}

internal fun tryBrotliSniffFallback(bytes: ByteArray): ByteArray? {
    if (bytes.isEmpty() || startsWithSegmentMagic(bytes)) return null
    // (Phase 2) Never sniff a text error document, and never sniff
    // an input larger than the output cap — a real segment is a
    // few MB, so either is corrupt/error bytes, not unflagged
    // brotli. Null = pass through; requireSegmentMagic then names
    // the failure honestly.
    if (looksLikeTextErrorPayload(bytes)) return null
    if (bytes.size > MAX_BROTLI_SNIFF_OUTPUT_BYTES) return null
    val decoded = try {
        brotliBytesCapped(bytes)
    } catch (e: Exception) {
        null
    } ?: return null
    return if (startsWithSegmentMagic(decoded)) decoded else null
}

/**
 * True when [bytes] already look like a playable container: an MP4
 * `ftyp` box (bytes 4..7) or an EBML/WebM header (`1A 45 DF A3`).
 * Used for the item-12 fallback: decompression failure only falls back
 * to the raw bytes when they carry one of these signatures.
 */
internal fun startsWithContainerMagic(bytes: ByteArray): Boolean {
    if (bytes.size >= 4 &&
        bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
        bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
    ) return true // EBML / WebM
    if (bytes.size >= 8 &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) return true // MP4 ftyp box
    return false
}

internal fun gunzipBytes(bytes: ByteArray): ByteArray {
    try {
        val output = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    } catch (e: IOException) {
        throw Exception("Could not decompress gzip SABR media segment", e)
    }
}

internal fun brotliBytes(bytes: ByteArray): ByteArray {
    try {
        val output = ByteArrayOutputStream()
        BrotliInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    } catch (e: IOException) {
        throw Exception("Could not decompress brotli SABR media segment", e)
    }
}

/**
 * Decompresses a completed segment's concatenated bytes, or returns
 * null when the segment must pass through raw (the caller keeps the
 * original bytes).
 *
 * Behaviour (v1.14.2 round-2 fix + Stage I item 12 + v1.15.5
 * brotli-sniff):
 * - `UNKNOWN` (flag unset): sniff the gzip magic `1F 8B` FIRST — a
 *   segment the server compressed without setting the flag is still
 *   gunzipped (the caller logs `compression flag unset but gzip magic
 *   present`). Otherwise try the brotli sniff
 *   ([tryBrotliSniffFallback]): decode and accept only when the
 *   result starts like a real segment. Anything else passes through
 *   byte-identical.
 * - `GZIP` / `BROTLI`: decompress; on failure fall back to the raw
 *   bytes ONLY when they start with a container signature
 *   ([startsWithContainerMagic]), otherwise rethrow — never feed
 *   unparseable bytes to the player (D12).
 * - Any other algorithm value throws: unknown bytes are never fed to
 *   the player (the proto-lite runtime drops unknown enum values, so
 *   this arm is near-dead defence code).
 *
 * The input is the CONCATENATED segment bytes — a gzip/brotli stream
 * spans the whole segment, so per-part decompression would fail.
 */
internal fun maybeDecompressData(algorithm: CompressionType, compressed: ByteArray): ByteArray? {
    if (algorithm == CompressionType.UNKNOWN) {
        if (hasGzipMagic(compressed)) return gunzipBytes(compressed)
        // (v1.15.5) Unflagged brotli has no magic — try the sniff:
        // decode and accept only when the result is a real segment.
        // Anything else passes through byte-identical, as before.
        return tryBrotliSniffFallback(compressed)
    }
    return when (algorithm) {
        CompressionType.GZIP -> decompressOrPassthroughRaw(compressed, ::gunzipBytes)
        CompressionType.BROTLI -> decompressOrPassthroughRaw(compressed, ::brotliBytes)
        else -> throw SabrProtocolException("Unsupported SABR media compression: $algorithm")
    }
}

/**
 * Runs [decompress] on [compressed]; on failure returns null (use the
 * raw bytes) only when they already look like a container, otherwise
 * rethrows the decompression failure.
 */
internal fun decompressOrPassthroughRaw(
    compressed: ByteArray,
    decompress: (ByteArray) -> ByteArray,
): ByteArray? {
    return try {
        decompress(compressed)
    } catch (e: Exception) {
        if (startsWithContainerMagic(compressed)) null else throw e
    }
}

/**
 * (v1.15.9) The SABR equivalent of the direct path's non-video guard
 * (v1.15.6): a segment handed to the player must start like real
 * media — an MP4 `ftyp`/`moof`/`styp`/`moov` box, a WebM EBML header
 * or a WebM Cluster (see [startsWithSegmentMagic]). Anything else —
 * an XML/HTML error document, JSON, truncated garbage — is a named
 * protocol failure, not bytes for the extractor to choke on as the
 * cryptic code 3003. Callers: the passthrough path of
 * SabrClient.maybeDecompressSegment only. Decompressed output is the
 * decoder's own result and is not re-checked; genuinely uncompressed
 * media starts with segment magic, so it still passes through.
 * The throw message names itag/seq/init/declared algorithm/byte
 * count/first bytes, so the log — and the overlay via SabrProbe —
 * can say what the player was about to get.
 */
internal fun requireSegmentMagic(
    bytes: ByteArray,
    itag: Int,
    seq: Long,
    init: Boolean,
    declared: String,
): ByteArray {
    if (startsWithSegmentMagic(bytes)) return bytes
    val firstBytes = bytes.take(8)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    throw SabrProtocolException(
        "SABR segment is not media: itag=$itag seq=$seq init=$init " +
            "declared=$declared bytes=${bytes.size} firstBytes=$firstBytes"
    )
}

/**
 * MEDIA_END check (spec items 11/19): the assembled (wire) length
 * must equal the header's `contentLength` — compared as Long, and
 * only when the header actually carries the field (`hasContentLength`:
 * an absent field must NOT fail the check).
 *
 * @throws SabrProtocolException on mismatch.
 */
internal fun checkSegmentLength(segment: Segment) {
    val header = segment.header
    if (!header.hasContentLength()) return
    val actual = segment.length().toLong()
    if (actual != header.contentLength) {
        throw SabrProtocolException(
            "SABR content length mismatch for itag=${header.formatId.itag} " +
                "seq=${segment.sequenceNumber}: expected ${header.contentLength}, got $actual"
        )
    }
}

/**
 * MEDIA-handler early check (spec item 19): throw as soon as the
 * bytes appended so far exceed the header's `contentLength` (when the
 * field is present) instead of waiting for MEDIA_END — a duplicate
 * MEDIA part for the same segment trips this immediately.
 *
 * @throws SabrProtocolException on overflow.
 */
internal fun checkSegmentNotOverflowing(segment: Segment) {
    val header = segment.header
    if (!header.hasContentLength()) return
    val actual = segment.length().toLong()
    if (actual > header.contentLength) {
        throw SabrProtocolException(
            "SABR segment overflow for itag=${header.formatId.itag} " +
                "seq=${segment.sequenceNumber}: $actual bytes exceeds contentLength ${header.contentLength}"
        )
    }
}

/**
 * (v1.15.3, P1-3) Pad a base64url string to a multiple of 4 before
 * decoding (fork padBase64 style): the fork's ustreamer config and
 * poTokens are routinely unpadded, and android.util.Base64 rejects
 * them. Pure — unit-tested.
 */
internal fun padBase64Url(value: String): String {
    val cleaned = value.trim()
    val remainder = cleaned.length % 4
    return if (remainder == 0) cleaned else cleaned + "=".repeat(4 - remainder)
}

/**
 * (v1.15.3, P1-5) Sample MIME type for a Media3 `codecs` string
 * (e.g. "av01.0.08M.08" -> "video/av01"), or null when the codec is
 * unknown. Pure — unit-tested.
 */
internal fun codecMimeFromCodecs(codecs: String?): String? {
    val c = codecs?.trim()?.lowercase().orEmpty()
    return when {
        c.startsWith("avc1") -> "video/avc"
        c.startsWith("vp09") || c.startsWith("vp08") -> "video/vp9"
        c.startsWith("av01") -> "video/av01"
        c.startsWith("hev1") || c.startsWith("hvc1") -> "video/hevc"
        c.startsWith("mp4v") -> "video/mp4v-es"
        else -> null
    }
}
