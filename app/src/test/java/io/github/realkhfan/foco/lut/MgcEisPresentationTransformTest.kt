package io.github.realkhfan.foco.lut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MgcEisPresentationTransformTest {
    @Test
    fun stripsOesBottomLeftOriginFlipForYuvTexture() {
        val oes = FloatArray(16).also {
            it[0] = 1f
            it[5] = -1f
            it[10] = 1f
            it[13] = 1f
            it[15] = 1f
        }
        val transform = MgcEisPresentationTransform()

        assertTrue(transform.updateFromOes(oes))
        assertEquals(1f, transform.matrix[0], 0f)
        assertEquals(1f, transform.matrix[5], 0f)
        assertEquals(0f, transform.matrix[12], 0f)
        assertEquals(0f, transform.matrix[13], 0f)
    }

    @Test
    fun retainsRealVerticalReflectionFromOesProducer() {
        val oes = FloatArray(16).also {
            it[0] = 1f
            it[5] = 1f
            it[10] = 1f
            it[13] = 0f
            it[15] = 1f
        }
        val transform = MgcEisPresentationTransform()

        assertTrue(transform.updateFromOes(oes))
        assertEquals(1f, transform.matrix[0], 0f)
        assertEquals(-1f, transform.matrix[5], 0f)
        assertEquals(0f, transform.matrix[12], 0f)
        assertEquals(1f, transform.matrix[13], 0f)
    }
}
