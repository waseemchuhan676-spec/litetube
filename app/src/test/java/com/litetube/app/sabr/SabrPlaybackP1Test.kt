/*
 * (v1.15.3, P1-48) Unit tests for the Step 4 playback fixes: the
 * v1.15.1 videoOnlyStreams merge, the P1-1 SABR-info scan over all
 * three stream lists, the P1-3 pad-first base64url decode, and the
 * P1-5 codec-name mapping. Pure JVM — no Android, no network.
 * The SabrManifest paths that wire these helpers together (manifest
 * build, pairing, decoder filtering) need Android MediaCodecList and
 * are verified on the phone test instead.
 */
package com.litetube.app.sabr

import com.litetube.app.QualitySelector
import com.litetube.app.mergeSabrVideoOnly
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.codecMimeFromCodecs
import com.litetube.app.sabr.parser.maybeDecompressData
import com.litetube.app.sabr.parser.padBase64Url
import com.litetube.app.sabr.parser.requireSegmentMagic
import com.litetube.app.sabr.parser.SabrProbe
import com.litetube.app.sabr.parser.SabrProtocolException
import com.litetube.app.sabr.parser.startsWithSegmentMagic
import com.litetube.app.sabr.parser.tryBrotliSniffFallback
import misc.Common.CompressionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class SabrPlaybackP1Test {

    private fun sabrInfo(videoId: String = "testVideo"): YoutubeSabrInfo =
        YoutubeSabrInfo(
            videoId, "testCpn", "testClient", null,
            "https://example.com/sabr", "AAAA",
            emptyList(), null, false
        )

    private fun videoStream(
        itag: Int,
        deliveryMethod: DeliveryMethod,
        info: YoutubeSabrInfo?,
        isVideoOnly: Boolean = true,
    ): VideoStream = VideoStream.Builder()
        .setId(itag.toString())
        .setContent("", false)
        .setIsVideoOnly(isVideoOnly)
        .setResolution("1080p")
        .setDeliveryMethod(deliveryMethod)
        .setDeliveryMethodInfo(info)
        .build()

    private fun audioStream(
        deliveryMethod: DeliveryMethod,
        info: YoutubeSabrInfo?,
    ): AudioStream = AudioStream.Builder()
        .setId("140")
        .setContent("", false)
        .setDeliveryMethod(deliveryMethod)
        .setDeliveryMethodInfo(info)
        .build()

    // ---- mergeSabrVideoOnly (v1.15.1 merge, P1-48) ----

    @Test
    fun mergeSabrVideoOnly_mergesOnlySabrVideoOnly() {
        val info = StreamInfo()
        val progressive = videoStream(18, DeliveryMethod.PROGRESSIVE_HTTP, null, isVideoOnly = false)
        val sabr = videoStream(137, DeliveryMethod.SABR, sabrInfo())
        val directOnly = videoStream(136, DeliveryMethod.DASH, null, isVideoOnly = true)
        info.setVideoStreams(listOf(progressive))
        info.setVideoOnlyStreams(listOf(sabr, directOnly))
        info.setAudioStreams(emptyList())

        val merged = mergeSabrVideoOnly(info)

        // The SABR video-only stream joins; the direct DASH video-only
        // stream stays out (its URL would change firstOrNull() and
        // the download sheet's DASH rows).
        assertEquals(listOf(progressive, sabr), merged)
    }

    @Test
    fun mergeSabrVideoOnly_emptyVideoOnly_isIdentity() {
        val info = StreamInfo()
        val progressive = videoStream(18, DeliveryMethod.PROGRESSIVE_HTTP, null, isVideoOnly = false)
        info.setVideoStreams(listOf(progressive))
        info.setVideoOnlyStreams(emptyList())
        info.setAudioStreams(emptyList())

        assertEquals(listOf(progressive), mergeSabrVideoOnly(info))
    }

    // ---- findSabrInfo (P1-1 scan) ----

    @Test
    fun findSabrInfo_findsInfoOnVideoOnlyStream() {
        val info = sabrInfo()
        val sabrVideoOnly = videoStream(137, DeliveryMethod.SABR, info)
        val directAudio = audioStream(DeliveryMethod.PROGRESSIVE_HTTP, null)

        // The old scan (videoStreams + audioStreams only) missed
        // this: the only SABR stream is video-only, the audio is
        // direct. The Geo News shape (video=6 audio=1 sabr, yet no
        // playable stream) is this case.
        assertEquals(info, SabrManifest.findSabrInfo(listOf(sabrVideoOnly, directAudio)))
    }

    @Test
    fun findSabrInfo_findsInfoOnAudioStream() {
        val info = sabrInfo()
        val directVideo = videoStream(18, DeliveryMethod.PROGRESSIVE_HTTP, null, isVideoOnly = false)
        val sabrAudio = audioStream(DeliveryMethod.SABR, info)

        assertEquals(info, SabrManifest.findSabrInfo(listOf(directVideo, sabrAudio)))
    }

    @Test
    fun findSabrInfo_returnsNullWhenNoSabrInfo() {
        val directVideo = videoStream(18, DeliveryMethod.PROGRESSIVE_HTTP, null, isVideoOnly = false)
        val directAudio = audioStream(DeliveryMethod.PROGRESSIVE_HTTP, null)

        assertNull(SabrManifest.findSabrInfo(listOf(directVideo, directAudio)))
        assertNull(SabrManifest.findSabrInfo(emptyList()))
    }

    @Test
    fun findSabrInfo_ignoresSabrStreamWithoutInfo() {
        // A SABR stream with no deliveryMethodInfo must not satisfy
        // the scan — only a stream carrying the info counts.
        val bareSabr = videoStream(137, DeliveryMethod.SABR, null)
        assertNull(SabrManifest.findSabrInfo(listOf(bareSabr)))
    }

    // ---- padBase64Url (P1-3) ----

    @Test
    fun padBase64Url_padsToMultipleOfFour() {
        assertEquals("AAAA", padBase64Url("AAAA"))
        assertEquals("AAA=", padBase64Url("AAA"))
        assertEquals("AA==", padBase64Url("AA"))
        assertEquals("A===", padBase64Url("A"))
        assertEquals("", padBase64Url(""))
    }

    @Test
    fun padBase64Url_trimsWhitespace() {
        assertEquals("AAA=", padBase64Url("  AAA  "))
    }

    // ---- codecMimeFromCodecs (P1-5) ----

    @Test
    fun codecMimeFromCodecs_mapsKnownCodecs() {
        assertEquals("video/avc", codecMimeFromCodecs("avc1.640028"))
        assertEquals("video/vp9", codecMimeFromCodecs("vp09.00.10.08"))
        assertEquals("video/vp9", codecMimeFromCodecs("vp08.00.41.08"))
        assertEquals("video/av01", codecMimeFromCodecs("av01.0.08M.08"))
        assertEquals("video/hevc", codecMimeFromCodecs("hev1.1.6.L120.90"))
        assertEquals("video/hevc", codecMimeFromCodecs("hvc1.1.6.L120.90"))
        assertEquals("video/mp4v-es", codecMimeFromCodecs("mp4v.20.3"))
    }

    @Test
    fun codecMimeFromCodecs_unknownIsNull() {
        assertNull(codecMimeFromCodecs("opus"))
        assertNull(codecMimeFromCodecs(null))
        assertNull(codecMimeFromCodecs(""))
    }

    @Test
    fun codecMimeFromCodecs_isCaseInsensitive() {
        assertEquals("video/av01", codecMimeFromCodecs("AV01.0.08M.08"))
        assertTrue(codecMimeFromCodecs("  avc1.640028  ") == "video/avc")
    }

    // ---- startsWithSegmentMagic (v1.15.5) ----

    private fun mp4Box(type: String, size: Int = 24): ByteArray {
        val bytes = ByteArray(size)
        bytes[3] = size.toByte()
        bytes[4] = type[0].code.toByte()
        bytes[5] = type[1].code.toByte()
        bytes[6] = type[2].code.toByte()
        bytes[7] = type[3].code.toByte()
        return bytes
    }

    @Test
    fun startsWithSegmentMagic_recognisesInitAndMedia() {
        assertTrue(startsWithSegmentMagic(mp4Box("ftyp")))
        assertTrue(startsWithSegmentMagic(mp4Box("moof")))
        assertTrue(startsWithSegmentMagic(mp4Box("styp")))
        assertTrue(startsWithSegmentMagic(mp4Box("moov")))
        assertTrue(startsWithSegmentMagic(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x02)))
        assertTrue(startsWithSegmentMagic(byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75, 0x01, 0x02)))
    }

    @Test
    fun startsWithSegmentMagic_rejectsGarbage() {
        // Gzip magic is not a segment.
        assertFalse(startsWithSegmentMagic(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00)))
        assertFalse(startsWithSegmentMagic(byteArrayOf(0x8B.toByte(), 0x63, 0x80.toByte(), 0x00)))
        assertFalse(startsWithSegmentMagic(byteArrayOf()))
        assertFalse(startsWithSegmentMagic(byteArrayOf(0x1A, 0x45)))
        // An MP4 box type a segment never starts with.
        assertFalse(startsWithSegmentMagic(mp4Box("mdat")))
    }

    // ---- tryBrotliSniffFallback + maybeDecompressData UNKNOWN (v1.15.5) ----

    /** A real brotli stream (quality 11, Python brotli, verified to
     *  round-trip) whose plaintext is a fake MP4 init segment:
     *  4-byte size + "ftypisom" + "isomiso2" + 8 random bytes
     *  (32 bytes total). */
    private fun brotliFtypBlob(): ByteArray = byteArrayOf(
        0x8b.toByte(), 0x0f, 0x80.toByte(), 0x00, 0x00, 0x00, 0x18, 0x66,
        0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d, 0x00, 0x00, 0x00,
        0x00, 0x69, 0x73, 0x6f, 0x6d, 0x69, 0x73, 0x6f, 0x32, 0x41,
        0xaa.toByte(), 0xa6.toByte(), 0x4a, 0xd0.toByte(), 0x6d, 0xc6.toByte(),
        0x86.toByte(), 0x03
    )

    /** A real brotli stream (quality 11) whose plaintext is NOT a
     *  segment: "hello world, this is not a media segment. " x4. */
    private fun brotliNonSegmentBlob(): ByteArray = byteArrayOf(
        0x1b, 0xa7.toByte(), 0x00, 0x60, 0xa4.toByte(), 0x40, 0xc2.toByte(),
        0x60, 0x22, 0x07, 0x0e, 0x2d, 0xa0.toByte(), 0x50, 0x2e,
        0xac.toByte(), 0x87.toByte(), 0x0d, 0x38, 0xa1.toByte(), 0x20,
        0x8f.toByte(), 0xa6.toByte(), 0x09, 0x1a, 0xb8.toByte(), 0x73,
        0xb3.toByte(), 0x12, 0xbc.toByte(), 0x5a, 0xe8.toByte(), 0x58, 0x05
    )

    @Test
    fun tryBrotliSniffFallback_decodesUnflaggedBrotliInit() {
        val decoded = tryBrotliSniffFallback(brotliFtypBlob())
        assertNotNull(decoded)
        assertEquals(32, decoded!!.size)
        assertTrue(startsWithSegmentMagic(decoded))
        assertEquals("ftyp", String(decoded, 4, 4, Charsets.US_ASCII))
    }

    @Test
    fun tryBrotliSniffFallback_skipsSegmentMagicInput() {
        assertNull(tryBrotliSniffFallback(mp4Box("ftyp")))
        assertNull(tryBrotliSniffFallback(mp4Box("moof")))
        assertNull(tryBrotliSniffFallback(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
    }

    @Test
    fun tryBrotliSniffFallback_rejectsNonBrotliGarbage() {
        assertNull(tryBrotliSniffFallback(byteArrayOf(0x8B.toByte(), 0x63, 0x80.toByte(), 0x00, 0x11, 0x22, 0x33, 0x44)))
        assertNull(tryBrotliSniffFallback(byteArrayOf()))
    }

    @Test
    fun tryBrotliSniffFallback_rejectsBrotliDecodingToNonSegment() {
        assertNull(tryBrotliSniffFallback(brotliNonSegmentBlob()))
    }

    @Test
    fun maybeDecompressData_unknownBrotliSniffed() {
        val decoded = maybeDecompressData(CompressionType.UNKNOWN, brotliFtypBlob())
        assertNotNull(decoded)
        assertEquals(32, decoded!!.size)
        assertTrue(startsWithSegmentMagic(decoded))
    }

    @Test
    fun maybeDecompressData_unknownGzipStillGunZipped() {
        val plain = mp4Box("ftyp")
        val gzipped = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(plain) }
        }.toByteArray()
        assertEquals(plain.toList(), maybeDecompressData(CompressionType.UNKNOWN, gzipped)!!.toList())
    }

    @Test
    fun maybeDecompressData_unknownRawSegmentPassesThrough() {
        val raw = mp4Box("moof")
        assertNull(maybeDecompressData(CompressionType.UNKNOWN, raw))
    }

    // ---- direct-video-only pair selection (v1.15.5 fallback) ----

    private fun directVideoOnlyStream(itag: Int, url: String): VideoStream = VideoStream.Builder()
        .setId(itag.toString())
        .setContent(url, true)
        .setIsVideoOnly(true)
        .setResolution("1080p")
        .setDeliveryMethod(DeliveryMethod.DASH)
        .build()

    private fun directAudioStream(url: String): AudioStream = AudioStream.Builder()
        .setId("140")
        .setContent(url, true)
        .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
        .build()

    @Test
    fun selectMergedPair_pairsDirectVideoOnlyWithDirectAudio() {
        val video = directVideoOnlyStream(137, "https://example.com/video137")
        val audio = directAudioStream("https://example.com/audio140")
        val pair = QualitySelector.selectMergedPair(listOf(video), listOf(audio))
        assertNotNull(pair)
        assertEquals(video, pair!!.video)
        assertEquals(audio, pair.audio)
    }

    @Test
    fun selectMergedPair_noPairWithoutAudioUrl() {
        val video = directVideoOnlyStream(137, "https://example.com/video137")
        val audioNoUrl = audioStream(DeliveryMethod.PROGRESSIVE_HTTP, null)
        assertNull(QualitySelector.selectMergedPair(listOf(video), listOf(audioNoUrl)))
    }

    @Test
    fun selectMergedPair_noPairForSabrOnlyVideo() {
        val sabrVideo = videoStream(137, DeliveryMethod.SABR, sabrInfo())
        val audio = directAudioStream("https://example.com/audio140")
        assertNull(QualitySelector.selectMergedPair(listOf(sabrVideo), listOf(audio)))
    }

    // ---- SABR segment guard + probe (v1.15.9) ----

    @Test
    fun requireSegmentMagic_acceptsRealSegments() {
        assertEquals(
            mp4Box("ftyp").toList(),
            requireSegmentMagic(mp4Box("ftyp"), 137, 1, true, "unknown").toList()
        )
        assertEquals(
            mp4Box("moof").toList(),
            requireSegmentMagic(mp4Box("moof"), 137, 2, false, "none").toList()
        )
        val ebml = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x02)
        assertEquals(
            ebml.toList(),
            requireSegmentMagic(ebml, 251, 0, true, "gzip").toList()
        )
    }

    @Test
    fun requireSegmentMagic_rejectsXmlErrorDocument() {
        // The direct path's Guzarish bytes, as a SABR segment: an
        // XML error document must be refused here, not handed to
        // the player to fail as the cryptic code 3003.
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><errors>"
            .toByteArray(Charsets.US_ASCII)
        try {
            requireSegmentMagic(xml, 137, 1, true, "unknown")
            fail("expected SabrProtocolException")
        } catch (e: SabrProtocolException) {
            assertTrue(e.message!!.contains("itag=137"))
            assertTrue(e.message!!.contains("seq=1"))
            assertTrue(e.message!!.contains("firstBytes=3c3f786d6c207665"))
        }
    }

    @Test
    fun requireSegmentMagic_rejectsJsonGarbageEmptyAndRawGzip() {
        val json = "{\"error\": 403}".toByteArray(Charsets.US_ASCII)
        try {
            requireSegmentMagic(json, 251, 3, false, "unknown")
            fail("expected SabrProtocolException for JSON")
        } catch (e: SabrProtocolException) {
            assertTrue(e.message!!.contains("itag=251"))
        }
        try {
            requireSegmentMagic(byteArrayOf(), 137, 0, true, "none")
            fail("expected SabrProtocolException for empty")
        } catch (e: SabrProtocolException) {
            assertTrue(e.message!!.contains("bytes=0"))
        }
        // Raw gzip bytes are compressed data, not media.
        try {
            requireSegmentMagic(
                byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00), 137, 0, true, "unknown"
            )
            fail("expected SabrProtocolException for raw gzip")
        } catch (e: SabrProtocolException) {
            assertTrue(e.message!!.contains("firstBytes=1f8b0800"))
        }
    }

    @Test
    fun sabrProbe_resetClearsAndRecordKeepsLongestFirstBytes() {
        SabrProbe.reset()
        assertNull(SabrProbe.videoItag)
        assertNull(SabrProbe.firstBytes)
        SabrProbe.recordSelectedItags(137, 251)
        assertEquals(137, SabrProbe.videoItag)
        assertEquals(251, SabrProbe.audioItag)
        SabrProbe.recordSegment("none", 1L, "3c3f786d", 1234, "unknown", true)
        assertEquals("3c3f786d", SabrProbe.firstBytes)
        assertEquals(1234, SabrProbe.segmentBytes)
        assertEquals(true, SabrProbe.segmentIsInit)
        // The data source's 16-byte hex wins over the 8-byte one.
        SabrProbe.recordFirstBytes("3c3f786d6c2076657273696f6e3d2231")
        assertEquals("3c3f786d6c2076657273696f6e3d2231", SabrProbe.firstBytes)
        SabrProbe.recordRefusedNonMedia()
        assertTrue(SabrProbe.refusedNonMedia)
        SabrProbe.reset()
        assertNull(SabrProbe.videoItag)
        assertNull(SabrProbe.firstBytes)
        assertFalse(SabrProbe.refusedNonMedia)
    }
}
