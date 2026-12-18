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
}
