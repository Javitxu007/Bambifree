package com.shieldstream.tv.model

/** Only the two bundled, licensed Blender fixtures are enabled in the RAM integration build. */
object RamTestSources {
    const val PROVIDER = "bichu-ram-test"
    const val TEARS = "bichu-cc-tears"
    const val SINTEL = "bichu-cc-sintel"
    fun isTest(source: StreamSource): Boolean = asset(source) != null
    fun asset(source: StreamSource): String? =
        if (source.provider != PROVIDER) null else when (source.id) {
            TEARS -> "tears.torrent"
            SINTEL -> "sintel.torrent"
            else -> null
        }
    fun make(id: String): StreamSource {
        val tears = id == TEARS
        require(tears || id == SINTEL)
        return StreamSource(
            id = id, title = if (tears) "Tears of Steel" else "Sintel",
            infoHash = "", fileIdx = null, magnet = "",
            quality = Quality.UNKNOWN, hdrType = HdrType.SDR,
            sizeBytes = (if (tears) 482L else 123L) * 1024 * 1024,
            seeders = null, isCached = false, provider = PROVIDER,
        )
    }
}
