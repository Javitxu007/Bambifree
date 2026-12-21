package com.shieldstream.tv.data.repository.streams

import android.util.Log
import com.shieldstream.tv.data.library.AuthorizedLibrary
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
import kotlinx.coroutines.withTimeoutOrNull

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
    private val authorizedLibrary: AuthorizedLibrary? = null,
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
        val imdbId = item.imdbId?.takeIf { validImdbId(it) }
            ?: withTimeoutOrNull(IMDB_LOOKUP_TIMEOUT_MS) { resolveImdb(item) }?.takeIf { validImdbId(it) }
        val openSources = if (settings.openMoviesEnabled.first()) {
            if (item.type == MediaType.MOVIE) OpenMovieSources.forImdb(imdbId)
            else OpenEpisodeSources.forEpisode(imdbId, episode)
        } else emptyList()
        val baseSources = authorizedLibrary?.catalogSources(item, episode, imdbId).orEmpty() + openSources
        val enabledOpenProviders = settings.sourceProviders.first().intersect(OpenCatalogProviders.supported)
        val openProviders = if (OpenCatalogProviderSearch.supports(imdbId, item.type, episode)) enabledOpenProviders else emptySet()
        val openScopeNotes = (enabledOpenProviders - openProviders).associate {
            OpenCatalogProviders.label(it) to "Buscador de obras abiertas: este título no está incluido."
        }
        if (valid.isEmpty() && openProviders.isEmpty()) {
            val note = when {
                configured.isEmpty() -> "No hay addons externos instalados. Los buscadores integrados solo ofrecen obras abiertas verificadas. Puedes añadir un addon autorizado desde Ajustes o el móvil."
                configured.none { it.isValid } -> "Los manifests guardados no son válidos. Revísalos en Ajustes."
                else -> "Los addons instalados están desactivados."
            }
            send(StreamResults(baseSources, (if (baseSources.isEmpty()) mapOf("Addons" to note) else emptyMap()) + openScopeNotes, emptySet()))
            return@channelFlow
        }
        val type = if (item.type == MediaType.TV) "series" else "movie"
        val suffix = if (item.type == MediaType.TV) {
            val ep = episode ?: error(texts.get(StringsR.string.data_pick_an_episode))
            ":${ep.season}:${ep.number}"
        } else ""
        val streamId = imdbId?.let { it + suffix }
        val tmdbStreamId = item.id.toIntOrNull()?.takeIf { it > 0 }?.let { "tmdb:$it$suffix" }
        if (streamId == null && tmdbStreamId == null) {
            send(StreamResults(baseSources, mapOf("Addons" to "Este título no tiene identificador compatible."), emptySet()))
            return@channelFlow
        }
        val sections = valid.mapIndexed { index, addon ->
            val sameHost = valid.count { it.host == addon.host }
            val section = when {
                addon.manifestUrl == StremioAddons.OPEN_TEST_MANIFEST -> "Bichu · Addon abierto externo"
                sameHost > 1 -> "${addon.host} · ${index + 1}"
                else -> addon.host
            }
            Request(addon.id, section) {
                addons.configuredStreams(checkNotNull(addon.baseUrl), item, type, streamId, tmdbStreamId, section)
            }
        } + openProviders.map { provider ->
            Request("open:${provider.name}", OpenCatalogProviders.label(provider)) {
                openFinders.search(provider, item, checkNotNull(imdbId), episode)
            }
        }
        val results = linkedMapOf<String, Result<List<StreamSource>>>()
        val lock = Mutex()
        fun snapshot(): StreamResults {
            val sources = sections.flatMap { (id, section) ->
                results[id]?.getOrNull().orEmpty().map { source ->
                    source.copy(id = "${id}:${source.id}", provider = section)
                }
            }.distinctBy { Triple(it.provider, it.directUrl ?: it.infoHash.lowercase().ifBlank { it.id }, it.fileIdx) }
            val pending = sections.filter { it.id !in results }.map { it.label }.toSet()
            val unavailable = sections.mapNotNull { (id, section) ->
                val result = results[id] ?: return@mapNotNull null
                when {
                    result.isFailure -> section to when {
                        result.exceptionOrNull() is TimeoutCancellationException -> "Tiempo de espera agotado."
                        result.exceptionOrNull() is NoCompatibleCatalogId -> "El addon no declara un identificador compatible para este título."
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
            return StreamResults(baseSources + mergeOpenSwarmHints(sources), unavailable + openScopeNotes, pending)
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
        return try {
            if (item.type == MediaType.TV) {
                tmdb.tvExternalIds(numericId, key()).imdb_id
            } else {
                tmdb.movieExternalIds(numericId, key()).imdb_id
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val PROVIDER_TIMEOUT_MS = 25_000L
        // A slow metadata service must not prevent configured namespace-aware addons
        // or linked local sources from working with their existing TMDB ID.
        const val IMDB_LOOKUP_TIMEOUT_MS = 5_000L
        fun validImdbId(id: String): Boolean = id.matches(Regex("tt[0-9]{5,12}"))
    }
}
