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
    private data class DirectoryIndex(val generation: Long, val files: Map<Long, List<File>>)

    private val cacheLock = Any()
    private val thumbnailCache = LruCache<Long, File>(300)
    private val directoryIndexes = mutableMapOf<String, DirectoryIndex>()
    private var generation = 0L

    val revision = androidx.compose.runtime.mutableIntStateOf(0)

    fun invalidateCache(docId: Long? = null) {
        synchronized(cacheLock) {
            generation++
            if (docId != null) thumbnailCache.remove(docId) else thumbnailCache.evictAll()
            directoryIndexes.clear()
            revision.intValue++
        }
    }

    /** Call from a background dispatcher: the first lookup indexes each directory once. */
    fun findThumbnailFile(context: Context, docId: Long): File? {
        while (true) {
            val (lookupGeneration, cached) = synchronized(cacheLock) {
                val valid = thumbnailCache.get(docId)?.takeIf(::isReadableFile)
                if (valid == null) thumbnailCache.remove(docId)
                generation to valid
            }
            if (cached != null) return cached

            var match: File? = null
            val thumbDirs = listOf(StorageVault.getThumbsDirectory(context), File(context.filesDir, "thumbs"))
            for (dir in thumbDirs) {
                match = findInDirectory(dir, docId, lookupGeneration, thumbnailOnly = true)
                if (match != null) break
            }
            if (match == null) {
                val scanDirs = listOf(StorageVault.getScansDirectory(context), File(context.filesDir, "scans"))
                for (dir in scanDirs) {
                    match = findInDirectory(dir, docId, lookupGeneration, thumbnailOnly = false)
                    if (match != null) break
                }
            }

            val (retry, result) = synchronized(cacheLock) {
                if (generation != lookupGeneration) {
                    // Discard stale results and repeat against the invalidated generation.
                    true to null
                } else {
                    if (match != null && isReadableFile(match)) thumbnailCache.put(docId, match)
                    false to match?.takeIf(::isReadableFile)
                }
            }
            if (retry) continue
            return result
        }
    }

    private fun findInDirectory(
        directory: File,
        docId: Long,
        expectedGeneration: Long,
        thumbnailOnly: Boolean
    ): File? {
        fun find(files: List<Pair<Long, File>>): File? = files.firstOrNull { (id, file) ->
            id == docId && (thumbnailOnly || !file.name.startsWith("orig_")) && isReadableFile(file)
        }?.second

        val initial = indexedFiles(directory, expectedGeneration)
        find(initial)?.let { return it }
        // A directory can receive files after its positive or negative index was built.
        // Refresh on a miss so new scans are discoverable even without UI invalidation.
        return find(indexedFiles(directory, expectedGeneration, forceRefresh = true))
    }

    private fun indexedFiles(
        directory: File,
        expectedGeneration: Long,
        forceRefresh: Boolean = false
    ): List<Pair<Long, File>> {
        val key = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
        if (!forceRefresh) {
            val cachedFiles = synchronized(cacheLock) {
                if (generation != expectedGeneration) return emptyList()
                directoryIndexes[key]?.takeIf { it.generation == expectedGeneration }?.files
            }
            if (cachedFiles != null) {
                return cachedFiles.flatMap { (id, files) -> files.map { id to it } }
            }
        }

        // Filesystem enumeration and index construction can be slow; never hold cacheLock here.
        val built = directory.listFiles()
            ?.asSequence()
            ?.filter { it.isFile }
            ?.mapNotNull { file -> documentIdFromFilename(file.name)?.let { it to file } }
            ?.groupBy({ it.first }, { it.second })
            ?.mapValues { (_, files) -> files.sortedByDescending { it.lastModified() } }
            .orEmpty()
        synchronized(cacheLock) {
            if (generation == expectedGeneration) {
                directoryIndexes[key] = DirectoryIndex(expectedGeneration, built)
            }
        }
        return built.flatMap { (id, files) -> files.map { id to it } }
    }

    private fun isReadableFile(file: File): Boolean =
        file.isFile && file.canRead() && file.length() > 0

    @Composable
    fun rememberThumbnail(context: Context, docId: Long): File? {
        val cacheRevision = revision.intValue
        var file by remember(docId, cacheRevision) {
            mutableStateOf(thumbnailCache.get(docId)?.takeIf(::isReadableFile))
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
