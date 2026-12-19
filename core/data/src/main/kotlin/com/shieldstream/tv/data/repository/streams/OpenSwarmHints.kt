package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.StreamSource
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

private const val MAX_TRACKERS = 6

/** Keep only bounded, valid tracker hints supplied by the provider for this exact v1 hash. */
internal fun openTrackerHints(magnet: String, hash: String): List<String> {
    if (AuthorizedTorrentSources.hexInfoHash(magnet) != hash.lowercase()) return emptyList()
    return magnet.substringAfter('?').split('&').asSequence()
        .filter { it.startsWith("tr=") }
        .mapNotNull { runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrNull() }
        .filter { raw ->
            val uri = runCatching { URI(raw) }.getOrNull()
            raw.length <= 2048 && uri?.scheme?.lowercase() in listOf("http", "https", "udp") &&
                !uri?.host.isNullOrBlank() && uri?.rawUserInfo == null
        }
        .distinct().take(MAX_TRACKERS).toList()
}

/** Only combine public open-catalog finder results, never installed/private addon hints.
 * Keep provider attribution and file index even when several results share a swarm.
 */
internal fun mergeOpenSwarmHints(sources: List<StreamSource>): List<StreamSource> {
    fun eligible(source: StreamSource) = source.id.startsWith("open:") &&
        source.authorizedAddon && source.directUrl == null &&
        AuthorizedTorrentSources.hexInfoHash(source.magnet) == source.infoHash.lowercase()
    val swarms = sources.filter(::eligible).groupBy { it.infoHash.lowercase() }
    return sources.map { source ->
        if (!eligible(source)) return@map source
        val own = openTrackerHints(source.magnet, source.infoHash)
        val extras = swarms[source.infoHash.lowercase()].orEmpty()
            .flatMap { openTrackerHints(it.magnet, it.infoHash) }
            .distinct().filterNot { it in own }.take(MAX_TRACKERS - own.size)
        var magnet = source.magnet
        for (tracker in extras) {
            val candidate = magnet + "&tr=" + URLEncoder.encode(tracker, "UTF-8")
            if (AuthorizedTorrentSources.validMagnet(candidate)) magnet = candidate
        }
        source.copy(magnet = magnet)
    }
}
