package com.krinry.scancraft.ui.filter

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.krinry.scancraft.ScanCraftApp
import com.krinry.scancraft.cv.DocumentQuadrilateral
import com.krinry.scancraft.cv.NativeScannerEngine
import com.krinry.scancraft.data.model.EnhanceMode
import com.krinry.scancraft.data.repository.ScannerRepository
import com.krinry.scancraft.data.repository.SettingsManager
import com.krinry.scancraft.cv.OcrEngine
import java.io.File
import kotlin.math.max

class FilterViewModel(application: Application) : AndroidViewModel(application) {

    private val db = (application as ScanCraftApp).database
    private val repository = ScannerRepository(application, db.documentDao(), db.pageDao(), db.folderDao())

    private var rawBitmap: Bitmap? = null
    private var warpedBaseBitmap: Bitmap? = null
    private var previewBaseBitmap: Bitmap? = null
    private var pipelineJob: Job? = null
    private var pipelineRevision = 0L
    private val ocrSemaphore = Semaphore(1)

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap

    private val _selectedMode = MutableStateFlow(EnhanceMode.MAGIC_COLOR)
    val selectedMode: StateFlow<EnhanceMode> = _selectedMode

    private val _brightness = MutableStateFlow(0)
    val brightness: StateFlow<Int> = _brightness

    private val _contrast = MutableStateFlow(0)
    val contrast: StateFlow<Int> = _contrast

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving

