package com.krinry.scancraft.cv

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for VectorEngine ShapeType constants and bindings.
 */
class VectorEngineTest {

    @Test
    fun testVectorShapeTypeEnumIntegrity() {
        assertEquals(0, VectorEngine.ShapeType.RECTANGLE.id)
        assertEquals(1, VectorEngine.ShapeType.FILLED_BOX.id)
        assertEquals(2, VectorEngine.ShapeType.CIRCLE.id)
        assertEquals(3, VectorEngine.ShapeType.LINE.id)
        assertEquals(4, VectorEngine.ShapeType.ARROW.id)
    }
}
