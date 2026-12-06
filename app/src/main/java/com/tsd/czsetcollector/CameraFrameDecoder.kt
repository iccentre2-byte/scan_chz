package com.tsd.czsetcollector

import android.graphics.Rect
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import zxingcpp.BarcodeReader

internal class CameraFrameDecoder {
    private val reader = newReader(true)
    private val detailReader = newReader(false)
    private var regionIndex = 0

    fun read(image: ImageProxy): List<CameraDetection> {
        val full = Rect(image.cropRect)
        val detections = read(image, reader).toMutableList()
        if (detections.count { it.decodedKey != null } >= 12 || full.width() < 320 || full.height() < 320) return detections

        // Advance through overlapping crops, checking the centre and every quadrant without
        // holding up the preview for five additional full passes on any one frame.
        val index = regionIndex
        regionIndex = (regionIndex + 1) % 10
        val unread = detections.filter { it.decodedKey == null }
        val candidate = if (index % 2 == 1 && unread.isNotEmpty()) unread[(index / 2) % unread.size] else null
        val crop = if (candidate == null) scanRegion(full, index / 2) else candidateRegion(full, candidate, image.imageInfo.rotationDegrees)
        val (dx, dy) = rotatedCropOffset(full.left, full.top, full.right, full.bottom,
            crop.left, crop.top, crop.right, crop.bottom, image.imageInfo.rotationDegrees)
        image.setCropRect(crop)
        try {
            for (candidate in read(image, detailReader)) {
                for (i in candidate.corners.indices step 2) {
                    candidate.corners[i] += dx.toFloat()
                    candidate.corners[i + 1] += dy.toFloat()
                }
                val match = detections.indexOfFirst { it.samePlaceAs(candidate) }
                if (match < 0) detections.add(candidate)
                else if (detections[match].decodedKey == null && candidate.decodedKey != null) detections[match] = candidate
            }
        } finally {
            image.setCropRect(full)
        }
        return detections
    }

    private fun scanRegion(full: Rect, index: Int): Rect {
        val width = full.width() * 2 / 3
        val height = full.height() * 2 / 3
        val left = if (index == 0) full.centerX() - width / 2 else if (index % 2 == 1) full.left else full.right - width
        val top = if (index == 0) full.centerY() - height / 2 else if (index < 3) full.top else full.bottom - height
        return Rect(left, top, left + width, top + height)
    }

    private fun candidateRegion(full: Rect, candidate: CameraDetection, rotation: Int): Rect {
        val x = candidate.centerX.toInt()
        val y = candidate.centerY.toInt()
        val (rawX, rawY) = when (rotation) {
            90 -> (full.left + y) to (full.bottom - x)
            180 -> (full.right - x) to (full.bottom - y)
            270 -> (full.right - y) to (full.top + x)
            else -> (full.left + x) to (full.top + y)
        }
        val side = (candidate.span * 4).toInt().coerceIn(240, minOf(full.width(), full.height()))
        val left = (rawX - side / 2).coerceIn(full.left, full.right - side)
        val top = (rawY - side / 2).coerceIn(full.top, full.bottom - side)
        return Rect(left, top, left + side, top + side)
    }

    private fun read(image: ImageProxy, decoder: BarcodeReader) = decoder.read(image).mapNotNull { result ->
        val p = result.position
        val corners = floatArrayOf(p.topLeft.x.toFloat(), p.topLeft.y.toFloat(), p.topRight.x.toFloat(),
            p.topRight.y.toFloat(), p.bottomRight.x.toFloat(), p.bottomRight.y.toFloat(),
            p.bottomLeft.x.toFloat(), p.bottomLeft.y.toFloat())
        if (corners[0] == corners[4] && corners[1] == corners[5]) return@mapNotNull null
        val decoded = result.bytes?.takeIf { result.error == null && it.isNotEmpty() }
            ?.toString(Charsets.ISO_8859_1)?.trimStart('\u001d')
        CameraDetection(corners, decoded)
    }

    private fun CameraDetection.samePlaceAs(other: CameraDetection): Boolean {
        if (decodedKey != null && other.decodedKey != null && decodedKey != other.decodedKey) return false
        val reach = (minOf(span, other.span) / 3).coerceAtLeast(5f)
        return abs(centerX - other.centerX) < reach && abs(centerY - other.centerY) < reach
    }

    private fun newReader(downscale: Boolean) = BarcodeReader(BarcodeReader.Options(
        formats = setOf(BarcodeReader.Format.DATA_MATRIX),
        tryHarder = true,
        tryRotate = true,
        tryInvert = true,
        tryDownscale = downscale,
        maxNumberOfSymbols = 96,
        returnErrors = true,
    ))
}

internal fun rotatedCropOffset(left: Int, top: Int, right: Int, bottom: Int,
    cropLeft: Int, cropTop: Int, cropRight: Int, cropBottom: Int, rotation: Int): Pair<Int, Int> = when (rotation) {
    0 -> (cropLeft - left) to (cropTop - top)
    90 -> (bottom - cropBottom) to (cropLeft - left)
    180 -> (right - cropRight) to (bottom - cropBottom)
    270 -> (cropTop - top) to (right - cropRight)
    else -> error("Unexpected camera rotation: $rotation")
}
