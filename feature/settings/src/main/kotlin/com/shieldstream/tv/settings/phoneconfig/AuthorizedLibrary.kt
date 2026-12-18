package com.shieldstream.tv.settings.phoneconfig

import android.content.Context
import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.StreamSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.util.UUID

/** User-managed library; private to this installation. No external catalog discovery. */
@Serializable
data class AuthorizedLibraryEntry(val id: String, val title: String, val label: String, val link: String) {
    fun playbackSource(): StreamSource = AuthorizedTorrentSources.makeLink(link).copy(id = id, title = label)
}

@Serializable
data class AuthorizedLibrarySummary(val id: String, val title: String, val label: String, val kind: String)

@Serializable
data class LibraryChange(
    val title: String = "",
    val label: String = "",
    val link: String = "",
    val removeId: String? = null,
    val authorized: Boolean = false,
)

class AuthorizedLibrary(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("bichu_authorized_library", Context.MODE_PRIVATE)

    fun entries(): List<AuthorizedLibraryEntry> = synchronized(lock) { read() }

    fun summaries(): List<AuthorizedLibrarySummary> = entries().map {
        AuthorizedLibrarySummary(it.id, it.title, it.label, if (AuthorizedTorrentSources.validMagnet(it.link)) "P2P" else "HTTP")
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
            require(records.size < 100) { "Límite de 100 fuentes." }
            require(records.none { it.title.equals(title, true) && it.link == link }) { "Esta fuente ya está guardada." }
            val canonicalTitle = records.firstOrNull { it.title.equals(title, true) }?.title ?: title
            records.add(AuthorizedLibraryEntry(UUID.randomUUID().toString(), canonicalTitle, label, link))
        }
        check(prefs.edit().putString("entries", Json.encodeToString(records)).commit()) { "No se pudo guardar la biblioteca." }
        summaries()
    }

    private fun read(): List<AuthorizedLibraryEntry> = prefs.getString("entries", null)?.let {
        Json.decodeFromString<List<AuthorizedLibraryEntry>>(it)
    } ?: emptyList()

    private companion object { val lock = Any() }
}
