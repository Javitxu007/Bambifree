package com.stremio.mobile.server

import android.content.Context
import android.net.Uri
import android.os.Build
import com.shieldstream.tv.domain.TorrentPlaybackRepository
import com.shieldstream.tv.model.StreamSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Embedded Stremio-compatible stream-server controller.
 *
 * The native server runs inside this app process. Torrent metadata and pieces are fetched
 * directly by the device; no Debrid credentials or remote resolving service are involved.
 */
@Singleton
class JniStreamingServerController @Inject constructor(
    @ApplicationContext private val context: Context,
) : TorrentPlaybackRepository {

    private val startMutex = Mutex()

    @Volatile
    private var serverBaseUrl: String? = null

    override suspend fun streamUrl(source: StreamSource): String {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            "La reproducción torrent requiere Android 7.0 o posterior."
        }
        check(source.infoHash.matches(INFO_HASH)) {
            "La fuente no contiene un infoHash BitTorrent válido."
        }

        val baseUrl = ensureServer()
        val fileIndex = source.fileIdx ?: -1
        val query = buildList {
            Uri.parse(source.magnet).getQueryParameters("tr")
                .filter(String::isNotBlank)
                .forEach { add("tr=${encode(it)}") }

            val fileName = source.fileName
            if (source.fileIdx == null && !fileName.isNullOrBlank()) {
                add("f=${encode(fileName)}")
            }
        }.joinToString("&")

        return buildString {
            append(baseUrl)
            append("/stream/")
            append(source.infoHash.lowercase())
            append("/")
            append(fileIndex)
            if (query.isNotEmpty()) {
                append("?")
                append(query)
            }
        }
    }

    private suspend fun ensureServer(): String = startMutex.withLock {
        serverBaseUrl?.takeIf { isReachable(it) }?.let { return it }

        withContext(Dispatchers.IO) {
            val configDir = context.getDir("stream-server", Context.MODE_PRIVATE).absolutePath
            val cacheDir = context.cacheDir.resolve("stream-server").absolutePath
            val baseUrl = startServerNative(context.applicationContext, configDir, cacheDir, SERVER_PORT)
                ?: error("No se pudo iniciar el motor torrent local.")

            check(isReachable(baseUrl)) {
                "El motor torrent se inició, pero el servidor local no responde."
            }
            serverBaseUrl = baseUrl.trimEnd('/')
            serverBaseUrl!!
        }
    }

    private fun isReachable(baseUrl: String): Boolean = runCatching {
        val connection = URL("${baseUrl.trimEnd('/')}/heartbeat").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 1_500
        connection.readTimeout = 1_500
        try {
            connection.responseCode in 200..499
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private companion object {
        const val SERVER_PORT = 11470
        val INFO_HASH = Regex("(?i)^[a-f0-9]{40}$")

        init {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                System.loadLibrary("stream_server")
            }
        }

        @JvmStatic
        private external fun startServerNative(
            context: Context,
            configDir: String,
            cacheDir: String,
            port: Int,
        ): String?
    }
}
