package com.shieldstream.tv.domain

import com.shieldstream.tv.model.StreamSource

/**
 * Starts the on-device torrent engine and returns an HTTP URL that Media3 can play.
 * Implementations must not use a Debrid account or upload the torrent to a remote service.
 */
interface TorrentPlaybackRepository {
    suspend fun streamUrl(source: StreamSource): String

    /** Applies only to the current embedded /stream/ endpoint. */
    suspend fun needsCacheRotation(url: String, canResume: Boolean = true): Boolean = false

    /** Player must stop reading before calling. Returns the new URL for the same file. */
    suspend fun rotateCache(url: String): String? = null

    /** Stops the embedded torrent engine after its player session has been released. */
    suspend fun stopServer()

    /** Stops only the specified completed session; must not affect a newer one. */
    fun releaseSession(url: String) = Unit

    /** Optional live telemetry for the experimental playback screen. */
    fun currentDiagnostics(): String? = null

    /** Adds a redacted player event to the bounded in-memory diagnostic log. */
    fun recordPlaybackDiagnostic(message: String) = Unit

    /** Captures native server diagnostics before the player/server is stopped. */
    suspend fun captureDiagnostics(reason: String) = Unit

    /** Returns the most recently captured diagnostic archive, if one is available. */
    suspend fun diagnosticsArchive(): ByteArray? = null
}
