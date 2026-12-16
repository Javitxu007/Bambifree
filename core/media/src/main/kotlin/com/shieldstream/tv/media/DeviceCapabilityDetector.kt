package com.shieldstream.tv.media

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import com.shieldstream.tv.model.DeviceCapabilities
import com.shieldstream.tv.model.VideoCodec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeviceCapabilityDetector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val displayCapabilities: DisplayCapabilityDetector,
) {
    private val staticCapabilities by lazy {
        DeviceCapabilities(
            model = Build.MODEL.ifBlank { "Android TV" },
            // Use the normal per-app heap class, not Runtime.maxMemory(): the manifest's largeHeap flag
            // can otherwise make a modest Android TV device look like it has ample playback memory.
            heapLimitBytes = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .memoryClass.toLong() * 1024L * 1024L,
            hardwareVideoCodecs = hardwareVideoCodecs(),
            supportedHdr = emptySet(),
        )
    }

    val capabilities: DeviceCapabilities
        get() = staticCapabilities.copy(supportedHdr = displayCapabilities.supportedHdrTypes())

    private fun hardwareVideoCodecs(): Set<VideoCodec> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filterNot { it.isEncoder }
            .filterNot(::isSoftwareDecoder)
            .flatMap { codec -> runCatching { codec.supportedTypes.asList() }.getOrDefault(emptyList()) }
            .mapNotNull(VideoCodec::fromMimeType)
            .toSet()
    }.getOrDefault(emptySet())

    private fun isSoftwareDecoder(codec: android.media.MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return !codec.isHardwareAccelerated
        val name = codec.name.lowercase()
        return SOFTWARE_DECODER_PREFIXES.any(name::startsWith)
    }

    private companion object {
        val SOFTWARE_DECODER_PREFIXES = listOf("omx.google.", "c2.android.", "c2.dav1d.", "c2.lib")
    }
}
