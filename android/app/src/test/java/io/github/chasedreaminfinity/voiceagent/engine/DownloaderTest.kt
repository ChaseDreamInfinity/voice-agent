package io.github.chasedreaminfinity.voiceagent.engine

import org.junit.Assert.*
import org.junit.Test

class DownloaderTest {

    @Test
    fun `parseContentRangeTotal extracts the trailing total`() {
        assertEquals(
            1000L,
            Downloader.parseContentRangeTotal("bytes 0-499/1000"),
        )
        assertEquals(
            3_654_467_584L,
            Downloader.parseContentRangeTotal("bytes 1000000-3654467583/3654467584"),
        )
    }

    @Test
    fun `parseContentRangeTotal returns null for unknown total`() {
        // RFC 7233 §4.2: server may use `*` when total is unknown.
        assertNull(Downloader.parseContentRangeTotal("bytes 0-499/*"))
    }

    @Test
    fun `parseContentRangeTotal returns null for malformed input`() {
        assertNull(Downloader.parseContentRangeTotal(null))
        assertNull(Downloader.parseContentRangeTotal(""))
        assertNull(Downloader.parseContentRangeTotal("bytes 0-499"))
        assertNull(Downloader.parseContentRangeTotal("bytes 0-499/abc"))
    }
}
