package com.tsd.czsetcollector

import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs

internal data class NativeMatrixResult(val corners: FloatArray, val bytes: ByteArray?)

/** Native ZXing reads the Y plane in place, including the original GS1 separator bytes. */
internal object NativeDataMatrix {
    init { System.loadLibrary("chz_datamatrix") }

    fun read(image: ImageProxy, crop: Rect, detail: Boolean): List<CameraDetection> {
        val plane = image.planes[0]
        return readWindow(plane.buffer, plane.rowStride, plane.pixelStride, crop.left, crop.top, crop.width(), crop.height(),
            image.imageInfo.rotationDegrees, detail).mapNotNull { result ->
            val points = result.corners
            if (points[0] == points[4] && points[1] == points[5]) null
            else CameraDetection(points, decodedText(result.bytes))
        }
    }

    fun refine(image: ImageProxy, crop: Rect, candidate: CameraDetection): CameraDetection? {
        val points = candidate.corners
        val area = abs((points[4] - points[0]) * (points[7] - points[3]) -
            (points[5] - points[1]) * (points[6] - points[2])) / 2
        if (area < 64f) return null
        val normalization = Matrix()
        // Must match PATCH_SIZE/BORDER in camera_decoder.cpp.
        val square = floatArrayOf(16f, 16f, 239f, 16f, 239f, 239f, 16f, 239f)
        if (!normalization.setPolyToPoly(square, 0, points, 0, 4)) return null
        val mapping = FloatArray(9).also(normalization::getValues)
        val plane = image.planes[0]
        val bytes = readRectified(plane.buffer, plane.rowStride, plane.pixelStride, crop.left, crop.top, crop.width(), crop.height(),
            image.imageInfo.rotationDegrees, mapping)
        val text = decodedText(bytes) ?: return null
        return candidate.copy(decodedKey = text)
    }

    private fun decodedText(bytes: ByteArray?) = bytes?.toString(Charsets.ISO_8859_1)?.trimStart('\u001d')

    private external fun readWindow(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, left: Int, top: Int,
        width: Int, height: Int, rotation: Int, detail: Boolean): Array<NativeMatrixResult>

    private external fun readRectified(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, left: Int, top: Int,
        width: Int, height: Int, rotation: Int, mapping: FloatArray): ByteArray?
}
