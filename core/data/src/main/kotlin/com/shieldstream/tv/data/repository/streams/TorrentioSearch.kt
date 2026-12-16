package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.data.repository.ShowNameFilter
import com.shieldstream.tv.data.repository.debridErrorMessage
import com.shieldstream.tv.data.repository.isDebridError
import com.shieldstream.tv.data.repository.torrentioConfig
import com.shieldstream.tv.data.security.TokenStore
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.MediaType
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.strings.R as StringsR
import com.shieldstream.tv.strings.Texts
import kotlinx.coroutines.flow.first

/**
 * Torrentio y los addons con su mismo formato (Peerflix). Con Real-Debrid se piden los torrents y los resuelve la
 * app; con cualquier otro servicio se piden ya configurados con su clave y devuelven enlaces /resolve/.
 */
internal class TorrentioSearch(
    private val torrentio: TorrentioApi,
    private val store: TokenStore,
    private val settings: SettingsRepository,
    private val titles: ReleaseTitles,
    private val addons: AddonStreams,
    private val texts: Texts,
) {
    suspend fun streams(p: SourceProvider, item: CatalogItem, type: String, streamId: String): List<StreamSource> {
        val base = checkNotNull(p.baseUrl)
        val language = if (settings.spanishFirst.first() && p == SourceProvider.TORRENTIO) "language=spanish" else null
        val configuredBase = if (language == null) base else "$base/$language"
        // No se envían claves Debrid. Solo se conservan resultados que ya sean enlaces HTTP reproducibles.
        val sources = addons.streams(configuredBase, item, type, streamId, label = p.name, directLinks = true)
        if (p != SourceProvider.PEERFLIX) return sources
        // Peerflix puede mezclar títulos parecidos; filtrar series/películas ajenas.
        val names = titles.showTitlesFor(item)
        return sources.filter { ShowNameFilter.matches(it.title, names, movie = item.type != MediaType.TV) }
    }

}
