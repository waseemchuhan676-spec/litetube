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
 * Behaviour (v1.14.2 round-2 fix + Stage I item 12):
 * - `UNKNOWN` (flag unset): sniff the gzip magic `1F 8B` FIRST — a
 *   segment the server compressed without setting the flag is still
 *   gunzipped (the caller logs `compression flag unset but gzip magic
 *   present`). Brotli has no magic, so an unflagged brotli segment
 *   cannot be detected — documented limit. Anything else passes
 *   through byte-identical.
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
        return null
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
