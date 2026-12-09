package com.krinry.scancraft.cv

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual JNI entry points and Android bitmap pixels on-device. */
@RunWith(AndroidJUnit4::class)
class VectorEngineInstrumentedTest {
    @Test
    fun rendersOnExistingBitmapAndBlursRegion() {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(AndroidColor.WHITE)
        assertTrue(VectorEngine.renderSmoothVectorStroke(bitmap, floatArrayOf(4f, 12f, 30f, 12f, 60f, 12f), 4f, Color.Red))
        assertNotEquals(AndroidColor.WHITE, bitmap.getPixel(30, 12))
        assertTrue(VectorEngine.renderStyledShape(bitmap, VectorEngine.ShapeType.RECTANGLE,
            8f, 24f, 56f, 56f, 2f, Color.Black,
            fillType = VectorEngine.FillType.LINEAR_GRADIENT, fillColor1 = Color.Red,
            fillColor2 = Color.Blue, dashStyle = VectorEngine.DashStyle.DASHED, cornerRadius = 0f))
        val left = bitmap.getPixel(15, 32)
        val right = bitmap.getPixel(48, 48)
        assertTrue(AndroidColor.red(left) > AndroidColor.red(right))
        assertTrue(AndroidColor.blue(right) > AndroidColor.blue(left))
        bitmap.setPixel(30, 12, AndroidColor.BLACK)
        assertTrue(VectorEngine.applySmudgeBlur(bitmap, 20, 5, 40, 20, 2))
        assertNotEquals(AndroidColor.BLACK, bitmap.getPixel(30, 12))
        assertEquals(AndroidColor.WHITE, bitmap.getPixel(0, 0))
        bitmap.recycle()
    }

    @Test
    fun rendersArrowAndRejectsInvalidPoints() {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(AndroidColor.WHITE)
        assertFalse(VectorEngine.renderSmoothVectorStroke(bitmap, floatArrayOf(1f, 1f, 2f), 2f, Color.Black))
        assertTrue(VectorEngine.renderStyledShape(bitmap, VectorEngine.ShapeType.ARROW,
            5f, 32f, 55f, 32f, 3f, Color.Black))
        assertNotEquals(AndroidColor.WHITE, bitmap.getPixel(52, 32))
        bitmap.recycle()
    }
}
