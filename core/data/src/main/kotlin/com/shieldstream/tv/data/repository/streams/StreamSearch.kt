package com.shieldstream.tv.data.repository.streams

import android.util.Log
import com.shieldstream.tv.data.security.TokenStore
import com.shieldstream.tv.domain.ApiService
import com.shieldstream.tv.domain.OpenCatalogProviders
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.StremioAddons
import com.shieldstream.tv.domain.StreamResults
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.Episode
import com.shieldstream.tv.model.MediaType
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.network.api.TmdbApi
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.strings.R as StringsR
import com.shieldstream.tv.strings.Texts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Búsqueda de fuentes de un título: lanza a la vez todos los buscadores activos y va emitiendo lo que llega, con
 * cada fuente en la sección de su buscador y, para los que aún no han respondido o no han dado nada, el motivo.
 * Cada buscador vive en su propio fichero; aquí solo se reparten y se juntan.
 */
internal class StreamSearch(
    private val tmdb: TmdbApi,
    torrentio: TorrentioApi,
    private val store: TokenStore,
    private val settings: SettingsRepository,
    private val texts: Texts,
    private val key: () -> String,
) {
    private val titles = ReleaseTitles(tmdb, key)
    private val addons = AddonStreams(torrentio, store, settings, titles, texts)
    private val openFinders = OpenCatalogProviderSearch(torrentio, texts)
    private data class Request(val id: String, val label: String, val search: suspend () -> List<StreamSource>)

    // The installed manifest is the user's explicit opt-in. The old indexer enable/disable list
    // must not silently disable the compatible addons in a fresh installation.
    fun streams(item: CatalogItem, episode: Episode?): Flow<StreamResults> = channelFlow {
        val configured = StremioAddons.parse(store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)).orEmpty())
        val disabled = settings.disabledAddonIds.first()
        val valid = configured.filter { it.isValid && it.id !in disabled }
        val imdbId = item.imdbId ?: resolveImdb(item)
        val openSources = if (item.type == MediaType.MOVIE && settings.openMoviesEnabled.first()) OpenMovieSources.forImdb(imdbId) else emptyList()
        val openProviders = if (item.type == MediaType.MOVIE && OpenCatalogProviderSearch.supports(imdbId)) settings.sourceProviders.first().intersect(OpenCatalogProviders.supported) else emptySet()
        if (valid.isEmpty() && openProviders.isEmpty()) {
            val note = when {
                configured.isEmpty() -> "No hay addons instalados. Abre Ajustes → Addons o Configurar desde el móvil."
                configured.none { it.isValid } -> "Los manifests guardados no son válidos. Revísalos en Ajustes."
                else -> "Los addons instalados están desactivados."
            }
            send(StreamResults(openSources, if (openSources.isEmpty()) mapOf("Addons" to note) else emptyMap(), emptySet()))
            return@channelFlow
        }
        if (imdbId == null) {
            send(StreamResults(openSources, mapOf("Addons" to "Este título no tiene identificador IMDb."), emptySet()))
            return@channelFlow
        }
        val (type, streamId) = if (item.type == MediaType.TV) {
            val ep = episode ?: error(texts.get(StringsR.string.data_pick_an_episode))
            "series" to "$imdbId:${ep.season}:${ep.number}"
        } else {
            "movie" to imdbId
        }
        val sections = valid.mapIndexed { index, addon ->
            val sameHost = valid.count { it.host == addon.host }
            val section = when {
                addon.manifestUrl == StremioAddons.OPEN_TEST_MANIFEST -> "Bichu · Addon abierto externo"
                sameHost > 1 -> "${addon.host} · ${index + 1}"
                else -> addon.host
            }
            Request(addon.id, section) {
                addons.streams(checkNotNull(addon.baseUrl), item, type, streamId, label = section, authorized = true)
            }
        } + openProviders.map { provider ->
            Request("open:${provider.name}", OpenCatalogProviders.label(provider)) {
                openFinders.search(provider, item, imdbId)
            }
        }
        val results = linkedMapOf<String, Result<List<StreamSource>>>()
        val lock = Mutex()
        fun snapshot(): StreamResults {
            val sources = sections.flatMap { (id, section) ->
                results[id]?.getOrNull().orEmpty().map { source ->
                    source.copy(id = "${id}:${source.id}", provider = section)
                }
            }.distinctBy { Triple(it.provider, it.infoHash.lowercase(), it.fileIdx) }
            val pending = sections.filter { it.id !in results }.map { it.label }.toSet()
            val unavailable = sections.mapNotNull { (id, section) ->
                val result = results[id] ?: return@mapNotNull null
                when {
                    result.isFailure -> section to when {
                        result.exceptionOrNull() is TimeoutCancellationException -> "Tiempo de espera agotado."
                        result.exceptionOrNull() is NoCompatibleOpenSources -> "Recibidas ${(result.exceptionOrNull() as NoCompatibleOpenSources).returned}; ninguna coincide con la obra abierta."
                        result.exceptionOrNull()?.message?.contains("HTTP 404") == true -> "No ofrece fuentes para este título (404)."
                        result.exceptionOrNull()?.message?.contains("HTTP 401") == true ||
                            result.exceptionOrNull()?.message?.contains("HTTP 403") == true -> "Acceso al addon rechazado (revisa su configuración)."
                        else -> "No ha respondido o su respuesta no es compatible."
                    }
                    result.getOrNull().isNullOrEmpty() -> section to "No hay vídeos compatibles para este título."
                    else -> null
                }
            }.toMap()
            return StreamResults(openSources + mergeOpenSwarmHints(sources), unavailable, pending)
        }
        send(snapshot())
        coroutineScope {
            sections.map { request ->
                val (id, section) = request
                launch {
                    val result = try {
                        Result.success(withTimeout(PROVIDER_TIMEOUT_MS) {
                            request.search()
                        })
                    } catch (e: TimeoutCancellationException) {
                        Result.failure(e)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    Log.i("Catalog", "Addon ${id.take(8)}: ${result.getOrNull()?.size ?: 0} fuentes; error=${result.isFailure}")
                    lock.withLock {
                        results[id] = result
                        send(snapshot())
                    }
                }
            }.joinAll()
        }
    }

    private suspend fun resolveImdb(item: CatalogItem): String? {
        val numericId = item.id.toIntOrNull() ?: return null
        return runCatching {
            if (item.type == MediaType.TV) {
                tmdb.tvExternalIds(numericId, key()).imdb_id
            } else {
                tmdb.movieExternalIds(numericId, key()).imdb_id
            }
        }.getOrNull()
    }

    private companion object {
        const val PROVIDER_TIMEOUT_MS = 25_000L
    }
}
