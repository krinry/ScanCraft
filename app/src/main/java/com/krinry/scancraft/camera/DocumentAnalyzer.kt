package com.krinry.scancraft.camera

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.krinry.scancraft.cv.DocumentQuadrilateral
import com.krinry.scancraft.cv.NativeScannerEngine
import java.nio.ByteBuffer

/**
 * Real-time Document Contour Analyzer for Camera Viewfinder.
 *
 * Performance-optimized:
 * - Uses persistent reusable byte arrays to completely eliminate GC allocation churn
 *   (prevents ~40-80 MB/sec garbage generation on 1080p preview stream).
 * - Fast rotation directly into pre-allocated memory buffer.
 * - Caps document analysis at 25 frames per second; this is an upper limit, not a measured throughput. Camera preview rendering remains independent.
 */
class DocumentAnalyzer(
    private val onDocumentDetected: (DocumentQuadrilateral, Int, Int) -> Unit
) : ImageAnalysis.Analyzer {

    private var lastAnalyzedTimestamp = 0L
    private var rotatedWidth = 0
    private var rotatedHeight = 0

    // Reusable buffers to eliminate garbage collection churn during camera preview
    private var cleanBuffer: ByteArray = ByteArray(0)
    private var rotatedBuffer: ByteArray = ByteArray(0)

    private fun ensureBufferSize(size: Int) {
        if (cleanBuffer.size < size) {
            cleanBuffer = ByteArray(size)
        }
        if (rotatedBuffer.size < size) {
            rotatedBuffer = ByteArray(size)
        }
    }

    override fun analyze(image: ImageProxy) {
        try {
            // CameraX timestamps are monotonic nanoseconds; cap analysis at 25 Hz (not a measured rate).
            val currentTimestamp = image.imageInfo.timestamp
            if (lastAnalyzedTimestamp != 0L && currentTimestamp - lastAnalyzedTimestamp < 40_000_000L) return
            lastAnalyzedTimestamp = currentTimestamp

            val planes = image.planes
            if (planes.isEmpty()) return

            val yPlane = planes[0]
            val yBuffer: ByteBuffer = yPlane.buffer
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return
            val totalPixelsLong = width.toLong() * height
            if (totalPixelsLong > Int.MAX_VALUE) return
            val totalPixels = totalPixelsLong.toInt()
            ensureBufferSize(totalPixels)

            // Extract clean, unpadded Y-plane byte array into reusable cleanBuffer.
            if (rowStride == width && pixelStride == 1) {
                yBuffer.rewind()
                yBuffer.get(cleanBuffer, 0, totalPixels)
            } else {
                var destPos = 0
                for (row in 0 until height) {
                    if (pixelStride == 1) {
                        yBuffer.position(row * rowStride)
                        yBuffer.get(cleanBuffer, destPos, width)
                        destPos += width
                    } else {
                        var srcPos = row * rowStride
                        for (col in 0 until width) {
                            cleanBuffer[destPos++] = yBuffer.get(srcPos)
                            srcPos += pixelStride
                        }
                    }
                }
            }

            // Rotate in the persistent buffer; avoid allocating a Pair for every frame.
            rotateYPlaneIntoBuffer(cleanBuffer, rotatedBuffer, width, height, image.imageInfo.rotationDegrees)
            val quad = NativeScannerEngine.detectDocumentBounds(rotatedBuffer, rotatedWidth, rotatedHeight)
            onDocumentDetected(quad, rotatedWidth, rotatedHeight)
        } finally {
            image.close()
        }
    }

    private fun rotateYPlaneIntoBuffer(
        src: ByteArray,
        dst: ByteArray,
        width: Int,
        height: Int,
        rotation: Int
    ) {
        when (rotation) {
            90 -> {
                var dstIdx = 0
                for (x in 0 until width) {
                    for (y in height - 1 downTo 0) dst[dstIdx++] = src[y * width + x]
                }
                rotatedWidth = height
                rotatedHeight = width
            }
            180 -> {
                val total = width * height
                for (i in 0 until total) dst[i] = src[total - 1 - i]
                rotatedWidth = width
                rotatedHeight = height
            }
            270 -> {
                var dstIdx = 0
                for (x in width - 1 downTo 0) {
                    for (y in 0 until height) dst[dstIdx++] = src[y * width + x]
                }
                rotatedWidth = height
                rotatedHeight = width
            }
            else -> {
                System.arraycopy(src, 0, dst, 0, width * height)
                rotatedWidth = width
                rotatedHeight = height
            }
        }
    }

    companion object {
        fun rotateYPlane(src: ByteArray, width: Int, height: Int, rotation: Int): Triple<ByteArray, Int, Int> {
            val dst = ByteArray(width * height)
            return when (rotation) {
                90 -> {
                    var dstIdx = 0
                    for (x in 0 until width) {
                        for (y in height - 1 downTo 0) {
                            dst[dstIdx++] = src[y * width + x]
                        }
                    }
                    Triple(dst, height, width)
                }
                180 -> {
                    val total = width * height
                    for (i in 0 until total) {
                        dst[i] = src[total - 1 - i]
                    }
                    Triple(dst, width, height)
                }
                270 -> {
                    var dstIdx = 0
                    for (x in width - 1 downTo 0) {
                        for (y in 0 until height) {
                            dst[dstIdx++] = src[y * width + x]
                        }
                    }
                    Triple(dst, height, width)
                }
                else -> Triple(src, width, height)
            }
        }
    }
}
