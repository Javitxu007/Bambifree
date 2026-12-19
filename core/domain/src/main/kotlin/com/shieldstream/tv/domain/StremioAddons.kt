package com.shieldstream.tv.domain

import java.net.URL
import java.security.MessageDigest

data class StremioAddonMetadata(
    val name: String? = null,
    val logoUrl: String? = null,
)

data class StremioAddon(
    val id: String,
    val manifestUrl: String,
    val baseUrl: String?,
    val host: String,
) {
    val isValid: Boolean get() = baseUrl != null
}

object StremioAddons {
    const val OPEN_TEST_MANIFEST = "https://raw.githubusercontent.com/Javitxu007/Bambifree/ebb5925f61f3637b1f5263553966924c93009e02/examples/authorized-addon/manifest.json"

    // Espacios o saltos de línea; comas y punto y coma solo justo después de "manifest.json". Dentro de la URL son
    // parte de la configuración del addon ("providers=mejortorrent,wolfmax4k|language=spanish"): cortar ahí la rompía.
    private val separator = Regex("\\s+|(?<=manifest\\.json)[,;]+\\s*")

    fun parse(raw: String): List<StremioAddon> = raw.trim()
        .takeIf { it.isNotEmpty() }
        ?.split(separator)
        .orEmpty()
        .filter { it.isNotBlank() }
        .map { token ->
            val manifestUrl = token.trim()
            val base = baseUrl(manifestUrl)
            val idSource = base ?: manifestUrl
            StremioAddon(
                id = stableId(idSource),
                manifestUrl = manifestUrl,
                baseUrl = base,
                host = hostOf(manifestUrl),
            )
        }
        .distinctBy { it.id }

    fun serialize(addons: List<StremioAddon>): String = addons.joinToString(" ") { it.manifestUrl }

    fun baseUrl(manifestUrl: String): String? {
        val normalized = manifestUrl.trim().replaceFirst("stremio://", "https://")
        if (!normalized.endsWith("/manifest.json") || normalized.length > 8192) return null
        val parsed = runCatching { URL(normalized) }.getOrNull() ?: return null
        if (parsed.protocol !in setOf("http", "https") || parsed.host.isBlank() ||
            parsed.userInfo != null || parsed.query != null || parsed.ref != null) return null
        return normalized.removeSuffix("/manifest.json")
    }

    private fun hostOf(manifestUrl: String): String = runCatching {
        URL(manifestUrl.replaceFirst("stremio://", "https://")).host
            .takeIf { it.isNotBlank() }?.removePrefix("www.") ?: "Invalid addon"
    }.getOrDefault("Invalid addon")

    private fun stableId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .take(12)
        .joinToString("") { "%02x".format(it) }
}
