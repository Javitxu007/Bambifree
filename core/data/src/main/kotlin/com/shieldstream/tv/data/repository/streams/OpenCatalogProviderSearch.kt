package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.domain.OpenCatalogProviders
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.Episode
import com.shieldstream.tv.model.MediaType
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.network.dto.TorrentioStreamDto
import com.shieldstream.tv.strings.Texts
import java.util.Locale

internal class NoCompatibleOpenSources(val returned: Int) : Exception()

/**
 * Original provider adapters, limited to explicitly licensed open works.
 * Accept a known official info hash or a matching release of the same licensed film.
 * Title metadata is not a cryptographic proof of a third-party file's contents.
 */
internal class OpenCatalogProviderSearch(
    private val api: TorrentioApi,
    texts: Texts,
) {
    private val indexers = TorrentIndexers(api, texts)
    suspend fun search(provider: SourceProvider, item: CatalogItem, imdb: String, episode: Episode? = null): List<StreamSource> {
        if (!supports(imdb, item.type, episode)) return emptyList()
        val isSeries = item.type == MediaType.TV
        val work = if (isSeries) Work("Pioneer One S01E01", 2010) else works[imdb] ?: return emptyList()
        val officialHash = if (isSeries) OpenEpisodeSources.verifiedHash(imdb, episode) else VerifiedOpenHashes.byImdb[imdb]
        val streamPath = if (isSeries) {
            val ep = requireNotNull(episode)
            "series/$imdb:${ep.season}:${ep.number}"
        } else "movie/$imdb"
        val dtos = when (provider) {
            SourceProvider.TORRENTIO, SourceProvider.PEERFLIX ->
                api.streamsAt("${provider.baseUrl}/stream/$streamPath.json").streams
            SourceProvider.THEPIRATEBAY -> indexers.pirateBay(work.title).map { indexers.dto(provider, it) }
            SourceProvider.KNABEN -> indexers.knaben(work.title, listOf(3000000)).map { indexers.dto(provider, it) }
            SourceProvider.NYAA -> indexers.nyaa(work.title).map { indexers.dto(provider, it) }
            else -> emptyList()
        }
        val mapped = dtos.asSequence().take(500)
            .filter { dto ->
                dto.url == null && (dto.fileIdx?.let { it in 0..4095 } != false) &&
                    (officialHash != null && dto.infoHash?.equals(officialHash, ignoreCase = true) == true ||
                        (!isSeries && matchesWork(dto, work)))
            }
            .mapNotNull { it.toAuthorizedAddonSource(item, OpenCatalogProviders.label(provider)) }
            .map { if (it.languages.isEmpty()) it.copy(languages = listOf("EN")) else it }
            // The documented pilot release contains one full episode; auto-select its main video,
            // not an arbitrary sample index supplied by an indexer.
            .map { if (isSeries) it.copy(fileIdx = null, season = episode?.season, episode = episode?.number) else it }
            .distinctBy { it.infoHash to it.fileIdx }
            .take(100).toList()
        if (mapped.isEmpty() && dtos.isNotEmpty()) throw NoCompatibleOpenSources(dtos.size)
        return mapped
    }

    private fun matchesWork(dto: TorrentioStreamDto, work: Work): Boolean {
        val wanted = normalize(work.title)
        val candidates = listOfNotNull(dto.behaviorHints?.filename, dto.title.lineSequence().firstOrNull(),
            dto.description?.lineSequence()?.firstOrNull())
        return candidates.any { value ->
            val cleaned = value.substringAfterLast('/').trim().replace(Regex("^(?:\\[[^]]{1,40}\\]\\s*)+"), "")
            val normal = normalize(cleaned)
            val suffix = normal.removePrefix(wanted).trim()
            (normal == wanted || normal.startsWith("$wanted ")) &&
                !Regex("\\b(?:season|episode|collection|pack|s[0-9]{1,2}e[0-9]{1,3})\\b").containsMatchIn(suffix) &&
                Regex("\\b(?:19|20)[0-9]{2}\\b").findAll(suffix).all { it.value == work.year.toString() } &&
                (suffix.isBlank() || suffix.substringBefore(' ') in allowedSuffix || suffix.startsWith(work.year.toString()))
        }
    }

    private fun normalize(value: String) = value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private data class Work(val title: String, val year: Int)
    companion object {
        // Blender's open movies with publicly documented Creative Commons licenses.
        private val works = mapOf(
            "tt2285752" to Work("Tears of Steel", 2012),
            "tt1727587" to Work("Sintel", 2010),
            "tt1254207" to Work("Big Buck Bunny", 2008),
            "tt0807840" to Work("Elephants Dream", 2006),
        )
        private val allowedSuffix = setOf("mp4", "mkv", "avi", "mov", "webm", "1080p", "720p", "480p", "2160p", "4k", "8k", "hd", "fhd", "uhd", "blender", "open", "creative", "x264", "x265", "h264", "h265", "web", "bluray", "bdrip", "webrip", "hfr", "3d", "english", "spanish", "castellano", "español")
        fun supports(imdb: String?, type: MediaType = MediaType.MOVIE, episode: Episode? = null): Boolean =
            if (type == MediaType.MOVIE) imdb != null && imdb in works
            else OpenEpisodeSources.verifiedHash(imdb, episode) != null
    }
}
