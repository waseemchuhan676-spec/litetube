/*
 * (v1.14.3 Stage I, spec item 24) Unit tests for the LiteTube-only
 * streaming code: the incremental UMP framer (UmpStreamFramer.kt) and
 * the pure segment helpers (SabrSegmentCodec.kt).
 *
 * These cover what can be tested without Android or a network:
 * framing across feed boundaries, multi-byte varints, the part-length
 * cap, truncated/empty batches, the content-length guards, and the
 * gzip-magic sniffing. The SabrClient paths that wire these helpers
 * together (RELOAD hot-swap, attestation regen, token decode) need a
 * live client + WebView and are verified on the phone test instead.
 */
package com.litetube.app.sabr.parser

import misc.Common.CompressionType
import misc.Common.FormatId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import video_streaming.MediaHeaderOuterClass.MediaHeader
import video_streaming.UmpPartId.UMPPartId
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class SabrClientHardeningTest {

    // ---- UMP varint encoding (mirror of readVarintAt, for fixtures) ----

    private fun umpVarint(value: Long): ByteArray {
        require(value >= 0) { "UMP varints are unsigned" }
        return when {
            value < 128 -> byteArrayOf(value.toByte())
            value <= 16_383 -> byteArrayOf(
                (0x80 or (value and 0x3F).toInt()).toByte(),
                ((value shr 6) and 0xFF).toByte()
            )
            value <= 2_097_151 -> byteArrayOf(
                (0xC0 or (value and 0x1F).toInt()).toByte(),
                ((value shr 5) and 0xFF).toByte(),
                ((value shr 13) and 0xFF).toByte()
            )
            value <= 268_435_455 -> byteArrayOf(
                (0xE0 or (value and 0x0F).toInt()).toByte(),
                ((value shr 4) and 0xFF).toByte(),
                ((value shr 12) and 0xFF).toByte(),
                ((value shr 20) and 0xFF).toByte()
            )
            else -> byteArrayOf(
                0xF0.toByte(),
                (value and 0xFF).toByte(),
                ((value shr 8) and 0xFF).toByte(),
                ((value shr 16) and 0xFF).toByte(),
                ((value shr 24) and 0xFF).toByte()
            )
        }
    }

    private fun umpPart(type: Long, payload: ByteArray): ByteArray {
        val header = umpVarint(type) + umpVarint(payload.size.toLong())
        return header + payload
    }

    private fun drainAll(framer: UmpStreamFramer): List<UmpParser.Part> {
        val parts = mutableListOf<UmpParser.Part>()
        framer.drainParts { parts.add(it) }
        return parts
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    // ---- Framing ----

    @Test
    fun umpVarintRoundTrip() {
        // Guards the fixture encoder itself against the real decoder.
        for (value in listOf(0L, 1L, 20L, 127L, 128L, 300L, 16_383L, 16_384L, 2_097_151L, 268_435_455L, 300_000_000L)) {
            val parser = UmpParser(umpVarint(value))
            assertEquals("varint $value", value.toUInt(), parser.readVarint())
        }
    }

    @Test
    fun partSplitAcross64KiBBoundary() {
        val payload = ByteArray(70_000) { (it % 251).toByte() }
        val partBytes = umpPart(21, payload)
        val framer = UmpStreamFramer()

        // First feed ends exactly on the 64 KiB read boundary, mid-part:
        // nothing is deliverable yet and all 64 KiB stay pending.
        framer.feed(partBytes, 64 * 1024)
        assertTrue(drainAll(framer).isEmpty())
        assertEquals(64 * 1024, framer.pendingBytes)

        framer.feed(partBytes.copyOfRange(64 * 1024, partBytes.size))
        val parts = drainAll(framer)
        assertEquals(1, parts.size)
        assertEquals(UMPPartId.MEDIA, parts[0].type)
        assertArrayEquals(payload, parts[0].data)
        assertEquals(0, framer.pendingBytes)
        framer.finish()
    }

    @Test
    fun varintSplitAcrossFeeds() {
        val partBytes = umpPart(20, byteArrayOf(42))
        val framer = UmpStreamFramer()

        // Feed the part one byte at a time: nothing is deliverable
        // until the last byte arrives, and the part is then whole.
        for (i in partBytes.indices) {
            framer.feed(byteArrayOf(partBytes[i]))
            val parts = drainAll(framer)
            if (i < partBytes.size - 1) {
                assertTrue("no part before byte $i", parts.isEmpty())
            } else {
                assertEquals(1, parts.size)
                assertEquals(UMPPartId.MEDIA_HEADER, parts[0].type)
                assertArrayEquals(byteArrayOf(42), parts[0].data)
            }
        }
        framer.finish()
    }

    @Test
    fun multiByteTypeAndLengthVarints() {
        // Type 300 and length 200 both need 2-byte varints; 300 is not
        // a known part id, so it decodes as UNKNOWN — the framer must
        // still slice it exactly.
        val payload = ByteArray(200) { it.toByte() }
        val framer = UmpStreamFramer()
        framer.feed(umpPart(300, payload))
        val parts = drainAll(framer)
        assertEquals(1, parts.size)
        assertEquals(UMPPartId.UNKNOWN, parts[0].type)
        assertArrayEquals(payload, parts[0].data)
        framer.finish()
    }

    @Test
    fun zeroLengthPart() {
        val framer = UmpStreamFramer()
        framer.feed(umpPart(20, ByteArray(0)))
        val parts = drainAll(framer)
        assertEquals(1, parts.size)
        assertEquals(UMPPartId.MEDIA_HEADER, parts[0].type)
        assertEquals(0, parts[0].data.size)
        framer.finish()
    }

    @Test
    fun hugeClaimedLengthThrows() {
        // A part header claiming 300 MB: the framer throws instead of
        // buffering forever. Only the header bytes are fed.
        val header = umpVarint(21) + umpVarint(300_000_000L)
        val framer = UmpStreamFramer()
        framer.feed(header)
        val thrown = assertThrows(IllegalStateException::class.java) { drainAll(framer) }
        assertTrue(requireNotNull(thrown.message).contains("too large"))
    }

    @Test
    fun partLengthCapBoundary() {
        // Total (header + payload) at exactly the 256 MB cap is allowed;
        // one byte over it throws. Type varint is 1 byte, the length
        // varint for these values is 4 bytes.
        val atCap = umpVarint(21) + umpVarint((MAX_UMP_PART_BYTES - 5).toLong())
        assertEquals(MAX_UMP_PART_BYTES, partLengthAt(atCap, 0))
        val overCap = umpVarint(21) + umpVarint((MAX_UMP_PART_BYTES - 4).toLong())
        assertThrows(IllegalStateException::class.java) { partLengthAt(overCap, 0) }
    }

    @Test
    fun truncatedBatchThrowsOnFinish() {
        val partBytes = umpPart(21, ByteArray(100) { 7 })
        val framer = UmpStreamFramer()
        framer.feed(partBytes.copyOfRange(0, 50))
        assertTrue(drainAll(framer).isEmpty())
        val thrown = assertThrows(IllegalStateException::class.java) { framer.finish() }
        assertTrue(requireNotNull(thrown.message).contains("leftover"))
    }

    @Test
    fun emptyBatchFinishesClean() {
        val framer = UmpStreamFramer()
        assertTrue(drainAll(framer).isEmpty())
        framer.finish() // no throw
        assertEquals(0, framer.pendingBytes)
    }

    @Test
    fun multiplePartsAcrossFeeds() {
        val first = umpPart(20, byteArrayOf(1, 2, 3))
        val second = umpPart(21, byteArrayOf(4, 5))
        val both = first + second
        val framer = UmpStreamFramer()
        // Split inside the second part's payload.
        framer.feed(both.copyOfRange(0, first.size + 3))
        val early = drainAll(framer)
        assertEquals(1, early.size)
        assertEquals(UMPPartId.MEDIA_HEADER, early[0].type)
        framer.feed(both.copyOfRange(first.size + 3, both.size))
        val late = drainAll(framer)
        assertEquals(1, late.size)
        assertEquals(UMPPartId.MEDIA, late[0].type)
        assertArrayEquals(byteArrayOf(4, 5), late[0].data)
        framer.finish()
    }

    // ---- Segment length guards (spec items 11/19) ----

    private fun segmentWith(contentLength: Long?, vararg chunks: ByteArray): Segment {
        val builder = MediaHeader.newBuilder()
            .setFormatId(FormatId.newBuilder().setItag(137).build())
        if (contentLength != null) builder.setContentLength(contentLength)
        return Segment(builder.build(), 0L, chunks.toMutableList(), 5000L)
    }

    @Test
    fun duplicateMediaPartOverflows() {
        // contentLength 10, then a duplicate MEDIA part pushes the
        // assembled bytes to 12: the early overflow check throws, and
        // so does the MEDIA_END length check.
        val segment = segmentWith(10L, ByteArray(6))
        checkSegmentNotOverflowing(segment)
        segment.data.add(ByteArray(6))
        assertThrows(SabrProtocolException::class.java) { checkSegmentNotOverflowing(segment) }
        assertThrows(SabrProtocolException::class.java) { checkSegmentLength(segment) }
    }

    @Test
    fun contentLengthMismatchThrows() {
        val segment = segmentWith(10L, ByteArray(9))
        val thrown = assertThrows(SabrProtocolException::class.java) { checkSegmentLength(segment) }
        assertTrue(requireNotNull(thrown.message).contains("expected 10, got 9"))
    }

    @Test
    fun contentLengthAbsentNeverFails() {
        // No contentLength field: neither check may fail the segment.
        val segment = segmentWith(null, ByteArray(100))
        checkSegmentNotOverflowing(segment)
        checkSegmentLength(segment)
    }

    @Test
    fun exactContentLengthPasses() {
        val segment = segmentWith(10L, ByteArray(4), ByteArray(6))
        checkSegmentNotOverflowing(segment)
        checkSegmentLength(segment)
    }

    // ---- Compression sniffing (spec item 12) ----

    private val ftypBytes = byteArrayOf(
        0, 0, 0, 24,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()
    )

    @Test
    fun gzipMagicSniffedWhenFlagUnset() {
        val original = "hello sabr".toByteArray(Charsets.UTF_8)
        val decompressed = maybeDecompressData(CompressionType.UNKNOWN, gzip(original))
        assertArrayEquals(original, requireNotNull(decompressed))
    }

    @Test
    fun unflaggedRawBytesPassThrough() {
        assertNull(maybeDecompressData(CompressionType.UNKNOWN, ftypBytes))
    }

    @Test
    fun gzipFlagWithRawNonContainerBytesThrows() {
        // Flag says GZIP but the bytes are raw and match no container:
        // loud failure, never a silent passthrough of garbage.
        assertThrows(Exception::class.java) {
            maybeDecompressData(CompressionType.GZIP, "this is not gzip at all".toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun gzipFlagWithContainerBytesPassesThrough() {
        // Flag says GZIP but decompression fails and the raw bytes
        // already look like an MP4: fall back to the raw bytes.
        assertNull(maybeDecompressData(CompressionType.GZIP, ftypBytes))
    }

    @Test
    fun brotliFlagWithRawBytesThrows() {
        assertThrows(Exception::class.java) {
            maybeDecompressData(CompressionType.BROTLI, "not brotli either".toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun unknownCompressionFlagPassesRawContainerThrough() {
        // UNKNOWN (0) is "unflagged", not an unsupported algorithm:
        // raw container bytes pass through byte-identical. (The old
        // UNRECOGNIZED case does not exist in the lite enum.)
        assertArrayEquals(
            ftypBytes,
            requireNotNull(maybeDecompressData(CompressionType.UNKNOWN, ftypBytes))
        )
    }

    @Test
    fun gzipFlagWithRealGzipDecompresses() {
        val original = "real gzip payload".toByteArray(Charsets.UTF_8)
        assertArrayEquals(original, requireNotNull(maybeDecompressData(CompressionType.GZIP, gzip(original))))
    }
}
