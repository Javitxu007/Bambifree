package com.shieldstream.tv.domain

import com.shieldstream.tv.model.StreamSource

/**
 * Starts the on-device torrent engine and returns an HTTP URL that Media3 can play.
 * Implementations must not use a Debrid account or upload the torrent to a remote service.
 */
interface TorrentPlaybackRepository {
    suspend fun streamUrl(source: StreamSource): String

    /** Stops the embedded torrent engine after its player session has been released. */
    suspend fun stopServer()
}
