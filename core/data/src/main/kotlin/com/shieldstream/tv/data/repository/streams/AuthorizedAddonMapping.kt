package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.model.SpanishAudio
import com.shieldstream.tv.network.dto.TorrentioStreamDto
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

/** Only called for compatible manifests explicitly installed by the user. */
internal fun TorrentioStreamDto.toAuthorizedAddonSource(item: CatalogItem, label: String): StreamSource? {
    val link = url
    if (link?.contains("/resolve/", ignoreCase = true) == true) return null
    if (fileIdx != null && fileIdx !in 0..4095) return null
    if (link != null && AuthorizedTorrentSources.validDirectUrl(link)) {
        val stable = MessageDigest.getInstance("SHA-256").digest(link.toByteArray()).take(20).joinToString("") { "%02x".format(it) }
        return copy(infoHash = stable).toStreamSource(item)?.let { mapped -> mapped.copy(
            title = titleForLabel(item, label), directUrl = link, magnet = "",
            languages = languageHints(mapped.languages),
            resolveUrl = null, debrid = null, isCached = false, authorizedAddon = true,
        ) }
    }
    if (link != null && !AuthorizedTorrentSources.validMagnet(link)) return null
    val hash = infoHash?.takeIf { it.matches(Regex("[a-fA-F0-9]{40}")) }?.lowercase()
        ?: link?.let(AuthorizedTorrentSources::hexInfoHash) ?: return null
    if (link != null && AuthorizedTorrentSources.hexInfoHash(link) != hash) return null
    // Preserve tracker hints provided by the configured source; no built-in public indexers or trackers.
    val trackers = sources.orEmpty().asSequence().filter { it.startsWith("tracker:") }
        .map { it.removePrefix("tracker:") }.filter { raw ->
            val uri = runCatching { URI(raw) }.getOrNull()
            uri?.scheme?.lowercase() in listOf("http", "https", "udp") && uri?.host != null &&
                uri?.rawUserInfo == null && raw.length <= 2048
        }.distinct().take(6).toList()
    val magnet = buildString {
        append(link ?: "magnet:?xt=urn:btih:$hash")
        trackers.forEach { append("&tr=").append(URLEncoder.encode(it, "UTF-8")) }
    }
    if (!AuthorizedTorrentSources.validMagnet(magnet)) return null
    return copy(infoHash = hash).toStreamSource(item)?.let { mapped -> mapped.copy(
        id = "$hash:${fileIdx ?: -1}", title = titleForLabel(item, label), magnet = magnet, directUrl = null,
        languages = languageHints(mapped.languages),
        resolveUrl = null, debrid = null, isCached = false, authorizedAddon = true,
    ) }
}
private fun TorrentioStreamDto.titleForLabel(item: CatalogItem, label: String): String =
    (title.ifBlank { description.orEmpty() }.lineSequence().firstOrNull { it.isNotBlank() }
        ?: behaviorHints?.filename ?: item.title) + " · " + label

private fun TorrentioStreamDto.languageHints(existing: List<String>): List<String> =
    if (SpanishAudio.score("$name $title ${description.orEmpty()}", existing) >= SpanishAudio.CASTELLANO_MIN)
        (existing + "ES").distinct() else existing
