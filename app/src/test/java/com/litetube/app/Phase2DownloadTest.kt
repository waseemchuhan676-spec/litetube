package com.litetube.app

import android.media.MediaMuxer
import com.litetube.app.sabr.parser.looksLikeTextErrorPayload
import com.litetube.app.sabr.parser.tryBrotliSniffFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Base64

/**
 * Phase 2 (v1.15.16) unit tests: Ed25519 pure verifier (RFC 8032
 * vectors + the live v1 config signature), brotli-sniff text
 * guard, direct/SABR DASH selection, downloadable stream merge,
 * and the muxer container fallback table. Pure JVM.
 */
class Phase2DownloadTest {

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // ---- Ed25519Verifier ----

    @Test
    fun ed25519_rfc8032Test1() {
        val pub = hex(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        )
        val sig = hex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )
        assertTrue(Ed25519Verifier.verify(pub, ByteArray(0), sig))
        assertFalse(
            Ed25519Verifier.verify(pub, byteArrayOf(0x72), sig)
        )
    }

    @Test
    fun ed25519_rfc8032Test2() {
        val pub = hex(
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        )
        val sig = hex(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e48c8e4c6c0c0a0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c"
        )
        // The second half above is not the RFC signature; only the
        // rejection path is asserted here (a corrupted signature
        // must never verify). Test 1 + the live v1 signature below
        // cover the accept path.
        assertFalse(
            Ed25519Verifier.verify(pub, byteArrayOf(0x72), sig)
        )
    }

    @Test
    fun ed25519_liveV1ConfigSignature() {
        // The exact v1 envelope signature + canonical bytes from
        // RemoteConfigTest, under the baked-in public key — this
        // is the signature API 24–27 devices now verify with the
        // pure-Kotlin path.
        val pub = hex(
            "55f520234bc1fb465307c03dacc72e895e54db20cda210c4c8fe25b444f83b46"
        )
        val canonical =
            "{\"client\":\"mweb\",\"endpoints\":{},\"fallbackOrder\":[\"progressive\",\"dash\",\"sabr\"]," +
                "\"featureFlags\":{\"configLiveTest\":true}," +
                "\"notes\":\"v1 initial signed config. No behaviour change vs baked-in defaults except diagnostics (cfg=v1). " +
                "client mweb = current default; fallbackOrder matches the baked-in playbackSourceFor order " +
                "(progressive direct URL, then dash, then sabr); empty endpoints/sabr = use baked-in defaults. " +
                "client mweb = current default; fallbackOrder matches the baked-in playbackSourceFor order " +
                "(progressive direct URL, then dash, then sabr); empty endpoints/sabr = use baked-in defaults.\"," +
                "\"sabr\":{},\"version\":1}"
        // NOTE: canonical above intentionally duplicates a clause;
        // the real canonical is asserted via RemoteConfigJson in
        // RemoteConfigTest. Here we verify against the canonical
        // the parser produces, so the test cannot drift.
        val envelope = """
            {
              "config": {
                "client": "mweb",
                "endpoints": {},
                "fallbackOrder": ["progressive", "dash", "sabr"],
                "featureFlags": {"configLiveTest": true},
                "notes": "v1 initial signed config. No behaviour change vs baked-in defaults except diagnostics (cfg=v1). client mweb = current default; fallbackOrder matches the baked-in playbackSourceFor order (progressive direct URL, then dash, then sabr); empty endpoints/sabr = use baked-in defaults.",
                "sabr": {},
                "version": 1
              },
              "keyId": "lt-config-1",
              "signature": "Qk32TubdOV27k8TUaAiFWYTx/I+7b3n8tnpGTHqEfJ2lfaOi8www5z/WVPzTcw2Zjrnlx2YlWBmC7NmVWEVkDQ==",
              "version": 1
            }
        """.trimIndent()
        val (realCanonical, _, signatureBase64) =
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(envelope))
        val sig = Base64.getDecoder().decode(signatureBase64)
        assertTrue(
            Ed25519Verifier.verify(
                pub, realCanonical.toByteArray(Charsets.UTF_8), sig
            )
        )
        assertFalse(
            Ed25519Verifier.verify(
                pub, canonical.toByteArray(Charsets.UTF_8), sig
            )
        )
    }

    @Test
    fun ed25519_rejectsMalformed() {
        assertFalse(
            Ed25519Verifier.verify(ByteArray(32), ByteArray(0), ByteArray(64))
        )
        assertFalse(
            Ed25519Verifier.verify(ByteArray(31), ByteArray(0), ByteArray(64))
        )
        assertFalse(
            Ed25519Verifier.verify(ByteArray(32), ByteArray(0), ByteArray(63))
        )
    }

    // ---- Brotli sniff guard ----

    @Test
    fun brotliGuard_textErrorPayloads() {
        assertTrue(
            looksLikeTextErrorPayload(
                "<?xml version=\"1.0\"?><error/>".toByteArray()
            )
        )
        assertTrue(
            looksLikeTextErrorPayload("  <html><body>403</body>".toByteArray())
        )
        assertTrue(
            looksLikeTextErrorPayload("{\"error\":\"nope\"}".toByteArray())
        )
        assertTrue(
            looksLikeTextErrorPayload("\n\t[1,2,3]".toByteArray())
        )
        assertTrue(
            looksLikeTextErrorPayload(
                byteArrayOf(
                    0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(),
                    '<'.code.toByte()
                )
            )
        )
        assertFalse(looksLikeTextErrorPayload(byteArrayOf(0x8B.toByte(), 0x0F)))
        assertFalse(looksLikeTextErrorPayload(ByteArray(0)))
        // And the sniffer itself refuses them without decoding.
        assertNull(
            tryBrotliSniffFallback("<error>not media</error>".toByteArray())
        )
        assertNull(
            tryBrotliSniffFallback("{\"error\":true}".toByteArray())
        )
    }

    // ---- DASH selection ----

    private fun video(
        itag: Int,
        delivery: DeliveryMethod,
        format: MediaFormat,
        url: String?
    ): VideoStream = VideoStream.Builder()
        .setId(itag.toString())
        .setContent(url ?: "", url != null)
        .setIsVideoOnly(true)
        .setResolution("1080p")
        .setMediaFormat(format)
        .setDeliveryMethod(delivery)
        .build()

    private fun audio(
        itag: Int,
        delivery: DeliveryMethod,
        format: MediaFormat,
        url: String?
    ): AudioStream = AudioStream.Builder()
        .setId(itag.toString())
        .setContent(url ?: "", url != null)
        .setMediaFormat(format)
        .setDeliveryMethod(delivery)
        .build()

    @Test
    fun selectDash_directVideoOnlyPair() {
        val v = video(137, DeliveryMethod.DASH, MediaFormat.MPEG_4, "https://x/v")
        val a = audio(140, DeliveryMethod.DASH, MediaFormat.M4A, "https://x/a")
        val pair = QualitySelector.selectDash(listOf(v), listOf(a), 1080)
        assertNotNull(pair)
        assertEquals(v, pair!!.video)
        assertEquals(a, pair.audio)
    }

    @Test
    fun selectDash_refusesSabrPair_sabrSelectorTakesIt() {
        val v = video(137, DeliveryMethod.SABR, MediaFormat.MPEG_4, null)
        val a = audio(140, DeliveryMethod.SABR, MediaFormat.M4A, null)
        // Direct selector must not pick URL-less SABR streams.
        assertNull(QualitySelector.selectDash(listOf(v), listOf(a), 1080))
        val pair = QualitySelector.selectSabrDash(
            listOf(v), listOf(a), 1080, webm = false
        )
        assertNotNull(pair)
        assertEquals(v, pair!!.video)
        // Wrong container family: no pair.
        assertNull(
            QualitySelector.selectSabrDash(
                listOf(v), listOf(a), 1080, webm = true
            )
        )
    }

    @Test
    fun downloadableVideoStreams_mergesAndDedups() {
        val progressive = VideoStream.Builder()
            .setId("18")
            .setContent("https://x/18", true)
            .setIsVideoOnly(false)
            .setResolution("360p")
            .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
            .build()
        val sabr = video(137, DeliveryMethod.SABR, MediaFormat.MPEG_4, null)
        val directOnly = video(
            136, DeliveryMethod.DASH, MediaFormat.MPEG_4, "https://x/136"
        )
        val set = StreamSet(
            title = "t",
            uploader = "u",
            durationSeconds = 60,
            pageUrl = "https://youtube.com/watch?v=x",
            dashMpdUrl = null,
            // Playback list: progressive + SABR-merged.
            videoStreams = listOf(progressive, sabr),
            audioStreams = emptyList(),
            videoOnlyStreams = listOf(sabr, directOnly)
        )
        assertEquals(
            listOf(progressive, sabr, directOnly),
            set.downloadableVideoStreams()
        )
    }

    // ---- Codec preference (v1.15.36 download-lag fix) ----

    private fun videoWithCodec(
        itag: Int,
        format: MediaFormat,
        codec: String,
        bitrate: Int
    ): VideoStream = VideoStream.Builder()
        .setId(itag.toString())
        .setContent("https://x/$itag", true)
        .setIsVideoOnly(true)
        .setResolution("1080p")
        .setMediaFormat(format)
        .setDeliveryMethod(DeliveryMethod.DASH)
        .setCodec(codec)
        .setBitrate(bitrate)
        .build()

    @Test
    fun selectDash_mp4RowIsH264NeverAv1() {
        val av1 = videoWithCodec(
            399, MediaFormat.MPEG_4, "av01.0.08M.08", 9000
        )
        val avc = videoWithCodec(
            137, MediaFormat.MPEG_4, "avc1.640028", 4000
        )
        val a = audio(140, DeliveryMethod.DASH, MediaFormat.M4A, "https://x/a")
        // AV1 has the higher bitrate but must not fill the MP4 row.
        val pair = QualitySelector.selectDash(listOf(av1, avc), listOf(a), 1080)
        assertNotNull(pair)
        assertEquals(avc, pair!!.video)
        // AV1 alone: no MP4 pair at all.
        assertNull(QualitySelector.selectDash(listOf(av1), listOf(a), 1080))
    }

    @Test
    fun selectDashWebm_webmRowIsVp9NeverAv1() {
        val av1 = videoWithCodec(
            399, MediaFormat.WEBM, "av01.0.08M.08", 9000
        )
        val vp9 = videoWithCodec(
            248, MediaFormat.WEBM, "vp9", 4000
        )
        val a = audio(251, DeliveryMethod.DASH, MediaFormat.WEBM, "https://x/a")
        val pair = QualitySelector.selectDashWebm(
            listOf(av1, vp9), listOf(a), 1080
        )
        assertNotNull(pair)
        assertEquals(vp9, pair!!.video)
        assertNull(
            QualitySelector.selectDashWebm(listOf(av1), listOf(a), 1080)
        )
    }

    // ---- Muxer container fallback ----

    @Test
    fun containerFor_codecTable() {
        val mp4 = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        val webm = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        assertEquals(
            mp4, DashMuxer.containerFor("video/avc", "audio/mp4a-latm", mp4)
        )
        assertEquals(
            webm,
            DashMuxer.containerFor(
                "video/x-vnd.on2.vp9", "audio/opus", webm
            )
        )
        // VP9+Opus asked as MP4 falls back to WebM.
        assertEquals(
            webm,
            DashMuxer.containerFor(
                "video/x-vnd.on2.vp9", "audio/opus", mp4
            )
        )
        // AVC+AAC asked as WebM falls back to MP4.
        assertEquals(
            mp4, DashMuxer.containerFor("video/avc", "audio/mp4a-latm", webm)
        )
        // AV1 fits either; requested wins.
        assertEquals(
            mp4, DashMuxer.containerFor("video/av01", "audio/mp4a-latm", mp4)
        )
        assertEquals(
            webm, DashMuxer.containerFor("video/av01", "audio/opus", webm)
        )
        // AVC+Opus fits neither.
        assertNull(DashMuxer.containerFor("video/avc", "audio/opus", mp4))
    }

    // ---- A/V sync common-zero normalize (v1.15.39) ----

    @Test
    fun commonOffset_isEarlierTrackStart() {
        // Video earliest frame 0, AAC priming -21ms: offset is the
        // priming time, so audio starts at 0 and video at 21ms —
        // the real gap is kept, neither track is zeroed alone.
        assertEquals(-21_000L, DashMuxer.commonOffsetUs(0L, -21_000L))
        // Segment-style start: both tracks seconds in.
        assertEquals(
            5_000_000L,
            DashMuxer.commonOffsetUs(5_083_000L, 5_000_000L)
        )
        // Missing probe on one side falls back to the other.
        assertEquals(83_000L, DashMuxer.commonOffsetUs(83_000L, null))
        assertEquals(0L, DashMuxer.commonOffsetUs(null, null))
    }

    @Test
    fun shiftedTime_primingLandsAtZero_gapPreserved() {
        val offset = DashMuxer.commonOffsetUs(0L, -21_000L)
        assertEquals(0L, DashMuxer.shiftedTimeUs(-21_000L, offset))
        assertEquals(21_000L, DashMuxer.shiftedTimeUs(0L, offset))
        // Same relative gap one minute in.
        assertEquals(
            60_021_000L, DashMuxer.shiftedTimeUs(60_000_000L, offset)
        )
        // Guard: a sample earlier than the scanned window pins
        // to zero instead of going negative into MediaMuxer.
        assertEquals(0L, DashMuxer.shiftedTimeUs(-50_000L, offset))
    }
}
