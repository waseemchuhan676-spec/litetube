/*
 * (v1.15.6) Unit tests for the direct-path first-bytes verdicts:
 * the Guzarish 3003 on v1.15.5 proved the failing bytes never reach
 * the SABR diagnostics — the source is direct — so the recording
 * data source judges the first bytes ExoPlayer actually reads.
 * Pure JVM — no Android, no network. The wrapper itself (Media3
 * DataSource) is verified on the phone test instead.
 */
package com.litetube.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectStreamProbeTest {

    @Test
    fun `mp4 init segment is video`() {
        val bytes = byteArrayOf(0x00, 0x00, 0x00, 0x18) +
            "ftyp".toByteArray(Charsets.US_ASCII) +
            "isom".toByteArray(Charsets.US_ASCII)
        assertTrue(DirectStreamProbe.looksLikeVideo(bytes))
        assertFalse(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `mp4 media segment moof is video`() {
        val bytes = byteArrayOf(0x00, 0x00, 0x00, 0x10) +
            "moof".toByteArray(Charsets.US_ASCII)
        assertTrue(DirectStreamProbe.looksLikeVideo(bytes))
    }

    @Test
    fun `webm ebml header is video`() {
        val bytes = byteArrayOf(
            0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x00, 0x00, 0x00
        )
        assertTrue(DirectStreamProbe.looksLikeVideo(bytes))
        assertFalse(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `flv header is video`() {
        val bytes = "FLV".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x01, 0x05)
        assertTrue(DirectStreamProbe.looksLikeVideo(bytes))
    }

    @Test
    fun `html error body is text not video`() {
        val bytes = "<html><head><title>Error</title>".toByteArray(Charsets.US_ASCII)
        assertFalse(DirectStreamProbe.looksLikeVideo(bytes))
        assertTrue(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `xml manifest is text not video`() {
        val bytes = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>".toByteArray(Charsets.US_ASCII)
        assertFalse(DirectStreamProbe.looksLikeVideo(bytes))
        assertTrue(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `json error body is text not video`() {
        val bytes = "{\"error\":{\"code\":403}}".toByteArray(Charsets.US_ASCII)
        assertFalse(DirectStreamProbe.looksLikeVideo(bytes))
        assertTrue(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `empty is neither video nor text`() {
        val bytes = byteArrayOf()
        assertFalse(DirectStreamProbe.looksLikeVideo(bytes))
        assertFalse(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `short garbage is neither video nor text`() {
        val bytes = byteArrayOf(0x01, 0x02, 0x03)
        assertFalse(DirectStreamProbe.looksLikeVideo(bytes))
        assertFalse(DirectStreamProbe.looksLikeText(bytes))
    }

    @Test
    fun `firstBytesHex formats sixteen bytes lowercase`() {
        val bytes = ByteArray(20) { it.toByte() }
        assertEquals("000102030405060708090a0b0c0d0e0f", DirectStreamProbe.firstBytesHex(bytes))
    }

    @Test
    fun `asciiSnippet keeps xml readable`() {
        val bytes = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><MPD ".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><MPD ",
            DirectStreamProbe.asciiSnippet(bytes)
        )
    }

    @Test
    fun `asciiSnippet shows error document tag`() {
        val bytes = "<?xml version=\"1.0\"?><Error><Code>Forbidden</Code>".toByteArray(Charsets.US_ASCII)
        assertTrue(DirectStreamProbe.asciiSnippet(bytes).contains("<Error>"))
    }

    @Test
    fun `asciiSnippet dots binary bytes`() {
        val bytes = byteArrayOf(0x00, 0x01, 0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
            "ftyp".toByteArray(Charsets.US_ASCII)
        assertEquals("...E..ftyp", DirectStreamProbe.asciiSnippet(bytes))
    }

    @Test
    fun `asciiSnippet caps at max and empty is empty`() {
        val bytes = "a".repeat(100).toByteArray(Charsets.US_ASCII)
        assertEquals(48, DirectStreamProbe.asciiSnippet(bytes).length)
        assertEquals("", DirectStreamProbe.asciiSnippet(byteArrayOf()))
    }

    @Test
    fun `xmlHeadline names googlevideo error document`() {
        val bytes = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><errors><error><domain>usageLimits</domain>".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><errors>",
            DirectStreamProbe.xmlHeadline(bytes)
        )
    }

    @Test
    fun `xmlHeadline names MPD manifest`() {
        val bytes = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" ".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><MPD>",
            DirectStreamProbe.xmlHeadline(bytes)
        )
    }

    @Test
    fun `xmlHeadline names single Error root tag`() {
        val bytes = "<?xml version=\"1.0\"?><Error><Code>Forbidden</Code></Error>".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "<?xml version=\"1.0\"?><Error>",
            DirectStreamProbe.xmlHeadline(bytes)
        )
    }

    @Test
    fun `xmlHeadline falls back to first chars without declaration`() {
        val bytes = "<html><head><title>Error</title></head>".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "<html><head><title>Error</title></head>",
            DirectStreamProbe.xmlHeadline(bytes)
        )
        assertEquals("", DirectStreamProbe.xmlHeadline(byteArrayOf()))
    }
}
