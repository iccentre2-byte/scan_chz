package com.tsd.czsetcollector

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal class CameraStillFrame {
    class Shot(image: ImageProxy) {
        val width = image.width
        val height = image.height
        val crop = Rect(image.cropRect)
        val rotation = image.imageInfo.rotationDegrees
        val jpeg = image.planes.single().buffer.duplicate().apply { rewind() }.let { buffer ->
            require(buffer.remaining() in 1..8_000_000) { "Unexpected still image size" }
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
    }

    private var luminance = ByteBuffer.allocateDirect(0)

    fun read(shot: Shot, decoder: CameraFrameDecoder, region: Int): List<CameraDetection> {
        val encoded = shot.jpeg
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "Cannot read the still image size" }
        val sample = generateSequence(1) { it * 2 }.first {
            (options.outWidth.toLong() / it) * (options.outHeight / it) <= 3_500_000
        }
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })) { "Cannot decode the still image" }
        val original = shot.crop
        val scaleX = bitmap.width.toFloat() / shot.width
        val scaleY = bitmap.height.toFloat() / shot.height
        val crop = Rect(
            (original.left * scaleX).roundToInt(), (original.top * scaleY).roundToInt(),
            (original.right * scaleX).roundToInt(), (original.bottom * scaleY).roundToInt(),
        )
        try {
            val size = crop.width() * crop.height()
            require(size > 0)
            if (luminance.capacity() < size) luminance = ByteBuffer.allocateDirect(size)
            check(NativeDataMatrix.copyLuminance(bitmap, luminance, crop.left, crop.top, crop.width(), crop.height()))
        } finally {
            bitmap.recycle()
        }
        val rotation = shot.rotation
        val frame = MatrixFrame(luminance, crop.width(), 1, Rect(0, 0, crop.width(), crop.height()), rotation)
        val rotateAxes = rotation == 90 || rotation == 270
        val ratioX = original.width().toFloat() / crop.width()
        val ratioY = original.height().toFloat() / crop.height()
        return decoder.read(frame, stillRegion = region).onEach { detection ->
            for (i in detection.corners.indices step 2) {
                detection.corners[i] *= if (rotateAxes) ratioY else ratioX
                detection.corners[i + 1] *= if (rotateAxes) ratioX else ratioY
            }
        }
    }
}
