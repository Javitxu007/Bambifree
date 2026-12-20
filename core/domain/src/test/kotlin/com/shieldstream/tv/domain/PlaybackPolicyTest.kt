package com.shieldstream.tv.domain

import com.shieldstream.tv.model.MemoryProfile
import com.shieldstream.tv.model.PlaybackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPolicyTest {
    @Test
    fun `automatic full profile preserves previous player defaults`() {
        val policy = PlaybackPolicy.automatic(768L * MIB)

        assertEquals(MemoryProfile.FULL, policy.memoryProfile)
        assertEquals(50, policy.minBufferSeconds)
        assertEquals(80, policy.maxBufferSeconds)
        assertEquals(112 * MIB, policy.targetBufferBytes)
        assertTrue(policy.seekThumbnails)
    }

    @Test
    fun `automatic constrained profile reduces memory use`() {
        val policy = PlaybackPolicy.automatic(256L * MIB)

        assertEquals(MemoryProfile.CONSTRAINED, policy.memoryProfile)
        assertEquals(20, policy.minBufferSeconds)
        assertEquals(35, policy.maxBufferSeconds)
        assertEquals(24 * MIB, policy.targetBufferBytes)
        assertEquals(2_500, policy.bufferForPlaybackMs)
        assertEquals(4_000, policy.bufferForPlaybackAfterRebufferMs)
        assertEquals(0, policy.backBufferMs)
        assertFalse(policy.seekThumbnails)
    }


    @Test
    fun `automatic profile treats 512 MB app heaps as constrained`() {
        val policy = PlaybackPolicy.automatic(512L * MIB)

        assertEquals(MemoryProfile.CONSTRAINED, policy.memoryProfile)
        assertEquals(24 * MIB, policy.targetBufferBytes)
        assertEquals(0, policy.backBufferMs)
    }

    @Test
    fun `custom policy keeps manual preferences`() {
        val policy = PlaybackPolicy.custom(maxBufferSeconds = 90, seekThumbnails = false)

        assertEquals(90, policy.maxBufferSeconds)
        assertEquals(112 * MIB, policy.targetBufferBytes)
        assertFalse(policy.seekThumbnails)
    }

    @Test
    fun `custom low memory buffer preserves 1_0_8 timings`() {
        val policy = PlaybackPolicy.custom(maxBufferSeconds = 40, seekThumbnails = true)

        assertEquals(20, policy.minBufferSeconds)
        assertEquals(40, policy.maxBufferSeconds)
        assertEquals(32 * MIB, policy.targetBufferBytes)
        assertEquals(3_000, policy.bufferForPlaybackMs)
        assertEquals(0, policy.backBufferMs)
    }

    @Test
    fun `RAM streaming increases time reserves without enlarging memory budgets`() {
        val base = PlaybackPolicy.automatic(256L * MIB)
        val ram = base.forRamStreaming()
        assertEquals(5_000, ram.bufferForPlaybackMs)
        assertEquals(9_000, ram.bufferForPlaybackAfterRebufferMs)
        assertEquals(base, ram.copy(
            bufferForPlaybackMs = base.bufferForPlaybackMs,
            bufferForPlaybackAfterRebufferMs = base.bufferForPlaybackAfterRebufferMs,
        ))
        val full = PlaybackPolicy.automatic(768L * MIB)
        assertEquals(full, full.forRamStreaming())
    }

    private companion object {
        const val MIB = 1024 * 1024
    }
}
