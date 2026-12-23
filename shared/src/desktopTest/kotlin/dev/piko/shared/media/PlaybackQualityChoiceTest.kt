package dev.piko.shared.media

import io.github.nihildigit.pikpak.DownloadLink
import io.github.nihildigit.pikpak.MediaVariant
import io.github.nihildigit.pikpak.VideoInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackQualityChoiceTest {
    private fun variant(
        name: String,
        height: Int,
        isOrigin: Boolean = false,
        url: String = "https://cdn.example/$name.ts",
    ): MediaVariant = MediaVariant(
        mediaId = if (isOrigin) "orig" else name,
        mediaName = if (isOrigin) "Original" else name,
        resolutionName = if (isOrigin) "Original" else name,
        video = VideoInfo(height = height, width = (height * 16) / 9, duration = 600L),
        link = DownloadLink(url = url),
        isOrigin = isOrigin,
    )

    @Test
    fun exactLevelWins() {
        val variants = listOf(variant("Original", 2160, isOrigin = true), variant("1080P", 1080), variant("720P", 720), variant("480P", 480))
        assertEquals("480P", variants.transcodeNameAtMost(480))
        assertEquals("720P", variants.transcodeNameAtMost(720))
    }

    @Test
    fun missingLevelFallsToNextLowerFirst() {
        val variants = listOf(variant("Original", 2160, isOrigin = true), variant("1080P", 1080), variant("360P", 360), variant("720P", 720))
        assertEquals("360P", variants.transcodeNameAtMost(480))
    }

    @Test
    fun noLowerLevelTakesClosestHigherNotOriginal() {
        val variants = listOf(variant("Original", 2160, isOrigin = true), variant("1080P", 1080), variant("720P", 720))
        assertEquals("720P", variants.transcodeNameAtMost(480))
    }

    @Test
    fun onlyHigherTranscodeStillTakesLowestHigher() {
        val variants = listOf(variant("Original", 2160, isOrigin = true), variant("1080P", 1080))
        assertEquals("1080P", variants.transcodeNameAtMost(480))
    }

    @Test
    fun noUsableTranscodeFallsBackToOriginal() {
        assertNull(emptyList<MediaVariant>().transcodeNameAtMost(480))
        assertNull(listOf(variant("Original", 2160, isOrigin = true)).transcodeNameAtMost(480))
        assertNull(listOf(variant("720P", 720, url = "")).transcodeNameAtMost(480))
    }
}
