package com.shieldstream.tv.model

import org.junit.Assert.*
import org.junit.Test

class RamTestSourcesTest {
    @Test fun onlyBundledFixturesAccepted() {
        val tears = RamTestSources.make(RamTestSources.TEARS)
        assertEquals("tears.torrent", RamTestSources.asset(tears))
        assertEquals("sintel.torrent", RamTestSources.asset(RamTestSources.make(RamTestSources.SINTEL)))
        assertEquals("stress.torrent", RamTestSources.asset(RamTestSources.make(RamTestSources.STRESS)))
        assertNull(RamTestSources.asset(tears.copy(id = "arbitrary")))
        assertNull(RamTestSources.asset(tears.copy(provider = "")))
        assertTrue(tears.magnet.isEmpty())
    }
    @Test fun explicitLinksOnly() {
        val magnet = AuthorizedTorrentSources.makeLink("magnet:?xt=urn:btih:" + "a".repeat(40))
        assertTrue(AuthorizedTorrentSources.isMagnet(magnet))
        assertTrue(AuthorizedTorrentSources.isRamSource(magnet))
        assertFalse(AuthorizedTorrentSources.isMagnet(magnet.copy(provider = "")))
        val http = AuthorizedTorrentSources.makeLink("https://example.org/owned.mp4")
        assertTrue(AuthorizedTorrentSources.isDirect(http))
        assertFalse(AuthorizedTorrentSources.isRamSource(http))
        assertFalse(AuthorizedTorrentSources.validDirectUrl("file:///private/video.mp4"))
        assertFalse(AuthorizedTorrentSources.validDirectUrl("https://user:pass@example.org/video.mp4"))
        assertFalse(AuthorizedTorrentSources.validMagnet("magnet:?xt=bad"))
    }
}
