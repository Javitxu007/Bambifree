package com.stremio.mobile.server

import java.io.File

internal object StreamSpace {
    // Only the pinned disk backend's disposable data. Never traverse symlinks.
    fun clear(cache: File): Boolean = runCatching {
        val root = cache.canonicalFile.resolve("stream-server")
        root.canonicalFile == root && remove(root.resolve("torrent-cache"))
    }.getOrDefault(false)

    private fun remove(file: File): Boolean {
        if (file.canonicalFile != file) return file.delete()
        if (!file.exists()) return true
        if (file.isDirectory) {
            val children = file.listFiles() ?: return false
            for (child in children) if (!remove(child)) return false
        }
        return file.delete()
    }
}
