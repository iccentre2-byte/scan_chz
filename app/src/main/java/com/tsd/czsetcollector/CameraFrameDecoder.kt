package com.tsd.czsetcollector

import android.graphics.Rect
import kotlin.math.abs

internal class CameraFrameDecoder {
    private val reader = NativeDataMatrix
    private var regionIndex = 0

    fun read(frame: MatrixFrame, still: Boolean = false,
             onFullFrame: ((List<CameraDetection>) -> Unit)? = null): List<CameraDetection> {
        val full = frame.crop
        val detections = reader.read(frame, full, detail = false).toMutableList()
        onFullFrame?.invoke(detections)
        if (full.width() < 320 || full.height() < 320) return detections
        if (still) {
            detections.indices.filter { detections[it].decodedKey == null }.take(3).forEach { index ->
                reader.refine(frame, full, detections[index])?.let { detections[index] = it }
            }
            for (offset in 0..1) {
                val crop = scanRegion(full, (regionIndex + offset) % 5)
                mergeRegion(frame, crop, detections)
            }
            regionIndex = (regionIndex + 2) % 5
            return detections
        }

        // Advance through overlapping crops, checking the centre and every quadrant without
        // holding up the preview for five additional full passes on any one frame.
        val index = regionIndex
        regionIndex = (regionIndex + 1) % 10
        val unread = detections.filter { it.decodedKey == null }
        val candidate = if (index % 2 == 1 && unread.isNotEmpty()) unread[(index / 2) % unread.size] else null
        if (candidate != null) {
            reader.refine(frame, full, candidate)?.let { recovered ->
                detections[detections.indexOf(candidate)] = recovered
                return detections
            }
        }
        val crop = if (candidate == null) scanRegion(full, index / 2) else candidateRegion(full, candidate, frame.rotation)
        mergeRegion(frame, crop, detections)
        return detections
    }

    private fun mergeRegion(frame: MatrixFrame, crop: Rect, detections: MutableList<CameraDetection>) {
        val full = frame.crop
        val (dx, dy) = rotatedCropOffset(full.left, full.top, full.right, full.bottom,
            crop.left, crop.top, crop.right, crop.bottom, frame.rotation)
        for (detail in reader.read(frame, crop, detail = true)) {
            for (i in detail.corners.indices step 2) {
                detail.corners[i] += dx.toFloat()
                detail.corners[i + 1] += dy.toFloat()
            }
            val match = detections.indexOfFirst { it.samePlaceAs(detail) }
            if (match < 0) detections.add(detail)
            else if (detections[match].decodedKey == null && detail.decodedKey != null) detections[match] = detail
        }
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

    private fun CameraDetection.samePlaceAs(other: CameraDetection): Boolean {
        if (decodedKey != null && other.decodedKey != null && decodedKey != other.decodedKey) return false
        val reach = (minOf(span, other.span) / 3).coerceAtLeast(5f)
        return abs(centerX - other.centerX) < reach && abs(centerY - other.centerY) < reach
    }

}

internal fun rotatedCropOffset(left: Int, top: Int, right: Int, bottom: Int,
    cropLeft: Int, cropTop: Int, cropRight: Int, cropBottom: Int, rotation: Int): Pair<Int, Int> = when (rotation) {
    0 -> (cropLeft - left) to (cropTop - top)
    90 -> (bottom - cropBottom) to (cropLeft - left)
    180 -> (right - cropRight) to (bottom - cropBottom)
    270 -> (cropTop - top) to (right - cropRight)
    else -> error("Unexpected camera rotation: $rotation")
}
