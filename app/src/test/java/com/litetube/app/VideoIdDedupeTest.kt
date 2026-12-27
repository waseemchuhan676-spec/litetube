package com.litetube.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** v1.15.24: endless-scroll dedupe keys on the video id, whatever
 *  URL shape each feed handed us. */
class VideoIdDedupeTest {
    private val id = "dQw4w9WgXcQ"

    @Test fun idFromEveryUrlShape() {
        assertEquals(id, videoIdOf("https://www.youtube.com/watch?v=$id&t=42"))
        assertEquals(id, videoIdOf("https://youtu.be/$id?si=abc"))
        assertEquals(id, videoIdOf("https://youtube.com/shorts/$id"))
        assertEquals(id, videoIdOf("https://www.youtube.com/live/$id"))
        assertEquals(id, videoIdOf("https://music.youtube.com/watch?v=$id"))
    }

    @Test fun dedupeDropsSameVideoDifferentShape() {
        val items = listOf(
            VideoItem("A", "chan", 10, "https://www.youtube.com/watch?v=$id"),
            VideoItem("A again", "chan", 10, "https://youtu.be/$id"),
            VideoItem("B", "chan", 10, "https://www.youtube.com/watch?v=abc123XYZ-_")
        )
        val deduped = dedupeVideos(items)
        assertEquals(2, deduped.size)
        assertEquals("A", deduped[0].title)
        assertEquals("B", deduped[1].title)
    }
}
