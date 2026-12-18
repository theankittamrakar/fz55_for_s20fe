package com.example.fzlook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Post-processing that approximates a small-sensor compact camera (Kodak FZ55-ish):
 * soft detail, flat contrast with lifted blacks, slightly clipped highlights,
 * slightly reduced saturation, a light vignette and grain that grows with ISO.
 *
 * All the knobs are constants below, so tuning the look means editing numbers.
 */
object FzLook {
    // Tone
    const val SATURATION = 0.92f
    const val CONTRAST_SCALE = 0.94f   // below 1 flattens contrast
    const val BLACK_LIFT = 18f         // 0..255 offset: lifts blacks, slightly clips whites

    // Softness: image is downscaled then upscaled. 1.0 = no softening.
    const val SOFT_BASE = 0.85f
    const val SOFT_EXTRA_AT_ISO_1600 = 0.10f

    // Grain amplitude (+/- levels), scaled by ISO
    const val GRAIN_BASE = 2
    const val GRAIN_MAX = 16

    // Vignette alpha (0..255) at the corners
    const val VIGNETTE_ALPHA = 50

    fun apply(src: Bitmap, iso: Int): Bitmap {
        val w = src.width
        val h = src.height
        val isoClamped = iso.coerceIn(50, 3200)

        // 1) Soften (and, in the same draw, apply tone + saturation)
        val soft = (SOFT_BASE - SOFT_EXTRA_AT_ISO_1600 * (isoClamped.coerceAtMost(1600) / 1600f))
            .coerceIn(0.5f, 1f)
        val small = Bitmap.createScaledBitmap(
            src,
            (w * soft).toInt().coerceAtLeast(1),
            (h * soft).toInt().coerceAtLeast(1),
            true
        )

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val cm = ColorMatrix()
        cm.setSaturation(SATURATION)
        val s = CONTRAST_SCALE
        val t = BLACK_LIFT
        cm.postConcat(
            ColorMatrix(
                floatArrayOf(
                    s, 0f, 0f, 0f, t,
                    0f, s, 0f, 0f, t,
                    0f, 0f, s, 0f, t,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        paint.isFilterBitmap = true
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(small, null, Rect(0, 0, w, h), paint)
        small.recycle()

        // 2) Vignette
        val radius = hypot(w.toDouble(), h.toDouble()).toFloat() / 2f
        val vPaint = Paint()
        vPaint.shader = RadialGradient(
            w / 2f, h / 2f, radius,
            intArrayOf(
                Color.argb(0, 0, 0, 0),
                Color.argb(0, 0, 0, 0),
                Color.argb(VIGNETTE_ALPHA, 0, 0, 0)
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vPaint)

        // 3) Grain, amplitude scales with ISO (dim scenes -> noisier, like a real compact)
        val amp = (GRAIN_BASE + isoClamped / 90).coerceAtMost(GRAIN_MAX)
        val span = amp * 2 + 1
        val rnd = Random(System.nanoTime())
        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val n = rnd.nextInt(span) - amp
            val r = (((p shr 16) and 0xFF) + n).coerceIn(0, 255)
            val g = (((p shr 8) and 0xFF) + n).coerceIn(0, 255)
            val b = ((p and 0xFF) + n).coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }
}
