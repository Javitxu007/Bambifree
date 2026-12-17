package com.stremio.mobile.server

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.Log
import com.shieldstream.tv.domain.TorrentPlaybackRepository
import com.shieldstream.tv.model.StreamSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

    private val playbackDiagnostics = ArrayDeque<String>()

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

    private fun ownsStream(url: String) =
        serverBaseUrl?.let { url.startsWith("$it/stream/") } == true

    private fun freeBytes() = StatFs(context.cacheDir.absolutePath).availableBytes

    override suspend fun needsCacheRotation(url: String, canResume: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!ownsStream(url)) return@withContext false
        val available = freeBytes()
        val act = StreamReserve.shouldAct(available, canResume)
        if (act) recordPlaybackDiagnostic("STORAGE_TRIGGER availableBytes=$available canResume=$canResume")
        act
    }

    override suspend fun rotateCache(url: String): String? = startMutex.withLock {
        withContext(Dispatchers.IO) {
            val oldBase = serverBaseUrl ?: return@withContext null
            if (!ownsStream(url)) return@withContext null
            val path = url.removePrefix(oldBase)
            stopLocked()
            if (!StreamReserve.canResume(freeBytes())) return@withContext null
            startLocked() + path
        }
    }

    override suspend fun stopServer() = startMutex.withLock {
        withContext(Dispatchers.IO) {
            if (serverBaseUrl != null) stopLocked()
        }
    }

    private fun stopLocked() {
        if (serverBaseUrl == null) return
        stopServerNative()
        serverBaseUrl = null
        clearInactiveCache()
    }

    private fun clearInactiveCache() {
        check(serverBaseUrl == null)
        recordPlaybackDiagnostic("CACHE_CLEAR_BEFORE ${readStorageSnapshot()}")
        val cleared = StreamSpace.clear(context.cacheDir)
        recordPlaybackDiagnostic("CACHE_CLEAR success=$cleared ${readStorageSnapshot()}")
    }

    override fun recordPlaybackDiagnostic(message: String) {
        val safeMessage = message
            .replace(Regex("(?i)(https?://[^\\s?]+)\\?[^\\s]+")) { "${it.groupValues[1]}?<redacted>" }
            .replace(Regex("(?i)magnet:\\?[^\\s]+"), "magnet:?<redacted>")
        synchronized(playbackDiagnostics) {
            playbackDiagnostics.addLast("${System.currentTimeMillis()} $safeMessage")
            while (playbackDiagnostics.size > MAX_PLAYER_LOG_LINES) playbackDiagnostics.removeFirst()
        }
    }

    override suspend fun captureDiagnostics(reason: String): Unit = startMutex.withLock {
        withContext(Dispatchers.IO) {
            val directory = context.filesDir.resolve("diagnostics")
            check(directory.exists() || directory.mkdirs()) { "Could not create diagnostics directory." }
            val archive = directory.resolve("latest-diagnostics.zip")
            val playerLog = synchronized(playbackDiagnostics) { playbackDiagnostics.toList() }
            val baseUrl = serverBaseUrl
            val memoryInfo = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memoryInfo)
            val runtime = Runtime.getRuntime()
            val storageSnapshot = readStorageSnapshot()
            ZipOutputStream(BufferedOutputStream(archive.outputStream())).use { zip ->
                zip.writeTextEntry(
                    "capture.txt",
                    buildString {
                        appendLine("Bambi playback diagnostics")
                        appendLine("capturedAtEpochMs=${System.currentTimeMillis()}")
                        appendLine("reason=$reason")
                        appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
                        appendLine("sdk=${Build.VERSION.SDK_INT}")
                        appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}")
                        appendLine("deviceTotalMemoryBytes=${memoryInfo.totalMem}")
                        appendLine("deviceAvailableMemoryBytes=${memoryInfo.availMem}")
                        appendLine("deviceMemoryThresholdBytes=${memoryInfo.threshold}")
                        appendLine("deviceLowMemory=${memoryInfo.lowMemory}")
                        appendLine("appJavaHeapUsedBytes=${runtime.totalMemory() - runtime.freeMemory()}")
                        appendLine("appJavaHeapAllocatedBytes=${runtime.totalMemory()}")
                        appendLine("appJavaHeapMaxBytes=${runtime.maxMemory()}")
                        appendLine("nativeServerRunning=${baseUrl != null}")
                        appendLine(storageSnapshot)
                    },
                )
                zip.writeTextEntry("playback-events.log", playerLog.joinToString("\n"))
                if (baseUrl != null) {
                    val endpoints = listOf(
                        "memory.json" to "/diagnostics/memory",
                        "streams.json" to "/diagnostics/streams",
                        "current-log.json" to "/diagnostics/logs/current?format=json&lines=500",
                        "stream-server-export.zip" to "/diagnostics/export",
                    )
                    endpoints.forEach { (name, path) ->
                        try {
                            val bytes = fetchDiagnostic("$baseUrl$path")
                            if (bytes != null) zip.writeBytesEntry(name, bytes)
                            else zip.writeTextEntry("$name.unavailable.txt", "Endpoint returned no data.")
                        } catch (error: Exception) {
                            zip.writeTextEntry("$name.error.txt", "${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                } else {
                    zip.writeTextEntry(
                        "native-server-unavailable.txt",
                        "The embedded torrent server was not running when the diagnostic capture started.",
                    )
                }
            }

            Log.i(TAG, "Saved playback diagnostics archive (${archive.length()} bytes)")
            Unit
        }
    }

    override suspend fun diagnosticsArchive(): ByteArray? = withContext(Dispatchers.IO) {
        context.filesDir.resolve("diagnostics/latest-diagnostics.zip")
            .takeIf { it.isFile && it.length() in 1L..MAX_DIAGNOSTIC_ARCHIVE_BYTES }
            ?.readBytes()
    }

    private fun fetchDiagnostic(url: String): ByteArray? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000
        connection.readTimeout = 8_000
        return try {
            if (connection.responseCode !in 200..299) return null
            if (connection.contentLength > MAX_DIAGNOSTIC_RESPONSE_BYTES) {
                throw IOException("Diagnostic response exceeded the size limit.")
            }
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_DIAGNOSTIC_RESPONSE_BYTES) {
                        throw IOException("Diagnostic response exceeded the size limit.")
                    }
                    output.write(buffer, 0, count)
                }
            }
            output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun ZipOutputStream.writeTextEntry(name: String, value: String) {
        writeBytesEntry(name, value.toByteArray(Charsets.UTF_8))
    }

    private fun ZipOutputStream.writeBytesEntry(name: String, value: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(value)
        closeEntry()
    }

    // StatFs measures the entire volume that contains the app cache, including
    // space consumed by files that the server's own cache counters may omit.
    private fun readStorageSnapshot(): String = runCatching {
        val stats = StatFs(context.cacheDir.absolutePath)
        "cacheVolumeAvailableBytes=${stats.availableBytes} cacheVolumeTotalBytes=${stats.totalBytes}"
    }.getOrElse { "cacheVolumeStorageUnavailable=${it.javaClass.simpleName}" }

    private suspend fun ensureServer(): String = startMutex.withLock {
        withContext(Dispatchers.IO) {
            serverBaseUrl?.takeIf { isReachable(it) } ?: run {
                if (serverBaseUrl != null) stopLocked() else clearInactiveCache()
                startLocked()
            }
        }
    }

    private fun startLocked(): String {
        check(!StreamReserve.low(freeBytes())) { context.getString(com.shieldstream.tv.strings.R.string.stream_reserve_low) }
        // Load lazily so a missing ABI/native library is reported as a playback error,
        // rather than as an uncaught class-initialization failure.
        ensureNativeLibraryLoaded()

        val configDir = context.filesDir.resolve("stream-server").absolutePath
        val cacheDir = context.cacheDir.resolve("stream-server").absolutePath
        Log.i(TAG, "Starting torrent server; SDK=${Build.VERSION.SDK_INT}, ABIs=${Build.SUPPORTED_ABIS.joinToString()}")
        recordPlaybackDiagnostic("SERVER_START_BEFORE ${readStorageSnapshot()}")
        val baseUrl = try {
            startServerNative(context.applicationContext, configDir, cacheDir, 0)
        } catch (error: LinkageError) {
            throw IllegalStateException("La biblioteca torrent está cargada, pero falla la llamada JNI de inicio.", error)
        } ?: error("El motor torrent nativo no ha devuelto una dirección de servidor.")
        Log.i(TAG, "Native torrent server returned $baseUrl")

        serverBaseUrl = baseUrl.trimEnd('/')
        check(isReachable(baseUrl)) {
            "El motor torrent se inició en $baseUrl, pero /heartbeat no responde."
        }
        Log.i(TAG, "Embedded torrent server heartbeat OK")
        recordPlaybackDiagnostic("SERVER_START_AFTER ${readStorageSnapshot()}")
        return serverBaseUrl!!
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
        const val MAX_PLAYER_LOG_LINES = 300
        const val MAX_DIAGNOSTIC_RESPONSE_BYTES = 8 * 1024 * 1024
        const val MAX_DIAGNOSTIC_ARCHIVE_BYTES = 16L * 1024 * 1024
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
