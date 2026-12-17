package com.stremio.mobile.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamReserveTest {
    @Test fun reservesSpaceAndRequiresRecoveryBeforeResuming() {
        val mib = 1024L * 1024L
        assertTrue(StreamReserve.canResume(571248640L))
        assertTrue(StreamReserve.low(60698624L))
        assertTrue(StreamReserve.low(440 * mib))
        assertFalse(StreamReserve.low(441 * mib))
        assertFalse(StreamReserve.canResume(503 * mib))
        assertTrue(StreamReserve.canResume(504 * mib))
    }
}
