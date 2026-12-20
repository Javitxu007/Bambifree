package com.shieldstream.tv.data.torrent

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import com.shieldstream.tv.domain.TorrentPlaybackRepository
import com.shieldstream.tv.data.repository.streams.VerifiedOpenHashes
import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.model.RamTestSources
import com.shieldstream.tv.model.StreamSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One RAM-only child process for each selected, authorized playback session. */
@Singleton
class RamTestPlaybackRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) : TorrentPlaybackRepository {
    private class Session(val process: Process, val metadata: File, val initial: Long, val sourceLabel: String) {
        val ready = CompletableDeferred<String>()
        @Volatile var url: String? = null
        @Volatile var dhtStatus = ""
        @Volatile var connectStatus = ""
        @Volatile var transferStatus = ""
        @Volatile var phase = "Buscando conexiones P2P"
        @Volatile var metrics = "Buscando conexiones P2P..."
    }
    private val lock = Any()
    @Volatile private var active: Session? = null
    private val events = ArrayDeque<String>()
    private fun freeMiB() = StatFs(context.cacheDir.absolutePath).availableBytes / (1024L * 1024)

    override suspend fun streamUrl(source: StreamSource): String {
        val asset = RamTestSources.asset(source)
        val magnet = AuthorizedTorrentSources.isMagnet(source)
        require(asset != null || AuthorizedTorrentSources.isImported(source) || magnet) { "Selecciona contenido autorizado desde Ajustes." }
        check(Build.VERSION.SDK_INT >= 24) { "Android 7 o posterior requerido." }
        var started: Session? = null
        try {
            return withContext(Dispatchers.IO) {
                val session = synchronized(lock) {
                    active?.let(::closeLocked)
                    val root = File(context.cacheDir, "ram-test").apply { mkdirs() }
                    val work = File.createTempFile("session-", ".dir", root).apply { check(delete() && mkdir()) }
                    val meta = File(work, asset ?: if (magnet) "input.magnet" else "imported.torrent")
                    try {
                        if (asset != null) {
                            context.assets.open(asset).use { input -> meta.outputStream().use { input.copyTo(it) } }
                        } else if (magnet) {
                            meta.writeText(source.magnet)
                            val hash = AuthorizedTorrentSources.hexInfoHash(source.magnet)
                            if (source.id.startsWith("open:") && hash != null) {
                                val verifiedAsset = when (hash) {
                                    VerifiedOpenHashes.byImdb["tt2285752"] -> "tears.torrent"
                                    VerifiedOpenHashes.byImdb["tt1727587"] -> "sintel.torrent"
                                    else -> null
                                }
                                verifiedAsset?.let { name ->
                                    context.assets.open(name).use { input -> File(work, "verified.torrent").outputStream().use { input.copyTo(it) } }
                                }
                            }
                        } else {
                            val uri = Uri.parse(requireNotNull(source.localTorrentUri))
                            check(uri.scheme == "content") { "Documento no válido" }
                            val input = context.contentResolver.openInputStream(uri)
                                ?: throw IOException("No se puede abrir el documento")
                            input.use { stream ->
                                meta.outputStream().use { output ->
                                    val buffer = ByteArray(8192)
                                    var total = 0
                                    while (true) {
                                        val count = stream.read(buffer)
                                        if (count < 0) break
                                        if (count == 0) continue
                                        if (total == 0 && buffer[0] != 'd'.code.toByte()) {
                                            throw IOException("El documento no es un .torrent válido")
                                        }
                                        total += count
                                        if (total > 4 * 1024 * 1024) throw IOException("Metadatos .torrent demasiado grandes")
                                        output.write(buffer, 0, count)
                                    }
                                    if (total == 0) throw IOException("Documento vacío")
                                }
                            }
                        }
                        // Only the public open fixtures/catalog share a bounded bootstrap cache.
                        if ((source.id.startsWith("open:") && source.authorizedAddon && magnet) ||
                            asset == "tears.torrent" || asset == "sintel.torrent") {
                            File(work, "open-dht").createNewFile()
                        }
                        val mode = when {
                            magnet -> "magnet"
                            asset == "stress.torrent" -> "stress"
                            else -> "remote"
                        }
                        if (mode == "stress") {
                            for (name in listOf("stress-init.mp4", "stress-fragment.mp4", "stress-layout.txt")) {
                                context.assets.open(name).use { input -> File(work, name).outputStream().use { input.copyTo(it) } }
                            }
                        }
                        val executable = File(context.applicationInfo.nativeLibraryDir, "libbambi_ram_lab.so")
                        check(executable.canExecute()) { "Motor RAM ARMv7 no disponible" }
                        val command = mutableListOf(executable.absolutePath, meta.absolutePath, work.absolutePath, mode)
                        if (source.authorizedAddon && magnet) command.add((source.fileIdx ?: -1).toString())
                        val process = ProcessBuilder(command).directory(work).redirectErrorStream(true).start()
                        val publicSource = source.id.startsWith("open:")
                        val label = if (publicSource) {
                            val hash = AuthorizedTorrentSources.hexInfoHash(source.magnet)?.take(12) ?: "?"
                            "${source.provider} · $hash · archivo ${source.fileIdx ?: "auto"}"
                        } else ""
                        Session(process, meta, freeMiB(), label).also {
                            started = it
                            active = it
                        }
                    } catch (e: Throwable) {
                        work.deleteRecursively()
                        throw e
                    }
                }
                recordPlaybackDiagnostic("RAM_START " + session.sourceLabel.ifBlank { "authorized" })
                readOutput(session)
                val url = withTimeoutOrNull(if (magnet) 170_000L else 110_000L) { session.ready.await() }
                    ?: throw IOException("Tiempo agotado esperando datos P2P. Prueba otra fuente.")
                check(active === session) { "La sesión ya se ha cerrado" }
                url
            }
        } catch (e: Throwable) {
            synchronized(lock) { started?.let(::closeLocked) }
            if (e !is kotlinx.coroutines.CancellationException) {
                recordPlaybackDiagnostic("RAM_START_FAILURE " + (e.message ?: e.javaClass.simpleName))
                runCatching { captureDiagnostics("RAM start failed") }
            }
            throw e
        }
    }

