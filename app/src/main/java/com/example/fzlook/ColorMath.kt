package com.example.fzlook

import kotlin.math.ln
import kotlin.math.roundToInt

/** Colour and exposure maths with no Android types. Mirrors tools/render.py. */
object ColorMath {
    private val D50_TO_SRGB = doubleArrayOf(
        3.1338561, -1.6168667, -.4906146, -.9787684, 1.9161415, .0334540, .0719453, -.2289914, 1.4052427
    )
    private val D65 = doubleArrayOf(.95047, 1.0, 1.08883)
    private val LIGHT_A = doubleArrayOf(1.09850, 1.0, .35585)

    /** The FZ55's widest aperture lets in this much less light than the phone's f/1.8. */
    const val LENS_RATIO = (3.9f / 1.8f) * (3.9f / 1.8f)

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
    fun virtualIso(phoneIso: Int, seconds: Double, flash: Boolean): Float =
        (phoneIso * seconds * 34 * LENS_RATIO).toFloat().coerceIn(100f, if (flash) 400f else 3200f)

    /** Phone ISO that matches an FZ55 at [iso] and the same shutter speed. */
    fun phoneIsoFor(iso: Int, min: Int, max: Int): Int =
        Math.round(iso / LENS_RATIO).coerceIn(min, max)
}
