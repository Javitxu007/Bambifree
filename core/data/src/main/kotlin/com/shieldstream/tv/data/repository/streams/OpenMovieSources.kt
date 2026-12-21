package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.RamTestSources
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.model.Quality

/** Small known-title allowlist, not a general-purpose indexer. Official open movies. */
internal object OpenMovieSources {
    fun forImdb(imdb: String?): List<StreamSource> {
        fun direct(id: String, url: String, title: String): StreamSource =
            AuthorizedTorrentSources.makeLink(url).copy(id = id, infoHash = id,
                title = title, provider = RamTestSources.OPEN_PROVIDER,
                languages = listOf("EN"), authorizedAddon = true)
        return when (imdb) {
            "tt2285752" -> listOf(
                RamTestSources.make(RamTestSources.TEARS).copy(
                    title = "Tears of Steel · P2P · versión original", provider = RamTestSources.OPEN_PROVIDER,
                    infoHash = "open-tears-p2p", languages = listOf("EN")),
                direct("open-tears-http", "https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov", "Tears of Steel · HTTPS · 720p · versión original"),
            )
            "tt1727587" -> listOf(RamTestSources.make(RamTestSources.SINTEL).copy(
                title = "Sintel · P2P · versión original", provider = RamTestSources.OPEN_PROVIDER,
                infoHash = "open-sintel-p2p", languages = listOf("EN")))
            "tt1254207" -> listOf(direct("open-bbb-http", "https://uploads.video-commander.com/sample/BigBuckBunny.mp4",
                "Big Buck Bunny · HTTPS · versión original"))
            // The author's watch/download page explicitly links these Internet Archive MP4s.
            // https://www.sitasingstheblues.com/watch.html (soundtrack has separate rights;
            // use only the authorized complete movie, not extracted songs).
            "tt1172203" -> listOf(
                Triple("480p", "480p_2150kbps", Quality.SD),
                Triple("720p", "720p", Quality.HD_720),
                Triple("1080p", "1080p", Quality.FHD_1080),
            ).map { (label, file, quality) ->
                direct("open-sita-$label", "https://www.archive.org/download/Sita_Sings_the_Blues/Sita_Sings_the_Blues_$file.mp4",
                    "Sita Sings the Blues · HTTPS · $label · versión original").copy(
                    provider = "Nina Paley · descarga autorizada", quality = quality)
            }
            else -> emptyList()
        }
    }
}