    private fun readOutput(session: Session) {
        thread(name = "bichu-ram-output", isDaemon = true) {
            try {
                session.process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        when {
                            line.startsWith("READY http://127.0.0.1:") -> {
                                val url = line.removePrefix("READY ")
                                if (READY_URL.matches(url)) {
                                    session.url = url
                                    session.phase = "Reproducción preparada"
                                    recordPlaybackDiagnostic("RAM_READY")
                                    session.ready.complete(url)
                                }
                            }
                            line.startsWith("METRICS ") -> {
                                val v = line.split(' ').drop(1).mapNotNull { it.substringAfter('=').toLongOrNull() }
                                if (v.size == 4) {
                                    session.metrics = (if (session.url == null) "${session.phase}\n" else "") +
                                        "Caché RAM: ${v[0] shr 20} MiB | Pico: ${v[1] shr 20} MiB | Heap: ${v[2] shr 20} MiB | Peers: ${v[3]}"
                                }
                            }
                            line.startsWith("TRANSFER ") -> {
                                val rate = line.substringAfter("rate=").toLongOrNull()
                                if (rate != null && rate >= 0) session.transferStatus = "Recepción P2P: ${rate / 1024} KiB/s"
                            }
                            line.startsWith("PREFILL ") -> recordPlaybackDiagnostic(line)
                            line.startsWith("FAIL ") -> {
                                val message = when {
                                    line.contains("no metadata") -> "No se recibieron metadatos del magnet en 60 segundos"
                                    line.contains("no remote data") -> "Sin datos P2P en 100 segundos"
                                    line.contains("unsupported metadata") -> "Metadatos torrent incompatibles"
                                    line.contains("no compatible video") -> "No se encontró un vídeo compatible"
                                    line.contains("file selection") -> "Esta fuente no identifica un archivo de vídeo inequívoco; prueba otra."
                                    line.contains("memory safety") -> "Motor detenido por protección de memoria"
                                    else -> "Motor RAM: error de inicialización"
                                }
                                recordPlaybackDiagnostic("RAM_FAIL ${line.take(160)} | ${session.metrics}")
                                session.metrics = message
                                session.ready.completeExceptionally(IOException(message))
                            }
                            line == "WAIT_METADATA" -> {
                                session.phase = "Buscando metadatos del magnet"
                                session.metrics = session.phase
                                recordPlaybackDiagnostic(line)
                            }
                            line.startsWith("DISCOVERY ") -> {
                                val v = line.split(' ').drop(1).mapNotNull { it.substringAfter('=').toLongOrNull() }
                                if (v.size == 6) {
                                    session.metrics = "Metadatos: ${v[0]} s | Pares: ${v[1]} | Pendientes: ${v[2]} | Conectando: ${v[3]}"
                                    recordPlaybackDiagnostic(line)
                                }
                            }
                            line.startsWith("CONNECT_CONFIG ") -> recordPlaybackDiagnostic(line)
                            line.startsWith("CONNECT_STATS ") -> {
                                val v = line.split(' ').drop(1).mapNotNull { it.substringAfter('=').toLongOrNull() }
                                if (v.size == 6) {
                                    session.connectStatus = "Candidatos: ${v[0]} | TCP: ${v[3]} | uTP: ${v[4]} | Negociaciones OK: ${v[5]}"
                                    recordPlaybackDiagnostic(line)
                                }
                            }
                            line.startsWith("DHT_REUSE ") -> {
                                val count = line.substringAfter("count=").toIntOrNull()
                                if (count != null) session.dhtStatus = "DHT: reutilizados $count nodos"
                                recordPlaybackDiagnostic(line)
                            }
                            line.startsWith("DHT_STATUS ") -> {
                                val v = line.split(' ').drop(1).mapNotNull { it.substringAfter('=').toIntOrNull() }
                                if (v.size == 3) session.dhtStatus = "DHT: ${v[0]} nodos | Confirmados: ${v[1]}"
                                // Keep enough history for startup diagnosis, not a long playback log.
                                if (session.url == null) recordPlaybackDiagnostic(line)
                            }
                            line.startsWith("DISCOVERY_CONFIG ") || line == "METADATA_BUNDLED" || line.startsWith("METADATA_READY ") -> recordPlaybackDiagnostic(line)
                            line == "WAIT_DATA" -> {
                                session.phase = "Metadatos listos · esperando datos P2P"
                                session.metrics = session.phase
                                recordPlaybackDiagnostic(line)
                            }
                            line.startsWith("SOURCE ") -> recordPlaybackDiagnostic(line.take(200))
                        }
                    }
                }
            } catch (_: IOException) {
                // A stopped process closes its output pipe.
            } finally {
                session.ready.completeExceptionally(IOException("Motor RAM cerrado antes de estar listo"))
                synchronized(lock) { closeLocked(session) }
            }
        }
    }

    private fun closeLocked(session: Session) {
        if (active === session) active = null
        session.ready.completeExceptionally(IOException("Sesión RAM cerrada"))
        session.process.destroy()
        session.metadata.parentFile?.deleteRecursively()
    }

    override suspend fun stopServer() = withContext(Dispatchers.IO) {
        synchronized(lock) { active?.let(::closeLocked) }
        Unit
    }

    override fun releaseSession(url: String) {
        synchronized(lock) { active?.takeIf { it.url == url }?.let(::closeLocked) }
    }

    override fun currentDiagnostics(): String? = active?.let {
        "Disco libre: ${freeMiB()} MiB (inicio: ${it.initial})\n" +
            (if (it.sourceLabel.isBlank()) "" else "${it.sourceLabel}\n") + it.metrics +
            (if (it.url == null && it.dhtStatus.isNotBlank()) "\n${it.dhtStatus}" else "") +
            (if (it.url == null && it.connectStatus.isNotBlank()) "\n${it.connectStatus}" else "") +
            (if (it.transferStatus.isNotBlank()) "\n${it.transferStatus}" else "")
    }

    override fun recordPlaybackDiagnostic(message: String) {
        val safe = message.replace(Regex("(?i)(https?://[^\\s?]+)\\?[^\\s]+"), "$1?<redacted>")
            .replace(Regex("(?i)magnet:\\?[^\\s]+"), "magnet:?<redacted>")
        synchronized(events) {
            events.addLast("${System.currentTimeMillis()} ${safe.take(500)}")
            while (events.size > 200) events.removeFirst()
        }
    }

    override suspend fun captureDiagnostics(reason: String) = withContext(Dispatchers.IO) {
        val target = File(context.filesDir, "diagnostics").apply { mkdirs() }
        val tmp = File(target, "latest-diagnostics.tmp")
        val archive = File(target, "latest-diagnostics.zip")
        val entries = synchronized(events) { events.toList() }
        ZipOutputStream(tmp.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("ram-engine.txt"))
            zip.write(("Experimental RAM engine\n" + reason.take(500) + "\n" + currentDiagnostics().orEmpty() + "\n" + entries.joinToString("\n")).toByteArray())
            zip.closeEntry()
        }
        check(tmp.renameTo(archive))
        Unit
    }

    override suspend fun diagnosticsArchive(): ByteArray? = withContext(Dispatchers.IO) {
        File(context.filesDir, "diagnostics/latest-diagnostics.zip").takeIf { it.isFile && it.length() <= 512 * 1024 }?.readBytes()
    }

    private companion object {
        val READY_URL = Regex("http://127\\.0\\.0\\.1:[0-9]{1,5}/fixture\\.mp4")
    }
}
