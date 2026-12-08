package io.github.realkhfan.foco.lut

import kotlin.math.abs

private fun setIdentityMatrix(matrix: FloatArray) {
    matrix.fill(0f)
    matrix[0] = 1f
    matrix[5] = 1f
    matrix[10] = 1f
    matrix[15] = 1f
}

/**
 * Orientation-only presentation transform for YUV frames processed by MGC.
 *
 * A SurfaceTexture transform also carries the producer's crop and its OES bottom-left
 * origin correction. Those values must not be reused unchanged for an Image/YUV texture:
 * its rows have already been uploaded into a regular GL_TEXTURE_2D. This class keeps only
 * the cardinal rotation/reflection axes, matching Camera-pro's MGC presentation path.
 */
internal class MgcEisPresentationTransform {
    val matrix = FloatArray(16).also(::setIdentityMatrix)
    private var captured = false

    fun updateFromOes(oesMatrix: FloatArray): Boolean {
        if (oesMatrix.size < 16) return false

        val uAlongX = abs(oesMatrix[0]) >= abs(oesMatrix[1])
        val vAlongX = abs(oesMatrix[4]) >= abs(oesMatrix[5])
        val uMagnitude = maxOf(abs(oesMatrix[0]), abs(oesMatrix[1]))
        val vMagnitude = maxOf(abs(oesMatrix[4]), abs(oesMatrix[5]))
        if (uAlongX == vAlongX || uMagnitude < 0.5f || vMagnitude < 0.5f) return false

        setIdentityMatrix(matrix)
        if (!uAlongX) {
            matrix[0] = 0f
            matrix[5] = 0f
            matrix[4] = if (oesMatrix[4] >= 0f) 1f else -1f
            matrix[1] = if (oesMatrix[1] >= 0f) -1f else 1f
            matrix[12] = if (oesMatrix[4] >= 0f) 0f else 1f
            matrix[13] = if (oesMatrix[1] >= 0f) 1f else 0f
        } else {
            matrix[0] = if (oesMatrix[0] >= 0f) 1f else -1f
            matrix[5] = if (oesMatrix[5] >= 0f) -1f else 1f
            matrix[12] = if (oesMatrix[0] >= 0f) 0f else 1f
            matrix[13] = if (oesMatrix[5] >= 0f) 1f else 0f
        }
        captured = true
        return true
    }

    fun reset() {
        setIdentityMatrix(matrix)
        captured = false
    }

    val isCaptured: Boolean get() = captured
}
