package com.example.fzlook

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.YuvImage
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Turns saved shots into photos, one at a time. Each shot stays on disk until its photo is
 * saved, so a crash or a closed app loses nothing: the work resumes at the next start.
 */
class PhotoQueue private constructor(context: Context) {
    interface Listener {
        fun onQueueChanged(waiting: Int)
        fun onPhotoSaved(uri: Uri, millis: Long)
        fun onPhotoFailed(message: String)
    }

    private val resolver: ContentResolver = context.contentResolver
    private val folder = File(context.filesDir, "queue").apply { mkdirs() }
    private val scratch = File(context.cacheDir, "photo.jpg")
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var waiting = 0 // main thread only

    var listener: Listener? = null // main thread only
        set(value) {
            field = value
            value?.onQueueChanged(waiting)
        }

    init {
        folder.listFiles().orEmpty().filter { it.name.endsWith(".part") }.forEach { it.delete() }
        folder.listFiles().orEmpty().filterNot { it.name.endsWith(GAVE_UP) }.sortedBy { it.name }.forEach(::enqueue)
    }

    /** Photos that failed every time. Their data stays until they work or the app is removed. */
    fun failed(): List<File> = folder.listFiles().orEmpty().filter { it.name.endsWith(GAVE_UP) }

    fun retryFailed() = failed().forEach { file ->
        val fresh = File(file.path.substringBefore(".shot") + ".shot")
        if (file.renameTo(fresh)) enqueue(fresh)
    }

    fun fileFor(name: String) = File(folder, "$name.shot")

    /** Call on the main thread once the file is fully written. */
    fun enqueue(file: File) {
        waiting++
        listener?.onQueueChanged(waiting)
        worker.execute { process(file) }
    }

    private fun process(original: File) {
        // The name counts attempts, so a photo that crashes the app cannot do so forever. Android
        // closing the app halfway counts too, hence several tries.
        val base = original.path.substringBefore(".shot") + ".shot"
        val tries = original.path.substringAfter(RETRY, "0").toIntOrNull() ?: 1 // ".retry" from older versions
        val next = File(if (tries + 1 >= MAX_TRIES) base + GAVE_UP else "$base$RETRY${tries + 1}")
        val file = if (original.renameTo(next)) next else original
        val started = System.currentTimeMillis()
        try {
            val uri = develop(Shot.readFrom(file))
            file.delete()
            val took = System.currentTimeMillis() - started
            main.post { listener?.onPhotoSaved(uri, took) }
        } catch (e: Throwable) { // includes OutOfMemoryError
            Log.e(TAG, "Processing failed for ${file.name}", e)
            main.post { listener?.onPhotoFailed(e.message ?: e.javaClass.simpleName) }
        } finally {
            main.post {
                waiting--
                listener?.onQueueChanged(waiting)
            }
        }
    }

    /** Burns in an orange date like a compact camera, upright in the finished photo. */
    private fun stampDate(yuv: ByteArray, shot: Shot) {
        val text = SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date(shot.takenAt))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 120f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            color = android.graphics.Color.WHITE
            maskFilter = BlurMaskFilter(3f, BlurMaskFilter.Blur.NORMAL)
        }
        val w = paint.measureText(text).toInt() + 20
        val h = 150
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawText(text, 10f, 115f, paint)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        bitmap.recycle()
        val sideways = shot.exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            shot.exifOrientation == ExifInterface.ORIENTATION_ROTATE_270
        val uprightW = if (sideways) Engine.HEIGHT else Engine.WIDTH
        val uprightH = if (sideways) Engine.WIDTH else Engine.HEIGHT
        for (ty in 0 until h) for (tx in 0 until w) {
            val alpha = (pixels[ty * w + tx] ushr 24) * .92f / 255
            if (alpha < .01f) continue
            val x = uprightW - w - 170 + tx
            val y = uprightH - h - 130 + ty
            // Upright position to stored position: the viewer applies the EXIF turn.
            val (sx, sy) = when (shot.exifOrientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> y to Engine.HEIGHT - 1 - x
                ExifInterface.ORIENTATION_ROTATE_180 -> Engine.WIDTH - 1 - x to Engine.HEIGHT - 1 - y
                ExifInterface.ORIENTATION_ROTATE_270 -> Engine.WIDTH - 1 - y to x
                else -> x to y
            }
            val at = (sy * Engine.WIDTH + sx) * 2
            fun blend(i: Int, target: Int) {
                val old = yuv[i].toInt() and 255
                yuv[i] = (old + (target - old) * alpha).toInt().toByte()
            }
            blend(at, 168) // orange: Y 168, Cb 52, Cr 190
            val pair = at and 3.inv()
            if (sx and 1 == 0) blend(pair + 1, 52) else blend(pair + 3, 190)
        }
    }

    private fun develop(shot: Shot): Uri {
        val yuv = ByteArray(Engine.WIDTH * Engine.HEIGHT * 2)
        Engine.render(shot.raw, shot.width, shot.height, shot.cfa, shot.params, yuv)
        if (shot.dateStamp) stampDate(yuv, shot)
        scratch.outputStream().buffered().use {
            val image = YuvImage(yuv, ImageFormat.YUY2, Engine.WIDTH, Engine.HEIGHT, null)
            check(image.compressToJpeg(Rect(0, 0, Engine.WIDTH, Engine.HEIGHT), QUALITY, it)) { "JPEG failed" }
        }
        val time = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(shot.takenAt))
        ExifInterface(scratch).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, shot.exifOrientation.toString())
            setAttribute(ExifInterface.TAG_DATETIME, time)
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, time)
            setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER)
            setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
            setAttribute(ExifInterface.TAG_SOFTWARE, "FZ Look")
            setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, shot.phoneIso.toString())
            setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (shot.exposureNs / 1e9).toString())
            setAttribute(ExifInterface.TAG_F_NUMBER, shot.aperture.toString())
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, shot.equivalentMm.toString())
            setAttribute(ExifInterface.TAG_FLASH, if (shot.flash) "1" else "0")
            saveAttributes()
        }
        return publish(resolver, "${shot.name}.jpg", "image/jpeg", shot.takenAt) { out ->
            scratch.inputStream().use { it.copyTo(out) }
        }
    }

    companion object {
        private const val TAG = "PhotoQueue"
        private const val RETRY = ".retry"
        private const val MAX_TRIES = 6
        private const val GAVE_UP = ".failed"
        private const val QUALITY = 93 // close to the average compression of the FZ55 samples

        @Volatile private var instance: PhotoQueue? = null

        fun get(context: Context): PhotoQueue = instance ?: synchronized(this) {
            instance ?: PhotoQueue(context.applicationContext).also { instance = it }
        }

        /** Saves to Pictures/FZLook. The file only becomes visible once complete. */
        fun publish(
            resolver: ContentResolver, name: String, mime: String, takenAt: Long, write: (OutputStream) -> Unit
        ): Uri {
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FZLook")
                put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }) ?: error("could not create $name")
            try {
                checkNotNull(resolver.openOutputStream(uri)) { "could not open $name" }.use(write)
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri
        }
    }
}
