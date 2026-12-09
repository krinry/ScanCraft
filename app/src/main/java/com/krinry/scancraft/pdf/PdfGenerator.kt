package com.krinry.scancraft.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.krinry.scancraft.data.model.Page
import java.io.File
import kotlin.math.max
import kotlin.math.min

object PdfGenerator {
    private const val MAX_PDF_IMAGE_DIMENSION = 4096

    suspend fun generatePdf(
        context: Context,
        pages: List<Page>,
        options: PdfExportOptions,
        outputFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        if (pages.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("No pages to generate PDF"))
        }

        var document: PDDocument? = null
        try {
            outputFile.parentFile?.mkdirs()
            PDFBoxResourceLoader.init(context.applicationContext)
            val pdf = PDDocument()
            document = pdf
            var addedPages = 0

            for (page in pages) {
                val imageFile = listOf(File(page.processedImagePath), File(page.originalImagePath))
                    .firstOrNull { it.isFile && it.length() > 0 } ?: continue
                val sourceBounds = readPdfImageBounds(imageFile) ?: continue
                val bitmap = decodePdfBitmap(imageFile, sourceBounds) ?: continue
                try {
                    val quality = options.quality.jpegQuality.coerceIn(20, 100)
                    val imageWidth = bitmap.width.toFloat()
                    val imageHeight = bitmap.height.toFloat()
                    val pageRect = options.pageSize.rectangle ?: PDRectangle(
                        sourceBounds.outWidth.toFloat(), sourceBounds.outHeight.toFloat()
                    )
                    val pdfPage = PDPage(pageRect)
                    pdf.addPage(pdfPage)
                    addedPages++

                    // JPEGFactory encodes once; avoid a full-size byte array and decoding it back to Bitmap.
                    val pdfImage = JPEGFactory.createFromImage(pdf, bitmap, quality / 100f)
                    val margin = if (options.pageSize == PdfPageSize.FIT_IMAGE) 0f else 18f
                    val availableWidth = pageRect.width - margin * 2
                    val availableHeight = pageRect.height - margin * 2
                    val scale = min(availableWidth / imageWidth, availableHeight / imageHeight)
                    val drawWidth = imageWidth * scale
                    val drawHeight = imageHeight * scale
                    val drawX = margin + (availableWidth - drawWidth) / 2f
                    val drawY = margin + (availableHeight - drawHeight) / 2f

                    PDPageContentStream(pdf, pdfPage).use { stream ->
                        stream.drawImage(pdfImage, drawX, drawY, drawWidth, drawHeight)
                        val watermark = options.watermarkText ?: page.watermarkText
                        if (!watermark.isNullOrBlank()) {
                            runCatching {
                                stream.beginText()
                                stream.setFont(PDType1Font.HELVETICA_BOLD, 36f)
                                stream.setNonStrokingColor(180, 180, 180)
                                stream.setTextMatrix(
                                    0.707, 0.707, -0.707, 0.707,
                                    (pageRect.width * 0.25).toDouble(),
                                    (pageRect.height * 0.35).toDouble()
                                )
                                stream.showText(watermark)
                                stream.endText()
                            }
                        }
                    }
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }

            if (addedPages == 0) throw IllegalStateException("All page image files were missing or unreadable")
            if (!options.password.isNullOrBlank()) {
                val permission = AccessPermission().apply {
                    setCanPrint(true)
                    setCanExtractContent(true)
                }
                val protection = StandardProtectionPolicy(options.password, options.password, permission)
                protection.encryptionKeyLength = 128
                pdf.protect(protection)
            }
            pdf.save(outputFile)
            pdf.close()
            document = null
            Result.success(outputFile)
        } catch (error: Exception) {
            error.printStackTrace()
            if (!options.password.isNullOrBlank()) {
                Result.failure(IllegalStateException("Failed to generate password-protected PDF: ${error.message}", error))
            } else {
                try {
                    generateNativePdf(pages, options, outputFile)
                    Result.success(outputFile)
                } catch (fallbackError: Exception) {
                    Result.failure(fallbackError)
                }
            }
        } finally {
            runCatching { document?.close() }
        }
    }

    private fun readPdfImageBounds(file: File): BitmapFactory.Options? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return bounds.takeIf { it.outWidth > 0 && it.outHeight > 0 }
    }

    private fun decodePdfBitmap(file: File, bounds: BitmapFactory.Options): Bitmap? {
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_PDF_IMAGE_DIMENSION) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }

    private fun generateNativePdf(pages: List<Page>, options: PdfExportOptions, outputFile: File) {
        val pdf = PdfDocument()
        try {
            var pageNumber = 1
            for (page in pages) {
                val imageFile = listOf(File(page.processedImagePath), File(page.originalImagePath))
                    .firstOrNull { it.isFile && it.length() > 0 } ?: continue
                val sourceBounds = readPdfImageBounds(imageFile) ?: continue
                val bitmap = decodePdfBitmap(imageFile, sourceBounds) ?: continue
                try {
                    val pageWidth = if (options.pageSize == PdfPageSize.LETTER) 612 else 595
                    val pageHeight = if (options.pageSize == PdfPageSize.LETTER) 792 else 842
                    val targetWidth = if (options.pageSize == PdfPageSize.FIT_IMAGE) sourceBounds.outWidth else pageWidth
                    val targetHeight = if (options.pageSize == PdfPageSize.FIT_IMAGE) sourceBounds.outHeight else pageHeight
                    val pageInfo = PdfDocument.PageInfo.Builder(targetWidth, targetHeight, pageNumber++).create()
                    val pdfPage = pdf.startPage(pageInfo)
                    val canvas: Canvas = pdfPage.canvas
                    val margin = if (options.pageSize == PdfPageSize.FIT_IMAGE) 0f else 18f
                    val availableWidth = targetWidth - margin * 2
                    val availableHeight = targetHeight - margin * 2
                    val scale = min(availableWidth / bitmap.width.toFloat(), availableHeight / bitmap.height.toFloat())
                    val drawWidth = bitmap.width * scale
                    val drawHeight = bitmap.height * scale
                    val drawX = margin + (availableWidth - drawWidth) / 2f
                    val drawY = margin + (availableHeight - drawHeight) / 2f
                    canvas.drawBitmap(bitmap, null, RectF(drawX, drawY, drawX + drawWidth, drawY + drawHeight), null)

                    val watermark = options.watermarkText ?: page.watermarkText
                    if (!watermark.isNullOrBlank()) {
                        val paint = Paint().apply {
                            color = Color.argb(60, 160, 160, 160)
                            textSize = 42f
                            isAntiAlias = true
                            textAlign = Paint.Align.CENTER
                        }
                        canvas.save()
                        canvas.rotate(-45f, targetWidth / 2f, targetHeight / 2f)
                        canvas.drawText(watermark, targetWidth / 2f, targetHeight / 2f, paint)
                        canvas.restore()
                    }
                    pdf.finishPage(pdfPage)
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }

            if (pageNumber == 1) throw IllegalStateException("No pages could be rendered to PDF")
            outputFile.parentFile?.mkdirs()
            outputFile.outputStream().use { output -> pdf.writeTo(output) }
        } finally {
            pdf.close()
        }
    }
}
