package com.example.fzlook

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Colour and exposure maths with no Android types. Mirrors tools/render.py. */
object ColorMath {
    private val D50_TO_SRGB = doubleArrayOf(
        3.1338561, -1.6168667, -.4906146, -.9787684, 1.9161415, .0334540, .0719453, -.2289914, 1.4052427
    )
    private val D65 = doubleArrayOf(.95047, 1.0, 1.08883)
    private val LIGHT_A = doubleArrayOf(1.09850, 1.0, .35585)

    /**
     * White-balanced camera colour to linear sRGB. Set 1 is calibrated for D65 and set 2 for
     * light A on this phone; [neutral] says where between them the scene's light falls.
     */
    fun cameraToSrgb(
        neutral: DoubleArray, color1: DoubleArray, color2: DoubleArray,
        forward1: DoubleArray, forward2: DoubleArray
    ): FloatArray {
        fun ratio(m: DoubleArray, white: DoubleArray): Double {
            fun row(r: Int) = (0..2).sumOf { m[r * 3 + it] * white[it] }
            return ln(row(0) / row(2))
        }
        val daylight = ratio(color1, D65)
        val tungsten = ratio(color2, LIGHT_A)
        val w = ((ln(neutral[0] / neutral[2]) - tungsten) / (daylight - tungsten)).coerceIn(0.0, 1.0)
        val out = DoubleArray(9)
        for (r in 0..2) for (c in 0..2) for (k in 0..2) {
            out[r * 3 + c] += D50_TO_SRGB[r * 3 + k] *
                (w * forward1[k * 3 + c] + (1 - w) * forward2[k * 3 + c])
        }
        for (r in 0..2) {
            val sum = out[r * 3] + out[r * 3 + 1] + out[r * 3 + 2]
            for (c in 0..2) out[r * 3 + c] /= sum // white stays white
        }
        return FloatArray(9) { out[it].toFloat() }
    }

    data class Burst(val iso: Int, val exposureNs: Long, val frames: Int)

    /**
     * Settings for each frame of a burst, given what the phone metered for a single photo.
     * One stop darker, by ISO where possible, so bright areas survive; the engine brightens
     * the merged result again. Slow shutters are shortened, because several short frames
     * collect as much light with less blur.
     */
    fun planBurst(iso: Int, exposureNs: Long, minIso: Int, maxIso: Int, minNs: Long): Burst {
        val light = iso.toDouble() * exposureNs / 2
        var time = minOf(exposureNs, 1_000_000_000L / 30)
        if (light / time > maxIso) time = minOf((light / maxIso).toLong(), 1_000_000_000L / 12)
        if (light / time < minIso) time = maxOf((light / minIso).toLong(), minNs)
        val each = (light / time).roundToInt().coerceIn(minIso, maxIso)
        return Burst(each, time, if (each <= 100) 4 else if (each <= 400) 6 else 8)
    }

    /** ISO an FZ55 would have used. It holds 1/34 s and raises ISO; flash keeps ISO low. */
    fun virtualIso(phoneIso: Int, seconds: Double, flash: Boolean, aperture: Float = 1.8f): Float =
        (phoneIso * seconds * 34 * (3.9 / aperture).pow(2)).toFloat().coerceIn(100f, if (flash) 400f else 3200f)

    /** What the camera sees as neutral under light of [kelvin]: red and blue relative to green. */
    fun neutralFor(kelvin: Int, color1: DoubleArray, color2: DoubleArray): DoubleArray {
        val t = 1000.0 / kelvin
        // Colour of a glowing body (Kim et al. 2002), good from 1667 K up.
        val x = if (kelvin <= 4000) -.2661239 * t * t * t - .2343589 * t * t + .8776956 * t + .179910
        else -3.0258469 * t * t * t + 2.1070379 * t * t + .2226347 * t + .240390
        val y = when {
            kelvin <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - .20219683
            kelvin <= 4000 -> -.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - .16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - .37001483
        }
        val white = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val w = ((1.0 / kelvin - 1 / 2856.0) / (1 / 6504.0 - 1 / 2856.0)).coerceIn(0.0, 1.0)
        val seen = DoubleArray(3) { r -> (0..2).sumOf { (w * color1[r * 3 + it] + (1 - w) * color2[r * 3 + it]) * white[it] } }
        return DoubleArray(3) { seen[it] / seen[1] }
    }

