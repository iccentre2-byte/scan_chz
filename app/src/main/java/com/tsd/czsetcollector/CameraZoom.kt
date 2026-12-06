package com.tsd.czsetcollector

import kotlin.math.abs

internal fun cameraZoomForCode(
    visible: List<CameraDetection>,
    span: Float,
    width: Float,
    height: Float,
    current: Float,
    max: Float,
): Float? {
    if (span <= 0f || visible.isEmpty()) return null
    val desired = minOf(width, height) * .15f / span
    // The sensor zooms around the frame center. Leave a margin around every visible
    // code so that the camera can keep reading the whole group after the zoom.
    var outer = 0f
    for (detection in visible) {
        for (i in detection.corners.indices step 2) {
            outer = maxOf(outer, abs(detection.corners[i] / width - .5f),
                abs(detection.corners[i + 1] / height - .5f))
        }
    }
    val proposed = minOf(current * desired, current * .44f / outer, max, 2f)
    return proposed.takeIf { it >= current * 1.12f }
}
