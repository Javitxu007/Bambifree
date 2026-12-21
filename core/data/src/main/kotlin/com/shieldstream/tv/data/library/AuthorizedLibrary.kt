package com.shieldstream.tv.data.library

import android.content.Context
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.Episode
import com.shieldstream.tv.model.MediaType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.StreamSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.util.UUID

/** User-managed library; private to this installation. No external catalog discovery. */
@Serializable
data class AuthorizedLibraryEntry(val id: String, val title: String, val label: String, val link: String,
    val catalogRef: String? = null,
    val fileIdx: Int? = null,
) {
    fun playbackSource(): StreamSource = AuthorizedTorrentSources.makeLink(link).copy(id = id, title = label, fileIdx = fileIdx, authorizedAddon = fileIdx != null)
}

@Serializable
data class AuthorizedLibrarySummary(val id: String, val title: String, val label: String, val kind: String,
    val catalogRef: String? = null,
    val fileIdx: Int? = null,
)

@Serializable
data class LibraryChange(
    val title: String = "",
    val label: String = "",
    val link: String = "",
    val removeId: String? = null,
    val authorized: Boolean = false,
    val catalogRef: String? = null,
    val fileIdx: Int? = null,
)

@Singleton
class AuthorizedLibrary @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("bichu_authorized_library", Context.MODE_PRIVATE)

    fun entries(): List<AuthorizedLibraryEntry> = synchronized(lock) { read() }

    fun summaries(): List<AuthorizedLibrarySummary> = entries().map {
        AuthorizedLibrarySummary(it.id, it.title, it.label, if (AuthorizedTorrentSources.validMagnet(it.link)) "P2P" else "HTTP", it.catalogRef, it.fileIdx)
    }

    /** Exact title/episode association, never a search by release name. */
    fun catalogSources(item: CatalogItem, episode: Episode?, imdbId: String?): List<StreamSource> {
        val suffix = if (item.type == MediaType.TV) {
            val ep = episode ?: return emptyList()
            ":${ep.season}:${ep.number}"
        } else ""
        val refs = setOfNotNull(
            imdbId?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) }?.let { it + suffix },
            item.id.toIntOrNull()?.takeIf { it > 0 }?.let { "tmdb:$it$suffix" },
        )
        return entries().filter { it.catalogRef != null && it.catalogRef in refs }.map { entry ->
            entry.playbackSource().copy(
                title = "${entry.title} · ${entry.label}",
                provider = "Mi biblioteca",
                infoHash = AuthorizedTorrentSources.hexInfoHash(entry.link) ?: entry.id,
                fileIdx = entry.fileIdx,
                authorizedAddon = true,
                season = episode?.season,
                episode = episode?.number,
            )
        }
    }

    fun apply(change: LibraryChange): List<AuthorizedLibrarySummary> = synchronized(lock) {
        val records = read().toMutableList()
        if (change.removeId != null) {
            require(records.removeAll { it.id == change.removeId }) { "La fuente ya no existe." }
        } else {
            require(change.authorized) { "Confirma que tienes permiso para reproducir el contenido." }
            val title = change.title.trim()
            val label = change.label.trim()
            val link = change.link.trim()
            require(title.isNotEmpty() && title.length <= 160 && title.none { it.isISOControl() }) { "Título no válido." }
            require(label.isNotEmpty() && label.length <= 100 && label.none { it.isISOControl() }) { "Nombre de fuente no válido." }
            require(AuthorizedTorrentSources.validMagnet(link) || AuthorizedTorrentSources.validDirectUrl(link)) { "Magnet v1 o URL HTTP/HTTPS no válida." }
            val catalogRef = change.catalogRef?.trim()?.takeIf { it.isNotEmpty() }
            require(catalogRef == null || CATALOG_REF.matches(catalogRef)) { "Identificador de catálogo no válido." }
            require(change.fileIdx == null || (change.fileIdx in 0..4095 && AuthorizedTorrentSources.validMagnet(link))) { "El índice de archivo solo se admite para magnet (0–4095)." }
            require(records.size < 100) { "Límite de 100 fuentes." }
            require(records.none { it.title.equals(title, true) && it.link == link && it.catalogRef == catalogRef && it.fileIdx == change.fileIdx }) { "Esta fuente ya está guardada." }
            val canonicalTitle = records.firstOrNull { it.title.equals(title, true) }?.title ?: title
            records.add(AuthorizedLibraryEntry(UUID.randomUUID().toString(), canonicalTitle, label, link, catalogRef, change.fileIdx))
        }
        check(prefs.edit().putString("entries", Json.encodeToString(records)).commit()) { "No se pudo guardar la biblioteca." }
        summaries()
    }

    private fun read(): List<AuthorizedLibraryEntry> = prefs.getString("entries", null)?.let {
        Json.decodeFromString<List<AuthorizedLibraryEntry>>(it)
    } ?: emptyList()

    private companion object {
        val lock = Any()
        val CATALOG_REF = Regex("(?:tt[0-9]{5,12}|tmdb:[1-9][0-9]{0,9})(?::(?:0|[1-9][0-9]{0,3}):[1-9][0-9]{0,3})?")
    }
}
