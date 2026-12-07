package com.krinry.scancraft.ui.home.components

import android.content.Context
import androidx.collection.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.krinry.scancraft.data.repository.StorageVault
import java.io.File

/** Resolves thumbnail files using one cached directory index per storage directory. */
object DocumentThumbnailLoader {
    private val thumbnailCache = LruCache<Long, File>(300)
    private val directoryIndexes = mutableMapOf<String, Map<Long, File>>()

    val revision = androidx.compose.runtime.mutableIntStateOf(0)

    fun invalidateCache(docId: Long? = null) {
        if (docId != null) thumbnailCache.remove(docId) else thumbnailCache.evictAll()
        // New files can be created/renamed by scan and document operations.
        synchronized(directoryIndexes) { directoryIndexes.clear() }
        revision.intValue++
    }

    /** Call from a background dispatcher: the first lookup indexes each directory once. */
    fun findThumbnailFile(context: Context, docId: Long): File? {
        val cached = thumbnailCache.get(docId)
        if (cached != null && cached.isFile && cached.canRead() && cached.length() > 0) return cached

        val thumbDirs = listOf(StorageVault.getThumbsDirectory(context), File(context.filesDir, "thumbs"))
        for (dir in thumbDirs) {
            val match = indexedFiles(dir).firstOrNull { (id, file) ->
                id == docId && file.isFile && file.canRead() && file.length() > 0
            }?.second
            if (match != null) {
                thumbnailCache.put(docId, match)
                return match
            }
        }

        val scanDirs = listOf(StorageVault.getScansDirectory(context), File(context.filesDir, "scans"))
        for (dir in scanDirs) {
            val match = indexedFiles(dir).firstOrNull { (id, file) ->
                id == docId && !file.name.startsWith("orig_") &&
                    file.isFile && file.canRead() && file.length() > 0
            }?.second
            if (match != null) {
                thumbnailCache.put(docId, match)
                return match
            }
        }
        return null
    }

    private fun indexedFiles(directory: File): List<Pair<Long, File>> {
        val key = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
        val index = synchronized(directoryIndexes) {
            directoryIndexes[key] ?: run {
                val built = directory.listFiles()
                    ?.asSequence()
                    ?.filter { it.isFile }
                    ?.mapNotNull { file -> documentIdFromFilename(file.name)?.let { it to file } }
                    ?.toList()
                    .orEmpty()
                // Do not negatively cache empty folders; they may receive the first scan at any time.
                if (built.isNotEmpty()) directoryIndexes[key] = built
                built
            }
        }
        return index
    }

    @Composable
    fun rememberThumbnail(context: Context, docId: Long): File? {
        val cacheRevision = revision.intValue
        var file by remember(docId, cacheRevision) {
            mutableStateOf(thumbnailCache.get(docId)?.takeIf { it.isFile && it.canRead() })
        }
        LaunchedEffect(context, docId, cacheRevision) {
            if (file == null) {
                file = withContext(Dispatchers.IO) { findThumbnailFile(context, docId) }
            }
        }
        return file
    }

    private fun documentIdFromFilename(name: String): Long? {
        val prefixes = listOf("thumb_page_", "thumb_", "page_")
        for (prefix in prefixes) {
            if (name.startsWith(prefix)) {
                return name.removePrefix(prefix).substringBefore('_').toLongOrNull()
            }
        }
        name.substringBefore('_').toLongOrNull()?.let { return it }
        val legacy = Regex("_page_(\\d+)_").find(name)
        return legacy?.groupValues?.getOrNull(1)?.toLongOrNull()
    }
}
