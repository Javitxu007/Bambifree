package com.shieldstream.tv.model

/** Only the two bundled, licensed Blender fixtures are enabled in the RAM integration build. */
object RamTestSources {
    const val PROVIDER = "bichu-ram-test"
    const val TEARS = "bichu-cc-tears"
    const val SINTEL = "bichu-cc-sintel"
    const val STRESS = "bichu-original-stress"
    fun isTest(source: StreamSource): Boolean = asset(source) != null
    fun asset(source: StreamSource): String? =
        if (source.provider != PROVIDER) null else when (source.id) {
            TEARS -> "tears.torrent"
            SINTEL -> "sintel.torrent"
            STRESS -> "stress.torrent"
            else -> null
        }
    fun make(id: String): StreamSource {
        val tears = id == TEARS
        val stress = id == STRESS
        require(tears || stress || id == SINTEL)
        return StreamSource(
            id = id, title = if (stress) "Estrés 1080p · 30 min (local)" else if (tears) "Tears of Steel" else "Sintel",
            infoHash = "", fileIdx = null, magnet = "",
            quality = if (stress) Quality.FHD_1080 else Quality.UNKNOWN, hdrType = HdrType.SDR,
            sizeBytes = if (stress) 3_600_000_000L else (if (tears) 482L else 123L) * 1024 * 1024,
            seeders = null, isCached = false, provider = PROVIDER,
        )
    }
}

/** Explicitly selected local metadata; never constructed by catalog providers. */
object AuthorizedTorrentSources {
    private const val PROVIDER = "bichu-authorized-file"
    fun isImported(source: StreamSource): Boolean =
        source.provider == PROVIDER && source.localTorrentUri?.startsWith("content://") == true
    fun isRamSource(source: StreamSource): Boolean = RamTestSources.isTest(source) || isImported(source)
    fun make(uri: String): StreamSource {
        require(uri.startsWith("content://")) { "Selecciona un documento local" }
        return StreamSource(
            id = "authorized-" + java.util.UUID.randomUUID(), title = "Archivo .torrent autorizado",
            infoHash = "", fileIdx = null, magnet = "", quality = Quality.UNKNOWN,
            hdrType = HdrType.SDR, sizeBytes = 0, seeders = null, isCached = false,
            provider = PROVIDER, localTorrentUri = uri,
        )
    }
}
