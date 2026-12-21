package com.shieldstream.tv.data.repository.streams

import android.util.Log
import com.shieldstream.tv.data.repository.aioStreamBases
import com.shieldstream.tv.data.repository.debridErrorMessage
import com.shieldstream.tv.data.repository.isDebridError
import com.shieldstream.tv.data.security.TokenStore
import com.shieldstream.tv.domain.ApiService
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.model.AuthorizedTorrentSources
import kotlinx.coroutines.CancellationException
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.strings.R as StringsR
import com.shieldstream.tv.strings.Texts
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import retrofit2.HttpException
import kotlinx.serialization.json.decodeFromJsonElement
import com.shieldstream.tv.network.dto.TorrentioStreamDto

internal class NoCompatibleCatalogId : Exception()

/**
 * Addons de Stremio: los que añade el usuario (Ajustes → Addons) y Comet, que se configura solo con el debrid activo.
 * Sus resultados pueden ser torrents o enlaces directos ya resueltos por el addon.
 */
internal class AddonStreams(
    private val torrentio: TorrentioApi,
    private val store: TokenStore,
    private val settings: SettingsRepository,
    private val titles: ReleaseTitles,
    private val texts: Texts,
) {
    /** Todos los addons del usuario a la vez; si uno falla, el resto sigue. */
    suspend fun userAddons(item: CatalogItem, type: String, streamId: String): List<StreamSource> = coroutineScope {
        val bases = aioStreamBases(store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)).orEmpty())
        bases.map { base ->
            val label = addonLabel(base, bases.size)
            async {
                try {
                    streams(base, item, type, streamId, label = label, authorized = true)
                        .map { it.copy(id = "${base.hashCode()}:${it.id}") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Catalog", "Addon $label falló (${e.javaClass.simpleName})")
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    private data class CachedManifest(val loadedAt: Long, val capabilities: AddonStreamCapabilities)
    private val manifests = java.util.concurrent.ConcurrentHashMap<String, CachedManifest>()

    private suspend fun capabilities(base: String): AddonStreamCapabilities? {
        val now = System.currentTimeMillis()
        manifests[base]?.takeIf { now - it.loadedAt in 0..300_000L }?.let { return it.capabilities }
        return try {
            // Do not delay the normal IMDb lookup indefinitely when the manifest is offline.
            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                val parsed = AddonStreamCapabilities.from(readAddonManifest(torrentio, base))
                if (manifests.size >= 64) manifests.clear()
                manifests[base] = CachedManifest(System.currentTimeMillis(), parsed)
                parsed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Prefer IMDb when supported; for a TMDB-only addon, use its advertised namespace directly.
     * Exact season and episode suffixes are supplied by StreamSearch and are never guessed.
     * When a manifest is temporarily unavailable, keep the established IMDb path.
     */
    suspend fun configuredStreams(
        base: String, item: CatalogItem, type: String, imdbStreamId: String?,
        tmdbStreamId: String?, label: String,
    ): List<StreamSource> {
        val manifest = if (tmdbStreamId != null) capabilities(base) else null
        val ids = if (manifest == null) listOfNotNull(imdbStreamId)
            else listOfNotNull(imdbStreamId, tmdbStreamId).filter { manifest.accepts(type, it) }
        if (ids.isEmpty()) throw NoCompatibleCatalogId()
        for ((index, id) in ids.withIndex()) {
            val result = try {
                streams(base, item, type, id, label = label, authorized = true)
            } catch (e: HttpException) {
                if (e.code() !in setOf(400, 404) || index == ids.lastIndex) throw e
                emptyList()
            }
            if (result.isNotEmpty() || index == ids.lastIndex) return result
        }
        return emptyList()
    }

    suspend fun comet(item: CatalogItem, type: String, streamId: String): List<StreamSource> {
        // Comet resuelve él mismo con el servicio que se le diga: el activo, con su clave.
        val debrid = settings.debridService.first()
        val token = store.getSecret(TokenStore.keyNameFor(debrid.apiService))?.takeIf { it.isNotBlank() } ?: return emptyList()
        // Formato actual de Comet: idiomas/resoluciones van como objetos (si se mandan como lista, como antes, Comet
        // rechaza toda la configuración: "OBSOLETE CONFIGURATION"). Se omiten y Comet usa sus valores por defecto.
        val params = org.json.JSONObject()
            .put("cachedOnly", false)
            .put("removeTrash", true)
            .put("resultFormat", org.json.JSONArray().put("all"))
            .put("maxResultsPerResolution", 0)
            .put("maxSize", 0)
            .put("debridServices", org.json.JSONArray().put(org.json.JSONObject().put("service", debrid.cometKey).put("apiKey", token)))
            .put("enableTorrent", false)
            .put("deduplicateStreams", true)
            .put("debridStreamProxyPassword", "")
            .toString()
        val b64 = cometConfigPath(params)
        return streams("${SourceProvider.COMET.baseUrl}/$b64", item, type, streamId, label = "Comet", directLinks = false)
    }

    /** Resultados de un addon en [base]: los enlaces directos se reproducen tal cual; el resto, como torrents. */
    suspend fun streams(
        base: String,
        item: CatalogItem,
        type: String,
        streamId: String,
        label: String = texts.get(StringsR.string.data_the_stremio_addon),
        directLinks: Boolean = true,
        authorized: Boolean = false,
    ): List<StreamSource> {
        val endpoint = "$base/stream/$type/$streamId.json"
        val response = if (authorized) readCompatibleStreams(endpoint)
            else torrentio.streamsAt(endpoint).streams
        val streams = titles.withoutOtherShows(response, item)
        return streams.mapNotNull { s ->
            // Some providers mix an informational error entry with valid playable results.
            if (s.isDebridError()) return@mapNotNull null
            val url = s.url
            // Never send Debrid resolver URLs to the local torrent engine or the player.
            if (url?.contains("/resolve/", ignoreCase = true) == true) return@mapNotNull null

            if (!authorized || !directLinks) return@mapNotNull null
            runCatching { s.toAuthorizedAddonSource(item, label) }.getOrNull()
        }
    }

    private suspend fun readCompatibleStreams(endpoint: String): List<TorrentioStreamDto> {
        val body = torrentio.raw(endpoint).use { response ->
            val source = response.source()
            require(!source.request(2L * 1024 * 1024 + 1)) { "Respuesta del addon demasiado grande." }
            source.readUtf8()
        }
        val root = streamJson.parseToJsonElement(body) as? JsonObject ?: error("Respuesta de addon no válida.")
        val entries = root["streams"] as? JsonArray ?: error("El addon no devolvió una lista de fuentes.")
        // One malformed entry must not hide otherwise playable sources in the same response.
        return entries.take(500).mapNotNull { entry ->
            runCatching { streamJson.decodeFromJsonElement<TorrentioStreamDto>(entry) }.getOrNull()
        }
    }

    private val streamJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun addonLabel(base: String, count: Int): String =
        if (count <= 1) texts.get(StringsR.string.data_the_stremio_addon)
        else base.removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore('.')

    /**
     * Base64 de la configuración sin "/" ni "+" (rompen la ruta de la URL): como JSON admite espacios al final, se
     * añaden hasta que el resultado sea limpio.
     */
    private fun cometConfigPath(json: String): String {
        var padded = json
        repeat(8) {
            val b64 = android.util.Base64.encodeToString(padded.toByteArray(), android.util.Base64.NO_WRAP)
            if ('/' !in b64 && '+' !in b64) return b64
            padded += " "
        }
        return android.util.Base64.encodeToString(json.toByteArray(), android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
    }
}
