package dev.piko.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClipboardLinkDetectionTest {
    private val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)

    @Test fun onlyImportableLinksAreSuggested() {
        val detector = ClipboardLinkDetection()
        assertNull(detector.detect(null))
        assertNull(detector.detect("https://example.com magnet:?xt=invalid"))
        assertEquals(magnet, detector.detect("链接 $magnet https://example.com"))
    }

    @Test fun sameContentIsNeverSuggestedTwiceEvenAfterOtherContent() {
        val detector = ClipboardLinkDetection()
        assertEquals(magnet, detector.detect(magnet))
        val share = "https://mypikpak.com/s/example"
        assertEquals(share, detector.detect(share))
        assertNull(detector.detect(magnet))
        assertNull(detector.detect(share))
    }

    @Test fun externallyHandledLinksAreNotSuggestedAgain() {
        val detector = ClipboardLinkDetection()
        detector.handled(magnet)
        assertNull(detector.detect("复制的链接：$magnet"))
    }

    @Test fun ed2kLinksAreSuggestedToo() {
        val ed2k = "ed2k://|file|Some Movie.mkv|123456|0123456789ABCDEF0123456789ABCDEF|/"
        val detector = ClipboardLinkDetection()
        assertEquals(ed2k, detector.detect("下载：$ed2k"))
        assertNull(detector.detect(ed2k), "same ed2k link must not be suggested twice")
    }

    @Test fun sharePasscodeIsPreserved() {
        assertEquals("https://mypikpak.com/s/example?pwd=1234",
            ClipboardLinkDetection().detect("https://mypikpak.com/s/example 提取码：1234"))
    }
}
