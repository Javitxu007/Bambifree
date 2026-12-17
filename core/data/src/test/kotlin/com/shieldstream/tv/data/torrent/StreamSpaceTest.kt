package com.stremio.mobile.server

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamSpaceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun refusesRedirectedServerDirectory() {
        val other = tmp.newFolder("other")
        val kept = other.resolve("torrent-cache").apply { writeText("keep") }
        Files.createSymbolicLink(tmp.root.resolve("stream-server").toPath(), other.toPath())
        assertFalse(StreamSpace.clear(tmp.root))
        assertTrue(kept.exists())
    }

    @Test fun cleanupIsScopedAndIdempotent() {
        val other = tmp.newFile("keep")
        val dir = tmp.newFolder("stream-server", "torrent-cache", "nested")
        dir.resolve("piece").writeText("data")
        Files.createSymbolicLink(dir.resolve("link").toPath(), other.toPath())
        assertTrue(StreamSpace.clear(tmp.root))
        assertFalse(dir.parentFile.exists())
        assertTrue(other.exists())
        assertTrue(StreamSpace.clear(tmp.root))
    }
}
