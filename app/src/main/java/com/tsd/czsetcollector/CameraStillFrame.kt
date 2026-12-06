package com.tsd.czsetcollector

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal class CameraStillFrame {
    private var luminance = ByteBuffer.allocateDirect(0)

    fun read(image: ImageProxy, decoder: CameraFrameDecoder): List<CameraDetection> {
        val jpeg = image.planes.single().buffer.duplicate().apply { rewind() }
        val encoded = ByteArray(jpeg.remaining()).also { jpeg.get(it) }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "Cannot read the still image size" }
        val sample = generateSequence(1) { it * 2 }.first {
            (options.outWidth.toLong() / it) * (options.outHeight / it) <= 13_000_000
        }
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        })) { "Cannot decode the still image" }
        val original = image.cropRect
        val scaleX = bitmap.width.toFloat() / image.width
        val scaleY = bitmap.height.toFloat() / image.height
        val crop = Rect(
            (original.left * scaleX).roundToInt(), (original.top * scaleY).roundToInt(),
            (original.right * scaleX).roundToInt(), (original.bottom * scaleY).roundToInt(),
        )
        try {
            val size = crop.width() * crop.height()
            require(size > 0)
            if (luminance.capacity() < size) luminance = ByteBuffer.allocateDirect(size)
            luminance.clear()
            val colors = IntArray(crop.width())
            val gray = ByteArray(crop.width())
            for (y in crop.top until crop.bottom) {
                bitmap.getPixels(colors, 0, crop.width(), crop.left, y, crop.width(), 1)
                for (x in colors.indices) {
                    val rgb = colors[x]
                    gray[x] = ((77 * (rgb shr 16 and 255) + 150 * (rgb shr 8 and 255) +
                        29 * (rgb and 255) + 128) shr 8).toByte()
                }
                luminance.put(gray)
            }
        } finally {
            bitmap.recycle()
        }
        val rotation = image.imageInfo.rotationDegrees
        val frame = MatrixFrame(luminance, crop.width(), 1, Rect(0, 0, crop.width(), crop.height()), rotation)
        val rotateAxes = rotation == 90 || rotation == 270
        val ratioX = original.width().toFloat() / crop.width()
        val ratioY = original.height().toFloat() / crop.height()
        return decoder.read(frame, still = true).onEach { detection ->
            for (i in detection.corners.indices step 2) {
                detection.corners[i] *= if (rotateAxes) ratioY else ratioX
                detection.corners[i + 1] *= if (rotateAxes) ratioX else ratioY
            }
        }
    }
}
