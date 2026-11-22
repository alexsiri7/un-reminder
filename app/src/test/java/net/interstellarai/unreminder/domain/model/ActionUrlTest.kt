package net.interstellarai.unreminder.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionUrlTest {

    @Test
    fun `accepts the YouTube search URL the worker prompt asks for`() {
        assertTrue(isYouTubeSearchUrl("https://www.youtube.com/results?search_query=C+major+scale"))
        assertTrue(isYouTubeSearchUrl("https://www.youtube.com/results?search_query=squat%20form&sp=EgIQAQ"))
    }

    @Test
    fun `rejects every other URL`() {
        val rejected = listOf(
            "http://www.youtube.com/results?search_query=squat+form",
            "www.youtube.com/results?search_query=squat+form",
            "intent://evil",
            "file:///etc/passwd",
            "https://evil.example/results?search_query=squat+form",
            "https://www.youtube.com.evil.example/results?search_query=squat+form",
            "https://evil.example/?u=https://www.youtube.com/results?search_query=x",
            "https://www.youtube.com@evil.example/results?search_query=squat+form",
            "https://user@www.youtube.com/results?search_query=squat+form",
            "https://www.youtube.com:8443/results?search_query=squat+form",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/redirect?q=https://evil.example",
            "https://www.youtube.com/results",
            "https://www.youtube.com/results?search_query=",
            "https://www.youtube.com/results?search_query=has space",
        )
        for (url in rejected) {
            assertFalse(url, isYouTubeSearchUrl(url))
        }
    }
}
