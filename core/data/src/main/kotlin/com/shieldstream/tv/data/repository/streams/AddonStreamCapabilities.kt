package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.network.api.TorrentioApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One interpretation of the Stremio manifest for both installation and playback discovery. */
internal class AddonStreamCapabilities private constructor(private val resources: List<Resource>) {
    private data class Resource(val types: Set<String>, val prefixes: List<String>) {
        fun accepts(id: String): Boolean = when {
            id.startsWith("tt") -> prefixes.isEmpty() || prefixes.any { id.startsWith(it) }
            id.startsWith("tmdb:") -> prefixes.any { isTmdbPrefix(it) && id.startsWith(it) }
            else -> false
        }

        fun supportsCatalog(): Boolean = prefixes.isEmpty() || prefixes.any {
            "tt".startsWith(it) || it.startsWith("tt") || isTmdbPrefix(it)
        }
    }

    fun catalogTypes(): Set<String> = resources.filter { it.supportsCatalog() }
        .flatMap { it.types }.filter { it == "movie" || it == "series" }.toSet()

    fun accepts(type: String, id: String): Boolean = resources.any { type in it.types && it.accepts(id) }

    companion object {
        private fun isTmdbPrefix(prefix: String): Boolean = prefix == "tmdb" || prefix.startsWith("tmdb:")

        fun from(manifest: JsonObject): AddonStreamCapabilities {
            fun strings(value: JsonElement?): List<String> =
                (value as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
                    .filter { it.isNotBlank() }
            val types = strings(manifest["types"])
            val prefixes = strings(manifest["idPrefixes"])
            val resources = (manifest["resources"] as? JsonArray).orEmpty().mapNotNull { entry ->
                val obj = entry as? JsonObject
                val name = if (obj == null) (entry as? JsonPrimitive)?.contentOrNull
                    else (obj["name"] as? JsonPrimitive)?.contentOrNull
                if (name != "stream") return@mapNotNull null
                val resourceTypes = if (obj?.containsKey("types") == true) strings(obj["types"]) else types
                val resourcePrefixes = if (obj?.containsKey("idPrefixes") == true) strings(obj["idPrefixes"]) else prefixes
                Resource(resourceTypes.toSet(), resourcePrefixes)
            }
            return AddonStreamCapabilities(resources)
        }
    }
}

internal suspend fun readAddonManifest(api: TorrentioApi, base: String): JsonObject {
    val body = api.raw("$base/manifest.json").use { response ->
        val source = response.source()
        require(!source.request(256L * 1024 + 1)) { "Manifest demasiado grande." }
        source.readUtf8()
    }
    return Json.parseToJsonElement(body) as? JsonObject ?: error("Manifest no válido.")
}
