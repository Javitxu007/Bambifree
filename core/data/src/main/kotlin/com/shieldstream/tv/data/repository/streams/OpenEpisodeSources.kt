package com.shieldstream.tv.data.repository.streams

import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.Episode
import com.shieldstream.tv.model.StreamSource

/**
 * Independently released, non-commercial Creative Commons series.
 * The creators released all six episodes through VODO/BitTorrent:
 * https://www.bittorrent.com/blog/2011/12/13/pioneer-one-finale-is-here/
 * Original releases and MP4 derivatives:
 * https://archive.org/details/pioneer.one.season1.720p.x264-vodo
 * Only exact episode identifiers are accepted; never substitute a sample or another episode.
 */
internal object OpenEpisodeSources {
    const val PIONEER_ONE = "tt1748166"
    // The pilot's original VODO infohash is documented in 27C3's public presentation:
    // https://fahrplan.events.ccc.de/congress/2010/Fahrplan/attachments/1765_27c3-lying-to-the-neighbours.pdf#page=6
    const val PILOT_HASH = "07a9de9750158471c3302e4e95edb1107f980fa6"
    private const val PROVIDER = "VODO · Creative Commons"

    private val pioneerMp4 = listOf(
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E01.REDUX.720p.x264-VODO/Pioneer.One.S01E01.REDUX.720p.x264-VODO.mp4",
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E02.720p.x264-VODO/Pioneer.One.S01E02.720p.x264-VODO.mp4",
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E03.720p.x264-VODO/Pioneer.One.S01E03.720p.x264-VODO.mp4",
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E04.720p.x264-VODO/Pioneer.One.S01E04.720p.x264-VODO.mp4",
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E05.720p.x264-VODO/Pioneer.One.S01E05.720p.x264-VODO.mp4",
        "https://archive.org/download/pioneer.one.season1.720p.x264-vodo/Pioneer.One.S01E06.720p.x264-VODO/Pioneer.One.S01E06.720p.x264-VODO.mp4",
    )

    fun verifiedHash(imdb: String?, episode: Episode?): String? =
        PILOT_HASH.takeIf { imdb == PIONEER_ONE && episode?.season == 1 && episode.number == 1 }

    fun forEpisode(imdb: String?, episode: Episode?): List<StreamSource> {
        if (imdb != PIONEER_ONE || episode == null || episode.season != 1) return emptyList()
        val url = pioneerMp4.getOrNull(episode.number - 1) ?: return emptyList()
        val key = "open-pioneer-s1e${episode.number}"
        val direct = AuthorizedTorrentSources.makeLink(url).copy(
            id = "$key-http", infoHash = "$key-http",
            title = "Pioneer One · T1:E${episode.number} · HTTPS · versión original",
            provider = PROVIDER, languages = listOf("EN"), authorizedAddon = true,
            season = episode.season, episode = episode.number,
        )
        // Only the specifically documented pilot torrent is included; other episode
        // magnets are not inferred from the archive's unordered list of hashes.
        val hash = verifiedHash(imdb, episode) ?: return listOf(direct)
        val p2p = AuthorizedTorrentSources.makeLink("magnet:?xt=urn:btih:$hash").copy(
            id = "$key-p2p", infoHash = hash,
            title = "Pioneer One · T1:E1 · P2P · versión original",
            provider = PROVIDER, languages = listOf("EN"), authorizedAddon = true,
            season = episode.season, episode = episode.number,
        )
        return listOf(direct, p2p)
    }
}
