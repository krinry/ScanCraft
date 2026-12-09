package com.krinry.scancraft.pdf.export

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.krinry.scancraft.data.model.Page
import com.krinry.scancraft.pdf.PdfPageSize
import com.krinry.scancraft.pdf.PdfQuality
import com.krinry.scancraft.pdf.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises flattened PDF export through the JNI renderer, then renders the PDF. */
@RunWith(AndroidJUnit4::class)
class PdfStudioExporterInstrumentedTest {
    @Test
    fun flattenedExportContainsInkSignatureShapeAndSmudge() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = File(context.cacheDir, "vector-export-input.png")
        val output = File(context.cacheDir, "vector-export-output.pdf")
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        for (y in 170 until 220) for (x in 140 until 240) {
            source.setPixel(x, y, if ((x / 4 + y / 4) % 2 == 0) Color.BLACK else Color.WHITE)
        }
        input.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val page = Page(id = 1, documentId = 1, pageIndex = 0,
            processedImagePath = input.absolutePath, originalImagePath = input.absolutePath)
        val annotations = listOf(
            PdfAnnotation.InkStroke(points = listOf(OffsetNormalized(.1f, .12f), OffsetNormalized(.5f, .12f)), colorArgb = Color.RED, strokeWidthNorm = .04f),
            PdfAnnotation.SignatureStamp(bounds = RectNormalized(.1f, .22f, .5f, .3f), inkColorArgb = Color.BLUE,
                strokes = listOf(listOf(OffsetNormalized(.1f, .26f), OffsetNormalized(.5f, .26f)))),
            PdfAnnotation.ShapeOverlay(shapeType = AnnotationShapeType.FILLED_RECT, bounds = RectNormalized(.1f, .38f, .5f, .56f),
                borderColorArgb = Color.GREEN, strokeWidthNorm = .01f, fillType = ShapeFillType.SOLID, fillColor1Argb = Color.GREEN),
            PdfAnnotation.InkStroke(points = listOf(OffsetNormalized(.60f, .76f), OffsetNormalized(.86f, .76f)),
                colorArgb = Color.BLACK, strokeWidthNorm = .06f, isSmudge = true)
        )
        try {
            val result = PdfStudioExporter.exportPdf(context, listOf(page), mapOf(1L to annotations),
                StudioExportConfig(pageSize = PdfPageSize.FIT_IMAGE, quality = PdfQuality.HIGH), output)
            assertTrue("PDF export failed: ${result.exceptionOrNull()}", result.isSuccess)
            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    assertEquals(1, renderer.pageCount)
                    renderer.openPage(0).use { pdfPage ->
                        val rendered = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                        rendered.eraseColor(Color.WHITE)
                        pdfPage.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val ink = rendered.getPixel(70, 31)
                        val signature = rendered.getPixel(70, 66)
                        val shape = rendered.getPixel(70, 120)
                        val smudge = rendered.getPixel(180, 194)
                        assertTrue("ink missing", Color.red(ink) > Color.green(ink) + 70)
                        assertTrue("signature missing", Color.blue(signature) > Color.red(signature) + 50)
                        assertTrue("shape missing", Color.green(shape) > Color.red(shape) + 70)
                        assertTrue("smudge missing: $smudge", Color.red(smudge) in 40..215)
                        rendered.recycle()
                    }
                }
            }
        } finally {
            input.delete()
            output.delete()
        }
    }
}