    fun init(imagePath: String, borderStr: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val file = File(imagePath)
            if (!file.exists()) return@launch

            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return@launch
            rawBitmap = bmp

            val parts = borderStr.split(",").mapNotNull { it.toFloatOrNull() }
            val warped = if (parts.size >= 8) {
                val quad = DocumentQuadrilateral.fromFloatArray(parts.toFloatArray())
                val topW = quad.topLeft.distanceTo(quad.topRight)
                val botW = quad.bottomLeft.distanceTo(quad.bottomRight)
                val leftH = quad.topLeft.distanceTo(quad.bottomLeft)
                val rightH = quad.topRight.distanceTo(quad.bottomRight)

                val targetW = max(topW, botW).toInt().coerceAtLeast(300)
                val targetH = max(leftH, rightH).toInt().coerceAtLeast(400)
                NativeScannerEngine.warpDocument(bmp, quad, targetW, targetH)
            } else {
                bmp
            }

            warpedBaseBitmap = warped

            // Generate downscaled base bitmap for high-performance interactive preview
            val maxPreviewDim = 1080
            val maxWarpDim = max(warped.width, warped.height)
            if (maxWarpDim > maxPreviewDim) {
                val scale = maxPreviewDim.toFloat() / maxWarpDim
                val pw = (warped.width * scale).toInt()
                val ph = (warped.height * scale).toInt()
                previewBaseBitmap = Bitmap.createScaledBitmap(warped, pw, ph, true)
            } else {
                previewBaseBitmap = warped
            }

            applyCurrentPipeline()
        }
    }

    fun setFilterMode(mode: EnhanceMode) {
        _selectedMode.value = mode
        applyCurrentPipeline()
    }

    fun setBrightness(b: Int) {
        _brightness.value = b
        applyCurrentPipeline()
    }

    fun setContrast(c: Int) {
        _contrast.value = c
        applyCurrentPipeline()
    }

    private fun applyCurrentPipeline() {
        val base = previewBaseBitmap ?: return
        val modeId = _selectedMode.value.id
        val brightnessValue = _brightness.value
        val contrastValue = _contrast.value
        val revision = ++pipelineRevision
        pipelineJob?.cancel()
        pipelineJob = viewModelScope.launch(Dispatchers.Default) {
            // Coalesce rapid slider drags before allocating/copying a preview bitmap.
            delay(70)
            currentCoroutineContext().ensureActive()
            val copy = base.copy(Bitmap.Config.ARGB_8888, true)
            try {
                NativeScannerEngine.applyEnhancement(copy, modeId)
                if (brightnessValue != 0 || contrastValue != 0) {
                    NativeScannerEngine.adjustBrightnessContrast(copy, brightnessValue, contrastValue)
                }
                currentCoroutineContext().ensureActive()
                if (revision == pipelineRevision) {
                    _previewBitmap.value = copy
                } else if (!copy.isRecycled) {
                    copy.recycle()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (!copy.isRecycled) copy.recycle()
                throw cancelled
            } catch (error: Exception) {
                if (!copy.isRecycled) copy.recycle()
                android.util.Log.e("FilterViewModel", "Failed to render filter preview", error)
            }
        }
    }

    fun saveDocument(docId: Long, borderStr: String, onComplete: (targetDocId: Long) -> Unit) {
        val fullBase = warpedBaseBitmap ?: return
        val originalImage = rawBitmap
        val mode = _selectedMode.value
        val brightnessValue = _brightness.value
        val contrastValue = _contrast.value
        _isSaving.value = true

        viewModelScope.launch(Dispatchers.IO) {
            var finalBitmap: Bitmap? = null
            try {
                val renderedBitmap = fullBase.copy(Bitmap.Config.ARGB_8888, true)
                finalBitmap = renderedBitmap
                NativeScannerEngine.applyEnhancement(renderedBitmap, mode.id)
                if (brightnessValue != 0 || contrastValue != 0) {
                    NativeScannerEngine.adjustBrightnessContrast(renderedBitmap, brightnessValue, contrastValue)
                }

                val targetDocId = if (docId <= 0L) repository.createNewDocument() else docId
                val savedPage = repository.savePage(
                    documentId = targetDocId,
                    processedBitmap = renderedBitmap,
                    originalBitmap = originalImage,
                    cropBorderJson = borderStr,
                    enhanceModeId = mode.id
                )
                renderedBitmap.recycle()
                finalBitmap = null

                val settings = SettingsManager.getInstance(getApplication())
                if (settings.autoOcrEnabled.value) {
                    viewModelScope.launch(Dispatchers.IO) {
                        ocrSemaphore.withPermit {
                            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(savedPage.processedImagePath, options)
                            if (options.outWidth <= 0 || options.outHeight <= 0) return@withPermit
                            var sample = 1
                            while (max(options.outWidth, options.outHeight) / sample > 1800) sample *= 2
                            val ocrBitmap = BitmapFactory.decodeFile(
                                savedPage.processedImagePath,
                                BitmapFactory.Options().apply {
                                    inSampleSize = sample
                                    inPreferredConfig = Bitmap.Config.ARGB_8888
                                }
                            ) ?: return@withPermit
                            try {
                                val text = OcrEngine.recognizeText(ocrBitmap, language = settings.ocrLanguage.value)
                                if (text.isNotBlank()) repository.updatePage(savedPage.copy(ocrText = text))
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                android.util.Log.w("FilterViewModel", "Background OCR failed", error)
                            } finally {
                                if (!ocrBitmap.isRecycled) ocrBitmap.recycle()
                            }
                        }
                    }
                }

                withContext(Dispatchers.Main) { onComplete(targetDocId) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.e("FilterViewModel", "Could not save scanned page", error)
            } finally {
                finalBitmap?.let { if (!it.isRecycled) it.recycle() }
                withContext(Dispatchers.Main) { _isSaving.value = false }
            }
        }
    }

    override fun onCleared() {
        pipelineRevision++
        pipelineJob?.cancel()
        // Do not recycle bitmaps synchronously here: a non-cancellable native filter call or
        // an in-flight repository save may still be reading them. Dropping references lets GC
        // reclaim the native pixel storage once those structured jobs finish.
        rawBitmap = null
        warpedBaseBitmap = null
        previewBaseBitmap = null
        _previewBitmap.value = null
        super.onCleared()
    }

}