    /** The white balance setting whose neutral has this red to blue ratio. */
    fun kelvinFor(redToBlue: Double, color1: DoubleArray, color2: DoubleArray): Int = Steps.kelvin.minBy {
        val n = neutralFor(it, color1, color2)
        abs(ln(n[0] / n[2]) - ln(redToBlue))
    }

    /**
     * How bright a preview looks, in stops from an ordinary photo. [pixels] are ARGB. The centre
     * counts more, exactly as in the engine. The constants come from measuring finished photos:
     * the look engine at its usual target gives -2.92, and each stop of light moves that by 1.33.
     */
    fun stopsOf(pixels: IntArray, width: Int, height: Int): Float {
        var sum = 0.0
        var weights = 0.0
        for (y in 0 until height) for (x in 0 until width) {
            val p = pixels[y * width + x]
            val v = (.299 * (p shr 16 and 255) + .587 * (p shr 8 and 255) + .114 * (p and 255)) / 255
            val dx = 2 * (x + .5) / width - 1
            val dy = 2 * (y + .5) / height - 1
            val weight = 1.4 - .5 * (dx * dx + dy * dy)
            sum += weight * log2(v.pow(2.2) + .002)
            weights += weight
        }
        return ((sum / weights + 2.92) / 1.33).toFloat()
    }

    /** Average brightness the engine should give a photo so that it matches such a preview. */
    fun targetFor(stops: Float): Float = (.18 * 2.0.pow(stops.toDouble())).toFloat().coerceIn(.015f, .5f)

    /**
     * One step of the app's own light meter. It works from the light the measured frame really had,
     * not from the latest setting, so a preview that answers late cannot make it swing.
     */
    fun nextLight(current: Double, frameLight: Double, stops: Float, ev: Float): Double {
        val off = (stops - ev).coerceIn(-4f, 4f)
        if (abs(off) < .12f) return current
        return sqrt(current * frameLight * 2.0.pow(-off.toDouble()))
    }

    /** Slow shutters would make the preview crawl, so it shows the same light at a higher ISO. */
    fun previewExposure(iso: Int, exposureNs: Long, maxIso: Int): Pair<Int, Long> {
        val light = iso.toDouble() * exposureNs
        var time = minOf(exposureNs, 1_000_000_000L / 15)
        if (light / time > maxIso) time = minOf((light / maxIso).toLong(), 100_000_000L)
        return (light / time).coerceAtMost(maxIso.toDouble()).roundToInt() to time
    }

    /** Splits an exposure the sensor cannot do in one go into (frames, length of each). */
    fun splitExposure(exposureNs: Long, longestNs: Long): Pair<Int, Long> {
        val frames = ((exposureNs + longestNs - 1) / longestNs).toInt().coerceAtLeast(1)
        return frames to exposureNs / frames
    }
}

/** The settings the Pro dials offer, in third stops like other cameras. */
object Steps {
    val iso = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200)

    private val fractions = listOf(
        12000, 10000, 8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250,
        200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4
    )
    private val tenths = listOf(3, 4, 5, 6, 8, 10, 13, 16, 20, 25, 32, 40, 50, 60, 80, 100, 130, 150, 200, 250, 300)
    val shutterNs = fractions.map { 1_000_000_000L / it } + tenths.map { it * 100_000_000L }

    val kelvin = (2300..10000 step 100).toList()

    /** Focus in dioptres (1 / metres), from far away to the closest the lens can do. */
    fun focus(closest: Float) = (0..60).map { closest * it / 60 }

    /** Position of the step closest to [value], by ratio. */
    fun nearest(steps: List<Double>, value: Double) =
        steps.indices.minByOrNull { abs(ln((steps[it] + 1e-3) / (value + 1e-3))) } ?: 0

    fun shutterName(ns: Long): String {
        val seconds = ns / 1e9
        val whole = (seconds * 10).roundToInt() % 10 == 0
        return when {
            seconds <= 0 -> "-"
            seconds < .29 -> "1/${(1 / seconds).roundToInt()}"
            else -> if (whole) "${seconds.roundToInt()}s" else "${(seconds * 10).roundToInt() / 10.0}s"
        }
    }

    fun focusName(dioptres: Float): String = when {
        dioptres < .05f -> "\u221E"
        dioptres < 1f -> "${(10 / dioptres).roundToInt() / 10.0}m"
        else -> "${(100 / dioptres).roundToInt()}cm"
    }
}
