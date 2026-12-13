package com.tsd.czsetcollector

import android.graphics.Matrix
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs

internal data class NativeMatrixResult(val corners: FloatArray, val bytes: ByteArray?)

internal data class MatrixFrame(
    val pixels: ByteBuffer,
    val rowStride: Int,
    val pixelStride: Int,
    val crop: Rect,
    val rotation: Int,
) {
    constructor(image: ImageProxy) : this(
        image.planes[0].buffer, image.planes[0].rowStride, image.planes[0].pixelStride,
        Rect(image.cropRect), image.imageInfo.rotationDegrees,
    )
}

/** Native ZXing reads the Y plane in place, including the original GS1 separator bytes. */
internal object NativeDataMatrix {
    init { System.loadLibrary("chz_datamatrix") }

    fun read(frame: MatrixFrame, crop: Rect, detail: Boolean, profileFormats: Boolean): List<CameraDetection> {
        return readWindow(frame.pixels, frame.rowStride, frame.pixelStride, crop.left, crop.top, crop.width(), crop.height(),
            frame.rotation, detail, profileFormats).mapNotNull { result ->
            val points = result.corners
            if (points[0] == points[4] && points[1] == points[5]) null
            else CameraDetection(points, decodedText(result.bytes))
        }
    }

    fun refine(frame: MatrixFrame, crop: Rect, candidate: CameraDetection): CameraDetection? {
        val points = candidate.corners
        val area = abs((points[4] - points[0]) * (points[7] - points[3]) -
            (points[5] - points[1]) * (points[6] - points[2])) / 2
        if (area < 64f) return null
        val normalization = Matrix()
        // Must match PATCH_SIZE/BORDER in camera_decoder.cpp.
        val square = floatArrayOf(16f, 16f, 239f, 16f, 239f, 239f, 16f, 239f)
        if (!normalization.setPolyToPoly(square, 0, points, 0, 4)) return null
        val mapping = FloatArray(9).also(normalization::getValues)
        val bytes = readRectified(frame.pixels, frame.rowStride, frame.pixelStride, crop.left, crop.top, crop.width(), crop.height(),
            frame.rotation, mapping)
        val text = decodedText(bytes) ?: return null
        return candidate.copy(decodedKey = text)
    }

    private fun decodedText(bytes: ByteArray?) = bytes?.toString(Charsets.ISO_8859_1)?.trimStart('\u001d')

    external fun copyLuminance(bitmap: Bitmap, buffer: ByteBuffer, left: Int, top: Int, width: Int, height: Int): Boolean

    private external fun readWindow(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, left: Int, top: Int,
        width: Int, height: Int, rotation: Int, detail: Boolean, profileFormats: Boolean): Array<NativeMatrixResult>

    private external fun readRectified(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, left: Int, top: Int,
        width: Int, height: Int, rotation: Int, mapping: FloatArray): ByteArray?
}
