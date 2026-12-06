package com.tsd.czsetcollector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraZoomTests {
    private fun code(x: Float, y: Float, radius: Float) = CameraDetection(floatArrayOf(
        x - radius, y - radius, x + radius, y - radius,
        x + radius, y + radius, x - radius, y + radius,
    ), null)

    @Test
    fun tinyCenteredCodeCanZoomWithinDeviceLimit() {
        val target = code(500f, 350f, 16f)
        assertEquals(1.8f, cameraZoomForCode(listOf(target), target.span, 1000f, 700f, 1f, 1.8f)!!, .001f)
    }

    @Test
    fun preservesAnotherLabelNearEdge() {
        val target = code(500f, 350f, 16f)
        val outer = code(890f, 350f, 12f)
        assertNull(cameraZoomForCode(listOf(target, outer), target.span, 1000f, 700f, 1f, 4f))
    }

    @Test
    fun ignoresMinorAdjustmentToAnAlreadyLargeCode() {
        val target = code(500f, 350f, 50f)
        assertNull(cameraZoomForCode(listOf(target), target.span, 1000f, 700f, 1.4f, 4f))
    }
}
