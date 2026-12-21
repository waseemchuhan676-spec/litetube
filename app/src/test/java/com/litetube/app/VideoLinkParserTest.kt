package com.litetube.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLinkParserTest {
    private val id = "dQw4w9WgXcQ"

    @Test fun watchUrl() {
        val p = VideoLinkParser.parse("https://www.youtube.com/watch?v=$id&t=42")!!
        assertEquals(id, p.videoId)
        assertEquals("https://www.youtube.com/watch?v=$id", p.url)
    }

    @Test fun sharedTextWithShortLink() {
        val p = VideoLinkParser.parse("Check this! https://youtu.be/$id?si=abc wow")!!
        assertEquals(id, p.videoId)
    }

    @Test fun shortsAndMusicAndLive() {
        assertEquals(id, VideoLinkParser.parse("https://youtube.com/shorts/$id")!!.videoId)
        assertEquals(id, VideoLinkParser.parse("https://music.youtube.com/watch?v=$id")!!.videoId)
        assertEquals(id, VideoLinkParser.parse("https://www.youtube.com/live/$id")!!.videoId)
    }

    @Test fun directMedia() {
        val p = VideoLinkParser.parse("https://example.com/video.mp4?token=1")!!
        assertTrue(p.isDirectMedia)
        assertNull(p.videoId)
    }

    @Test fun nonVideoRejected() {
        assertNull(VideoLinkParser.parse("https://example.com/article"))
        assertNull(VideoLinkParser.parse("hello world"))
        assertNull(VideoLinkParser.parse(null))
        assertNull(VideoLinkParser.parse("https://www.youtube.com/feed/subscriptions"))
    }
}
