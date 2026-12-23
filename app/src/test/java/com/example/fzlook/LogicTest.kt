package com.example.fzlook

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LogicTest {
    /** Inputs are from a real DNG off the phone; the expected matrix is from tools/render.py. */
    @Test fun colourMatrixMatchesDesktopTool() {
        val m = ColorMath.cameraToSrgb(
            doubleArrayOf(0.52832, 1.0, 0.532227),
            doubleArrayOf(0.678711, -0.164062, -0.0810547, -0.393555, 1.19336, 0.166016, -0.101562, 0.268555, 0.454102),
            doubleArrayOf(1.28027, -0.634766, 0.0419922, -0.348633, 1.23633, 0.411133, -0.0625, 0.203125, 0.606445),
            doubleArrayOf(0.665039, 0.226562, 0.0722656, 0.22168, 0.972656, -0.194336, 0.0117188, -0.389648, 1.20312),
            doubleArrayOf(0.609375, 0.295898, 0.0585938, 0.137695, 1.07227, -0.209961, 0.0371094, -0.78125, 1.56934)
        )
        assertArrayEquals(doubleArrayOf(1.70191, -0.575307, -0.126604, -0.266821, 1.67122, -0.404396, 0.0333942, -0.975452, 1.94206).map { it.toFloat() }.toFloatArray(), m, 1e-3f)
        for (row in 0..2) assertEquals(1f, m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2], 1e-5f)
    }

    @Test fun isoConversion() {
        assertEquals(100f, ColorMath.virtualIso(50, 1.0 / 1000, false), 0f)
        assertEquals(469f, ColorMath.virtualIso(100, 1.0 / 34, false), 1f)
        assertEquals(3200f, ColorMath.virtualIso(1600, .1, false), 0f)
        assertEquals(400f, ColorMath.virtualIso(1600, .1, true), 0f)
        assertEquals(50, ColorMath.phoneIsoFor(100, 50, 3200)) // the phone cannot go lower
        assertEquals(682, ColorMath.phoneIsoFor(3200, 50, 3200))
    }

    @Test fun burstPlan() {
        fun plan(iso: Int, seconds: Double) = ColorMath.planBurst(iso, (seconds * 1e9).toLong(), 50, 3200, 57_508)
        // Bright sun, ISO already lowest: one stop darker by a shorter shutter.
        plan(50, 1 / 1000.0).let { assertEquals(50, it.iso); assertEquals(500_000L, it.exposureNs); assertEquals(4, it.frames) }
        // Indoors: the darker frame comes from ISO alone, so no light is lost.
        plan(400, 1 / 60.0).let { assertEquals(200, it.iso); assertEquals(16_666_666L, it.exposureNs); assertEquals(6, it.frames) }
        // Dim: the slow shutter becomes 1/30 s.
        plan(1223, 1 / 13.0).let { assertEquals(33_333_333L, it.exposureNs); assertEquals(1411, it.iso); assertEquals(8, it.frames) }
        // Very dark: ISO is at its limit, so the shutter may slow down again, to 1/12 s at most.
        plan(3200, .146).let { assertEquals(3200, it.iso); assertEquals(73_000_000L, it.exposureNs) }
    }

    @Test fun shotSurvivesSavingAndRejectsCutFiles() {
        val raw = ByteBuffer.allocateDirect(8 * 4 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until 32) raw.putShort(i * 2, (i * 31).toShort())
        val file = File.createTempFile("shot", null)
        try {
            Shot("a", 8, 4, intArrayOf(1, 0, 2, 1), floatArrayOf(64f, .5f), 6, 12345678901L, 400, 29_000_000L, 50, true, true, raw)
                .writeTo(file)
            val back = Shot.readFrom(file)
            assertEquals("a", back.name)
            assertArrayEquals(floatArrayOf(64f, .5f), back.params, 0f)
            assertArrayEquals(intArrayOf(1, 0, 2, 1), back.cfa)
            assertEquals(12345678901L, back.takenAt)
            assertEquals(29_000_000L, back.exposureNs)
            assertEquals(50, back.equivalentMm)
            assertEquals(true, back.flash)
            assertEquals(true, back.dateStamp)
            assertEquals(raw.apply { rewind() }, back.raw)
            file.writeBytes(file.readBytes().dropLast(3).toByteArray())
            assertThrows(java.io.IOException::class.java) { Shot.readFrom(file) }
        } finally {
            file.delete()
        }
    }
}
