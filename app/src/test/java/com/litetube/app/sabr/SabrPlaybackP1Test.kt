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

import com.litetube.app.mergeSabrVideoOnly
import com.litetube.app.sabr.manifest.SabrManifest
import com.litetube.app.sabr.parser.codecMimeFromCodecs
import com.litetube.app.sabr.parser.padBase64Url
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream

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
}
