package com.krinry.scancraft.camera

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.krinry.scancraft.cv.NativeScannerEngine
import com.krinry.scancraft.cv.OcrEngine
import com.krinry.scancraft.data.model.EnhanceMode
import com.krinry.scancraft.data.model.Page
import com.krinry.scancraft.data.repository.ScannerRepository
import com.krinry.scancraft.ui.camera.BatchCaptureItem
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.sqrt

/**
 * High-performance deferred background processing pipeline for Batch Burst captures.
 * Uses a device-memory-aware semaphore to limit simultaneous high-resolution bitmap transformations.
 */
class BatchWarpProcessor(
    private val context: Context,
    private val repository: ScannerRepository
) {

    suspend fun processBatch(
        targetDocId: Long,
        items: List<BatchCaptureItem>,
        selectedEnhanceMode: EnhanceMode = EnhanceMode.MAGIC_COLOR,
        pageFilters: Map<Long, EnhanceMode> = emptyMap(),
        brightness: Int = 0,
        contrast: Int = 0,
        pageAdjustments: Map<Long, Pair<Int, Int>> = emptyMap(),
        customTitle: String? = null,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): Long = withContext(Dispatchers.Default) {
        val total = items.size
        if (total == 0) return@withContext targetDocId

        val completedCount = AtomicInteger(0)
        val memoryClassMb = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.memoryClass ?: 256
        val processingConcurrency = if (memoryClassMb >= 256) 2 else 1
        val maxPixelsPerItem = if (processingConcurrency == 2) 4_000_000L else 8_000_000L
        val semaphore = Semaphore(processingConcurrency)
        val ocrSemaphore = Semaphore(1)

        val docId = if (targetDocId <= 0L) {
            repository.createNewDocument(title = customTitle)
        } else {
            if (customTitle != null) {
                repository.renameDocument(targetDocId, customTitle)
            }
            targetDocId
        }

        coroutineScope {
            items.forEach { item ->
                launch {
                    val effectiveMode = pageFilters[item.id] ?: selectedEnhanceMode
                    val (itemBrightness, itemContrast) = pageAdjustments[item.id] ?: (brightness to contrast)
                    val savedPage = semaphore.withPermit {
                        processSingleItem(
                            docId = docId,
                            item = item,
                            enhanceMode = effectiveMode,
                            brightness = itemBrightness,
                            contrast = itemContrast,
                            maxPixels = maxPixelsPerItem
                        )
                    }
                    // OCR reads the persisted file, so it cannot race bitmap recycling and does not
                    // hold a scarce high-resolution image-processing permit.
                    if (savedPage != null) recognizeSavedPage(savedPage, ocrSemaphore)
                    val done = completedCount.incrementAndGet()
                    withContext(Dispatchers.Main) {
                        onProgress(done, total)
                    }
                }
            }
        }

        withContext(Dispatchers.Main) {
            onProgress(total, total)
        }

        docId
    }

    private suspend fun processSingleItem(
        docId: Long,
        item: BatchCaptureItem,
        enhanceMode: EnhanceMode,
        brightness: Int = 0,
        contrast: Int = 0,
        maxPixels: Long
    ): Page? = withContext(Dispatchers.Default) {
        val file = File(item.rawFilePath)
        if (!file.exists()) return@withContext null

        var rawForCleanup: Bitmap? = null
        var warpedForCleanup: Bitmap? = null
        var saveSucceeded = false
        try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (rawW <= 0 || rawH <= 0) return@withContext null

            // Limit decoded and rotated bitmap sizes to a per-item share of the batch memory budget.
            var sampleSize = 1
            while (rawW.toLong() * rawH / (sampleSize.toLong() * sampleSize) > maxPixels) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var rawBmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return@withContext null
            rawForCleanup = rawBmp

            if (item.rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(item.rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                if (rotated != rawBmp) {
                    rawBmp.recycle()
                    rawBmp = rotated
                    rawForCleanup = rawBmp
                }
            }

            val quad = if (item.cropQuad != null) {
                val fullRotW = if (item.rotationDegrees % 180 == 0) rawW.toFloat() else rawH.toFloat()
                val fullRotH = if (item.rotationDegrees % 180 == 0) rawH.toFloat() else rawW.toFloat()
                val sx = rawBmp.width.toFloat() / fullRotW
                val sy = rawBmp.height.toFloat() / fullRotH
                val sourceQuad = item.cropQuad ?: return@withContext null
                if (kotlin.math.abs(sx - 1f) > 0.001f || kotlin.math.abs(sy - 1f) > 0.001f) {
                    com.krinry.scancraft.cv.DocumentQuadrilateral(
                        topLeft = com.krinry.scancraft.cv.PointF(sourceQuad.topLeft.x * sx, sourceQuad.topLeft.y * sy),
                        topRight = com.krinry.scancraft.cv.PointF(sourceQuad.topRight.x * sx, sourceQuad.topRight.y * sy),
                        bottomRight = com.krinry.scancraft.cv.PointF(sourceQuad.bottomRight.x * sx, sourceQuad.bottomRight.y * sy),
                        bottomLeft = com.krinry.scancraft.cv.PointF(sourceQuad.bottomLeft.x * sx, sourceQuad.bottomLeft.y * sy)
                    )
                } else sourceQuad
            } else {
                NativeScannerEngine.detectDocumentBounds(rawBmp)
            }

            val topW = quad.topLeft.distanceTo(quad.topRight)
            val botW = quad.bottomLeft.distanceTo(quad.bottomRight)
            val leftH = quad.topLeft.distanceTo(quad.bottomLeft)
            val rightH = quad.topRight.distanceTo(quad.bottomRight)
            var targetW = max(topW, botW).toInt().coerceAtLeast(300)
            var targetH = max(leftH, rightH).toInt().coerceAtLeast(400)
            val targetPixels = targetW.toDouble() * targetH
            if (targetPixels > maxPixels) {
                val scale = sqrt(maxPixels / targetPixels)
                targetW = (targetW * scale).toInt().coerceAtLeast(1)
                targetH = (targetH * scale).toInt().coerceAtLeast(1)
            }

            val warpedBmp = NativeScannerEngine.warpDocument(rawBmp, quad, targetW, targetH)
            warpedForCleanup = warpedBmp
            NativeScannerEngine.applyEnhancement(warpedBmp, enhanceMode.id)
            if (brightness != 0 || contrast != 0) {
                NativeScannerEngine.adjustBrightnessContrast(warpedBmp, brightness, contrast)
            }

            val savedPage = repository.savePage(
                documentId = docId,
                processedBitmap = warpedBmp,
                originalBitmap = rawBmp,
                cropBorderJson = quad.toFloatArray().joinToString(","),
                enhanceModeId = enhanceMode.id
            )
            saveSucceeded = true
            savedPage
        } finally {
            warpedForCleanup?.let { if (!it.isRecycled) it.recycle() }
            rawForCleanup?.let { if (!it.isRecycled) it.recycle() }
            if (saveSucceeded) runCatching { file.delete() }
        }
    }

    private suspend fun recognizeSavedPage(page: Page, semaphore: Semaphore) {
        semaphore.withPermit {
            withContext(Dispatchers.IO) {
                val imageFile = File(page.processedImagePath)
                if (!imageFile.isFile) return@withContext
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1800) sample *= 2
                val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath, BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }) ?: return@withContext
                try {
                    val text = OcrEngine.recognizeText(bitmap)
                    if (text.isNotBlank()) repository.updatePage(page.copy(ocrText = text))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // OCR is best-effort; the saved scan remains valid.
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }
        }
    }

}
