package com.stremio.mobile.server

import android.content.Context
import android.os.Build
import android.util.Log
import com.shieldstream.tv.domain.TorrentPlaybackRepository
import com.shieldstream.tv.model.StreamSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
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
            extractTrackers(source.magnet)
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

    override suspend fun stopServer() = startMutex.withLock {
        withContext(Dispatchers.IO) {
            if (serverBaseUrl != null) {
                Log.i(TAG, "Stopping embedded torrent server after playback")
                runCatching { stopServerNative() }
                    .onFailure { Log.w(TAG, "Could not stop embedded torrent server cleanly", it) }
                serverBaseUrl = null
            }
        }
    }

    private suspend fun ensureServer(): String = startMutex.withLock {
        serverBaseUrl?.takeIf { isReachable(it) }?.let { return it }

        withContext(Dispatchers.IO) {
            // Load lazily so a missing ABI/native library is reported as a playback error,
            // rather than as an uncaught class-initialization failure.
            ensureNativeLibraryLoaded()

            val configDir = context.filesDir.resolve("stream-server").absolutePath
            val cacheDir = context.cacheDir.resolve("stream-server").absolutePath
            Log.i(TAG, "Starting torrent server; SDK=${Build.VERSION.SDK_INT}, ABIs=${Build.SUPPORTED_ABIS.joinToString()}")
            val baseUrl = try {
                startServerNative(context.applicationContext, configDir, cacheDir, 0)
            } catch (error: LinkageError) {
                throw IllegalStateException("La biblioteca torrent está cargada, pero falla la llamada JNI de inicio.", error)
            } ?: error("El motor torrent nativo no ha devuelto una dirección de servidor.")
            Log.i(TAG, "Native torrent server returned $baseUrl")

            check(isReachable(baseUrl)) {
                "El motor torrent se inició en $baseUrl, pero /heartbeat no responde."
            }
            Log.i(TAG, "Embedded torrent server heartbeat OK")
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

    /**
     * A magnet: URI is opaque on Android, so Uri.getQueryParameters() throws
     * "This isn't a hierarchical URI". Read its query component without Android Uri.
     */
    private fun extractTrackers(magnet: String): List<String> {
        val query = magnet.substringAfter('?', missingDelimiterValue = "")
            .substringBefore('#')
        if (query.isBlank()) return emptyList()

        return query.split('&').mapNotNull { parameter ->
            val key = parameter.substringBefore('=')
            if (URLDecoder.decode(key, Charsets.UTF_8.name()) != "tr") {
                null
            } else {
                parameter.substringAfter('=', missingDelimiterValue = "")
                    .takeIf(String::isNotBlank)
                    ?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) }
            }
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun ensureNativeLibraryLoaded() {
        if (nativeLibraryLoaded) return
        synchronized(NATIVE_LOCK) {
            if (nativeLibraryLoaded) return
            try {
                System.loadLibrary("stream_server")
                nativeLibraryLoaded = true
                Log.i(TAG, "Loaded libstream_server.so")
            } catch (error: UnsatisfiedLinkError) {
                throw IllegalStateException(
                    "No se puede cargar libstream_server.so para la arquitectura ${Build.SUPPORTED_ABIS.joinToString()}. Causa del sistema: ${error.message ?: "sin detalle"}.",
                    error,
                )
            }
        }
    }

    private companion object {
        const val TAG = "BambiTorrent"
        val INFO_HASH = Regex("(?i)^[a-f0-9]{40}$")
        val NATIVE_LOCK = Any()
        @Volatile var nativeLibraryLoaded = false

        @JvmStatic
        private external fun stopServerNative()

        @JvmStatic
        private external fun startServerNative(
            context: Context,
            configDir: String,
            cacheDir: String,
            port: Int,
        ): String?
    }
}
