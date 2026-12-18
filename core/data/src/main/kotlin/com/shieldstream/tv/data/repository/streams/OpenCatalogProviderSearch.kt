package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.domain.OpenCatalogProviders
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.strings.Texts

/** Only searches known open works and accepts the exact verified distribution hash. */
internal class OpenCatalogProviderSearch(
    private val api: TorrentioApi,
    texts: Texts,
) {
    private val indexers = TorrentIndexers(api, texts)
    suspend fun search(provider: SourceProvider, item: CatalogItem, imdb: String): List<StreamSource> {
        val hash = VerifiedOpenHashes.byImdb[imdb] ?: return emptyList()
        val title = when (imdb) {
            "tt2285752" -> "Tears of Steel"
            "tt1727587" -> "Sintel"
            else -> return emptyList()
        }
        val dtos = when (provider) {
            SourceProvider.TORRENTIO, SourceProvider.PEERFLIX ->
                api.streamsAt("${provider.baseUrl}/stream/movie/$imdb.json").streams
            SourceProvider.THEPIRATEBAY -> indexers.pirateBay(title).map { indexers.dto(provider, it) }
            SourceProvider.KNABEN -> indexers.knaben(title, listOf(3000000)).map { indexers.dto(provider, it) }
            SourceProvider.NYAA -> indexers.nyaa(title).map { indexers.dto(provider, it) }
            else -> emptyList()
        }
        return dtos.filter { it.infoHash?.equals(hash, ignoreCase = true) == true &&
            it.url == null && (it.fileIdx == null || it.fileIdx == 0) }
            .mapNotNull { it.toAuthorizedAddonSource(item, OpenCatalogProviders.label(provider)) }
            .filter { it.infoHash.equals(hash, ignoreCase = true) }
            .map { it.copy(languages = listOf("EN")) }
            .distinctBy { it.infoHash }
    }
}
