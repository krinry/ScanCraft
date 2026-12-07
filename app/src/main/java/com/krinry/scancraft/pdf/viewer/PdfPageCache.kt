package com.krinry.scancraft.pdf.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.krinry.scancraft.data.model.Page
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class PdfPageCache(
    private val context: Context,
    private val scope: CoroutineScope,
    maxPagesInMemory: Int = 4
) {
    private val maxCacheBytes = minOf(
        maxPagesInMemory.coerceAtLeast(1).toLong() * 16 * 1024 * 1024,
        Runtime.getRuntime().maxMemory() / 8,
        Int.MAX_VALUE.toLong()
    ).toInt().coerceAtLeast(8 * 1024 * 1024)

    // Bound cache by actual bitmap allocation, not by count (page images vary greatly in size).
    private val lruCache = object : LruCache<Long, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    private val loadingJobs = ConcurrentHashMap<Long, Job>()
    private val decodeSemaphore = Semaphore(1)

    fun getCachedBitmap(pageId: Long): Bitmap? = lruCache.get(pageId)?.takeUnless { it.isRecycled }

    /** Loads a bounded-resolution bitmap off the UI thread and delivers it on Main. */
    fun loadPageBitmap(page: Page, onLoaded: (Bitmap) -> Unit) {
        val cached = getCachedBitmap(page.id)
        if (cached != null) {
            onLoaded(cached)
            return
        }
        if (loadingJobs[page.id]?.isActive == true) return

        loadingJobs[page.id] = scope.launch(Dispatchers.IO) {
            try {
                decodeSemaphore.withPermit {
                    val file = resolvePageFile(page) ?: return@withPermit
                    val bitmap = decodePageBitmap(file) ?: return@withPermit
                    lruCache.put(page.id, bitmap)
                    withContext(Dispatchers.Main) { onLoaded(bitmap) }
                }
            } catch (error: Exception) {
                error.printStackTrace()
            } finally {
                loadingJobs.remove(page.id)
            }
        }
    }

    /** Prefetch nearby pages one at a time, sharing the same bounded decode budget. */
    fun prefetchAdjacentPages(pages: List<Page>, currentIndex: Int) {
        val indices = listOf(currentIndex - 1, currentIndex + 1, currentIndex + 2)
            .filter { it in pages.indices }
        for (index in indices) {
            val page = pages[index]
            if (getCachedBitmap(page.id) != null || loadingJobs[page.id]?.isActive == true) continue
            loadingJobs[page.id] = scope.launch(Dispatchers.IO) {
                try {
                    decodeSemaphore.withPermit {
                        val file = resolvePageFile(page) ?: return@withPermit
                        val bitmap = decodePageBitmap(file) ?: return@withPermit
                        lruCache.put(page.id, bitmap)
                    }
                } catch (error: Exception) {
                    error.printStackTrace()
                } finally {
                    loadingJobs.remove(page.id)
                }
            }
        }
    }

    private fun resolvePageFile(page: Page): File? =
        listOf(File(page.processedImagePath), File(page.originalImagePath))
            .firstOrNull { it.isFile && it.length() > 0 }

    private fun decodePageBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val maxDimension = 3000
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    }

    fun clear() {
        loadingJobs.values.forEach { it.cancel() }
        loadingJobs.clear()
        // Do not manually recycle: a visible Compose Image may still hold an evicted bitmap.
        lruCache.evictAll()
    }
}
