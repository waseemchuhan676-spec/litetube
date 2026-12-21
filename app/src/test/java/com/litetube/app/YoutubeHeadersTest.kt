package com.litetube.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Phase 1 (v1.15.15): shared googlevideo/YouTube headers. */
class YoutubeHeadersTest {
    @Test
    fun userAgentDoesNotNameTheApp() {
        assertFalse(YoutubeHeaders.USER_AGENT.contains("LittleTube"))
        assertFalse(YoutubeHeaders.USER_AGENT.contains("LiteTube"))
    }

    @Test
    fun originAndRefererAreYoutubeFrontend() {
        assertEquals("https://www.youtube.com", YoutubeHeaders.ORIGIN)
        assertEquals("https://www.youtube.com/", YoutubeHeaders.REFERER)
        assertEquals(
            mapOf(
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/"
            ),
            YoutubeHeaders.defaultRequestProperties
        )
    }
}
