package com.shieldstream.tv.model

/** Only the two bundled, licensed Blender fixtures are enabled in the RAM integration build. */
object RamTestSources {
    const val PROVIDER = "bichu-ram-test"
    const val OPEN_PROVIDER = "Blender · Creative Commons"
    const val TEARS = "bichu-cc-tears"
    const val SINTEL = "bichu-cc-sintel"
    const val STRESS = "bichu-original-stress"
    fun isTest(source: StreamSource): Boolean = asset(source) != null
    fun asset(source: StreamSource): String? =
        if (source.provider != PROVIDER && source.provider != OPEN_PROVIDER) null else when (source.id) {
            TEARS -> "tears.torrent"
            SINTEL -> "sintel.torrent"
            STRESS -> if (source.provider == PROVIDER) "stress.torrent" else null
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

/** Explicit local sources and sources from user-configured compatible addons. */
object AuthorizedTorrentSources {
    private const val PROVIDER = "bichu-authorized-file"
    private const val MAGNET_PROVIDER = "bichu-authorized-magnet"
    private const val URL_PROVIDER = "bichu-authorized-url"
    fun isImported(source: StreamSource): Boolean =
        source.provider == PROVIDER && source.localTorrentUri?.startsWith("content://") == true
    fun isMagnet(source: StreamSource): Boolean =
        (source.provider == MAGNET_PROVIDER || source.authorizedAddon) && validMagnet(source.magnet) && source.directUrl == null
    fun isDirect(source: StreamSource): Boolean = source.provider == URL_PROVIDER && source.directUrl?.let(::validDirectUrl) == true
    fun isManualRamSource(source: StreamSource): Boolean = !source.authorizedAddon && isRamSource(source)
    fun isRamSource(source: StreamSource): Boolean = RamTestSources.isTest(source) || isImported(source) || isMagnet(source)
    fun validMagnet(link: String): Boolean {
        if (link.length > 16384 || !link.startsWith("magnet:?") || link.any { it.isWhitespace() || it.isISOControl() }) return false
        val xt = link.substringAfter('?').split('&').firstOrNull { it.startsWith("xt=") }?.substringAfter('=')
            ?: return false
        val decoded = runCatching { java.net.URLDecoder.decode(xt, "UTF-8") }.getOrNull() ?: return false
        return decoded.matches(Regex("urn:btih:(?:[0-9a-fA-F]{40}|[A-Z2-7]{32})"))
    }
    /** V1 hexadecimal info hash used in standard addon stream responses. */
    fun hexInfoHash(link: String): String? {
        if (!validMagnet(link)) return null
        val xt = link.substringAfter('?').split('&').firstOrNull { it.startsWith("xt=") }?.substringAfter('=') ?: return null
        val hash = runCatching { java.net.URLDecoder.decode(xt, "UTF-8") }.getOrNull()?.removePrefix("urn:btih:") ?: return null
        if (hash.matches(Regex("[a-fA-F0-9]{40}"))) return hash.lowercase()
        if (!hash.matches(Regex("[A-Z2-7]{32}"))) return null
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val bytes = ByteArray(20)
        var acc = 0
        var bits = 0
        var index = 0
        for (c in hash) {
            acc = (acc shl 5) or alphabet.indexOf(c)
            bits += 5
            if (bits >= 8) {
                bits -= 8
                bytes[index++] = (acc shr bits).toByte()
            }
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }
    fun validDirectUrl(link: String): Boolean {
        if (link.length > 16384 || link.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { java.net.URI(link) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() in listOf("https", "http") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null
    }
    fun makeLink(input: String): StreamSource {
        val link = input.trim()
        val magnet = validMagnet(link)
        require(magnet || validDirectUrl(link)) { "Introduce un magnet v1 o una URL HTTP/HTTPS válida." }
        return StreamSource(
            id = "authorized-" + java.util.UUID.randomUUID(),
            title = if (magnet) "Magnet autorizado" else "Vídeo autorizado",
            infoHash = "", fileIdx = null, magnet = if (magnet) link else "",
            quality = Quality.UNKNOWN, hdrType = HdrType.SDR, sizeBytes = 0,
            seeders = null, isCached = false, directUrl = if (magnet) null else link,
            provider = if (magnet) MAGNET_PROVIDER else URL_PROVIDER,
        )
    }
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
