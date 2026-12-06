package com.tsd.czsetcollector

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

internal data class CameraDetection(
    val corners: FloatArray,
    val decodedKey: String?,
    val state: CameraCodeState = CameraCodeState.UNREAD,
) {
    val centerX get() = (corners[0] + corners[2] + corners[4] + corners[6]) * .25f
    val centerY get() = (corners[1] + corners[3] + corners[5] + corners[7]) * .25f
    val span get() = maxOf(abs(corners[0] - corners[4]), abs(corners[1] - corners[5]),
        abs(corners[2] - corners[6]), abs(corners[3] - corners[7]))
}

class CameraCodeOverlay(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private data class Marker(var detection: CameraDetection, val firstSeen: Long, var lastSeen: Long)

    private val markers = mutableListOf<Marker>()
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val outline = Path()
    private val green = Color.rgb(90, 248, 143)
    private val yellow = Color.rgb(255, 213, 72)
    private val red = Color.rgb(255, 107, 113)

    internal fun update(detections: List<CameraDetection>) {
        val now = SystemClock.elapsedRealtime()
        markers.removeAll { now - it.lastSeen >= 450 }
        val unmatched = markers.toMutableList()
        for (detection in detections) {
            val match = unmatched.firstOrNull { marker ->
                val previous = marker.detection
                val sameCode = previous.decodedKey == null || detection.decodedKey == null ||
                    previous.decodedKey == detection.decodedKey
                val reach = maxOf(12f * density, abs(previous.corners[0] - previous.corners[2]) / 2f)
                sameCode && abs(previous.corners[0] - detection.corners[0]) <= reach &&
                    abs(previous.corners[1] - detection.corners[1]) <= reach
            }
            if (match == null) {
                markers.add(Marker(detection, now, now))
            } else {
                unmatched.remove(match)
                val old = match.detection
                val corners = FloatArray(8) { i -> old.corners[i] * .25f + detection.corners[i] * .75f }
                match.detection = if (detection.state == CameraCodeState.UNREAD && old.state != CameraCodeState.UNREAD) {
                    old.copy(corners = corners)
                } else detection.copy(corners = corners)
                match.lastSeen = now
            }
        }
        invalidate()
    }

    internal fun clear() {
        markers.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.elapsedRealtime()
        markers.removeAll { now - it.lastSeen >= 450 }
        for (marker in markers) {
            val detection = marker.detection
            val color = when (detection.state) {
                CameraCodeState.READ -> green
                CameraCodeState.REJECTED -> red
                CameraCodeState.UNREAD -> if (now - marker.firstSeen < 180) Color.WHITE else yellow
            }
            val corners = detection.corners
            outline.reset()
            outline.moveTo(corners[0], corners[1])
            for (i in 2 until corners.size step 2) outline.lineTo(corners[i], corners[i + 1])
            outline.close()
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.alpha = 44
            canvas.drawPath(outline, paint)
            paint.style = Paint.Style.STROKE
            paint.alpha = 225
            canvas.drawPath(outline, paint)
        }
        if (markers.isNotEmpty()) postInvalidateDelayed(90)
    }
}
