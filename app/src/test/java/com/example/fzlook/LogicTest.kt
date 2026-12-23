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
    }

    /** Every shutter step reads like a camera's, and long ones split into parts the sensor allows. */
    @Test fun shutterSteps() {
        val names = Steps.shutterNs.map(Steps::shutterName)
        assertEquals(names.size, names.toSet().size)
        assertEquals(listOf("1/12000", "1/4", "0.3s", "1s", "1.3s", "30s"), listOf(0, 35, 36, 41, 42, names.lastIndex).map(names::get))
        assertEquals(1 to 100_000_000L, ColorMath.splitExposure(100_000_000L, 146_700_000L))
        val (frames, each) = ColorMath.splitExposure(30_000_000_000L, 146_700_000L)
        assertEquals(205, frames)
        assertEquals(30e9, frames * each.toDouble(), 1e3)
        for (i in 1 until Steps.shutterNs.size) {
            val ratio = Steps.shutterNs[i].toDouble() / Steps.shutterNs[i - 1]
            assertEquals("step $i", 1.26, ratio, .13) // a third of a stop, give or take the usual rounding
        }
    }

    @Test fun kelvinToNeutral() {
        val c1 = doubleArrayOf(.678711, -.164063, -.0810547, -.393555, 1.19336, .166016, -.101563, .268555, .454102)
        val c2 = doubleArrayOf(1.28027, -.634766, .041992, -.348633, 1.23633, .411133, -.0625, .203125, .606445)
        val all = Steps.kelvin.map { ColorMath.neutralFor(it, c1, c2) }
        // Warmer light has more red and less blue, all the way along the dial.
        for (i in 1 until all.size) {
            assertEquals("red at ${Steps.kelvin[i]}", true, all[i][0] < all[i - 1][0])
            assertEquals("blue at ${Steps.kelvin[i]}", true, all[i][2] > all[i - 1][2])
        }
        // D65 daylight (.95047, 1, 1.08883) through c1 is exactly .393 and .666. A glowing body
        // at 6500 K is slightly pinker than daylight.
        val day = ColorMath.neutralFor(6500, c1, c2)
        assertEquals(.393, day[0], .02)
        assertEquals(.666, day[2], .02)
    }

    @Test fun whiteBalanceGuessFindsItsWayBack() {
        val c1 = doubleArrayOf(.678711, -.164063, -.0810547, -.393555, 1.19336, .166016, -.101563, .268555, .454102)
        val c2 = doubleArrayOf(1.28027, -.634766, .041992, -.348633, 1.23633, .411133, -.0625, .203125, .606445)
        for (k in listOf(2300, 3200, 5500, 9000)) ColorMath.neutralFor(k, c1, c2).let {
            assertEquals(k, ColorMath.kelvinFor(it[0] / it[2], c1, c2))
        }
    }

    /** The light meter settles without swinging, even if the preview answers late and exaggerates. */
    @Test fun meterSettles() {
        for (late in 0..4) for (slope in listOf(1.0, 1.3)) {
            val scene = 1e9 // light that looks right
            var light = scene * 8 // starts 3 stops too bright
            val frames = ArrayDeque(List(late + 1) { light })
            var lowest = 9.0
            repeat(40) {
                val seen = frames.removeFirst()
                val stops = Math.log(seen / scene) / Math.log(2.0) * slope
                light = ColorMath.nextLight(light, seen, stops.toFloat(), 0f)
                frames.addLast(light)
                lowest = minOf(lowest, Math.log(light / scene) / Math.log(2.0))
            }
            val left = Math.log(light / scene) / Math.log(2.0)
            assertEquals("late $late, slope $slope", 0.0, left, .15)
            assertEquals("overshoot, late $late, slope $slope: $lowest", true, lowest > -1.0)
        }
    }

    @Test fun previewShowsTheLightOfSlowShutters() {
        assertEquals(100 to 10_000_000L, ColorMath.previewExposure(100, 10_000_000L, 3200))
        val (iso, ns) = ColorMath.previewExposure(100, 1_000_000_000L, 3200)
        assertEquals(1e11, iso.toDouble() * ns, 1e9)
        assertEquals(3200 to 100_000_000L, ColorMath.previewExposure(100, 30_000_000_000L, 3200)) // all it can do
    }

    /** Grey levels whose brightness was measured on finished photos (see the design notes). */
    @Test fun photoBrightnessFollowsThePreview() {
        fun grey(v: Int) = IntArray(12) { 0xFF shl 24 or (v shl 16) or (v shl 8) or v }
        val usual = ColorMath.stopsOf(grey(101), 3, 4)
        assertEquals(0f, usual, .05f)
        assertEquals(.18f, ColorMath.targetFor(usual), .01f)
        assertEquals(true, ColorMath.targetFor(ColorMath.stopsOf(grey(50), 3, 4)) < .08f)
        assertEquals(.5f, ColorMath.targetFor(ColorMath.stopsOf(grey(255), 3, 4)), 0f)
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
            Shot("a", 8, 4, intArrayOf(1, 0, 2, 1), floatArrayOf(64f, .5f), 6, 12345678901L, 400, 29_000_000L, 50, true, true, 2.2f, raw)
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
            assertEquals(2.2f, back.aperture, 0f)
            assertEquals(raw.apply { rewind() }, back.raw)
            // A shot left behind by version 2: 21 numbers, no aperture.
            java.io.DataOutputStream(file.outputStream()).use { out ->
                out.writeInt(2); out.writeUTF("old"); out.writeInt(2); out.writeInt(2)
                repeat(4) { out.writeInt(1) }
                out.writeInt(21); repeat(21) { out.writeFloat(if (it == 19) 2f else 0f) }
                out.writeInt(1); out.writeLong(1); out.writeInt(100); out.writeLong(1); out.writeInt(56)
                out.writeBoolean(false); out.writeBoolean(false); out.write(ByteArray(8))
            }
            Shot.readFrom(file).let {
                assertEquals(26, it.params.size)
                assertEquals(26.8f / 56, it.params[19], 1e-4f)
                assertEquals(1.8f, it.aperture, 0f)
            }
            file.writeBytes(file.readBytes().dropLast(3).toByteArray())
            assertThrows(java.io.IOException::class.java) { Shot.readFrom(file) }
        } finally {
            file.delete()
        }
    }
}
