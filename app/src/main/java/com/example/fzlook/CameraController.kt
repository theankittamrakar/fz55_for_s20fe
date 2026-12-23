package com.example.fzlook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class Flash { OFF, AUTO, ON }

/** Pro mode. Null means automatic, so any mix works: say, a fixed shutter with automatic ISO. */
data class Pro(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val focus: Float? = null, // dioptres
    val kelvin: Int? = null
) {
    /** The app sets the exposure itself as soon as one half of it is fixed. */
    val ownExposure get() = iso != null || exposureNs != null
    val fullyManual get() = iso != null && exposureNs != null
}

data class CameraSettings(
    val flash: Flash = Flash.OFF,
    val pro: Pro? = null,
    val ev: Float = 0f,
    val zoom: Float = 1f, // 1 = the FZ55's 28 mm
    val keepDng: Boolean = true,
    val dateStamp: Boolean = false,
    val compare: Boolean = false // also save a version made from one frame
) {
    val ownExposure get() = pro?.ownExposure == true
}

/**
 * Runs the main camera: live preview plus RAW stills. Camera state is only touched on
 * [handler]; [Events] arrive on the main thread.
 */
class CameraController(private val context: Context, private val events: Events) {
    interface Events {
        fun onExposure(iso: Int, exposureNs: Long)
        fun onFocus(success: Boolean)
        fun onCaptured()
        fun onBusy(busy: Boolean)
        fun onLongExposure(done: Float)
        fun onShotReady(file: File)
        fun onError(message: String)
    }

    /** What was asked for when the shutter was pressed, and the frames that have arrived. */
    private class Order(val settings: CameraSettings, val rotation: Int, val takenAt: Long) {
        var expected = 0
        var lost = 0
        var meteredIso = 0
        var meteredNs = 0L
        var exposureNs = 0L // what was asked for, which a long exposure reaches over many frames
        var long = false
        var sum: ByteBuffer? = null // long exposure only
        var added = 0
        var summed = 0 // saver thread only
        var width = 0
        var height = 0
        val frames = ArrayList<Pair<Image, TotalCaptureResult>>()
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val id = manager.cameraIdList.first {
        manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK
    }
    private val chars = manager.getCameraCharacteristics(id)
    private val active: Rect = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
    private val sensorRotation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
    private val rawSize = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
        .getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width * it.height }!!
    private val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
    private val timeRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]!!
    val closestFocus: Float = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
    private val color1 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM1]!!.toArray()
    private val color2 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM2]!!.toArray()
    private val forward1 = chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX1]!!.toArray()
    private val forward2 = chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX2]!!.toArray()

    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor()

    private var wanted: SurfaceTexture? = null
    private var opening = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var settings = CameraSettings()
    private var focusRegion: MeteringRectangle? = null
    private var awaitingFocus = false
    private val images = HashMap<Long, Image>()
    private val results = HashMap<Long, TotalCaptureResult>()
    private var current: Order? = null // frames still arriving
    private var saving = false
    private var waitingPress: Order? = null // pressed again while busy
    private var lastIso = 0
    private var lastNs = 0L
    private var autoIso = 100 // the automatic half when Pro mode fixes the other
    private var autoNs = 10_000_000L
    private var frame = 0
    private var precapture: Precapture? = null

    private class Precapture(val order: Order, val startedAt: Long, var seen: Boolean = false)

    fun open(texture: SurfaceTexture) = handler.post {
        wanted = texture
        openIfPossible()
    }

    /** Waits briefly for photos still on their way from the sensor. */
    fun close() = handler.post {
        wanted = null
        closeWhenIdle(SystemClock.uptimeMillis() + 1500)
    }

    fun release() {
        close()
        handler.postDelayed({ saver.shutdown(); thread.quitSafely() }, 2500)
    }

    fun update(new: CameraSettings) = handler.post {
        val before = settings
        settings = new
        // Keep the brightness when a half switches to automatic, instead of jumping.
        if (new.ownExposure && lastIso > 0 && lastNs > 0 && new.pro != before.pro) {
            val light = if (before.ownExposure) effectiveIso(before).toDouble() * effectiveNs(before) else lastIso.toDouble() * lastNs
            if (new.pro?.iso == null) autoIso = (light / effectiveNs(new)).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
            if (new.pro?.exposureNs == null) autoNs = (light / effectiveIso(new)).toLong().coerceIn(timeRange.lower, SLOWEST_AUTO)
        }
        startPreview()
    }

    private fun effectiveIso(s: CameraSettings) = s.pro?.iso ?: autoIso
    private fun effectiveNs(s: CameraSettings) = s.pro?.exposureNs ?: autoNs

    /** [stops] is how far the preview is from an average brightness. Drives the automatic half. */
    fun meter(stops: Float) = handler.post {
        val pro = settings.pro ?: return@post
        if (!pro.ownExposure || pro.fullyManual || current != null) return@post
        val off = stops - settings.ev
        if (abs(off) < .1f) return@post
        val by = 2.0.pow(-off.coerceIn(-3f, 3f) * .5)
        if (pro.iso == null) autoIso = (autoIso * by).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        else autoNs = (autoNs * by).toLong().coerceIn(timeRange.lower, SLOWEST_AUTO)
        startPreview()
    }

    /** Ends a long exposure early and keeps what it has so far. */
    fun finishLongExposure() = handler.post {
        if (current?.long == true) guarded {
            session?.abortCaptures()
            startPreview()
        }
    }

    fun takePhoto(rotation: Int) = handler.post {
        if (session == null) return@post
        val order = Order(settings, rotation, System.currentTimeMillis())
        // One burst fills the camera's memory. A second press waits its turn.
        if (busy()) waitingPress = order else begin(order)
    }

    private fun busy() = precapture != null || current != null || saving

    private fun begin(order: Order) {
        main.post { events.onBusy(true) }
        val settings = order.settings
        if (settings.flash == Flash.OFF || settings.ownExposure) {
            capture(order, flash = settings.flash == Flash.ON)
        } else {
            // Let the phone fire its metering flash first, or flash shots come out wrong.
            precapture = Precapture(order, SystemClock.uptimeMillis())
            guarded {
                session?.capture(previewRequest().apply {
                    set(
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                        CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
                    )
                }.build(), previewCallback, handler)
            }
        }
    }

    /** [x] and [y] are 0..1 across the upright preview. */
    fun focusAt(x: Float, y: Float) = handler.post {
        if (settings.pro?.focus != null) return@post // focus is set by hand
        // Undo the sensor's 90 degree mounting. Zoom is already handled by CONTROL_ZOOM_RATIO.
        val (sx, sy) = when (sensorRotation) {
            90 -> y to 1 - x
            270 -> 1 - y to x
            180 -> 1 - x to 1 - y
            else -> x to y
        }
        val half = active.width() / 16
        val cx = (sx * active.width()).toInt().coerceIn(half, active.width() - half)
        val cy = (sy * active.height()).toInt().coerceIn(half, active.height() - half)
        focusRegion = MeteringRectangle(cx - half, cy - half, half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX)
        awaitingFocus = true
        startPreview()
        guarded {
            session?.capture(previewRequest().apply {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }.build(), previewCallback, handler)
        }
        handler.removeCallbacks(releaseFocus)
        handler.postDelayed(releaseFocus, 5000)
    }

    private val releaseFocus = Runnable {
        focusRegion = null
        if (awaitingFocus) {
            awaitingFocus = false
            main.post { events.onFocus(false) }
        }
        startPreview()
    }

    // ---- Opening and closing ----

    @SuppressLint("MissingPermission") // MainActivity asks before calling open()
    private fun openIfPossible() {
        if (wanted == null || opening || device != null) return
        opening = true
        try {
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    device = camera
                    if (wanted == null) shut() else startSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    device = camera
                    shut()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    device = camera
                    shut()
                    report("The camera stopped (error $error). Reopen the app to try again.")
                }
            })
        } catch (e: Exception) {
            opening = false
            Log.e(TAG, "open failed", e)
            report("Could not open the camera")
        }
    }

    private fun startSession(camera: CameraDevice) = guarded {
        val texture = wanted ?: return@guarded
        texture.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
        val preview = Surface(texture).also { previewSurface = it }
        val raw = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, MAX_FRAMES + 1)
        reader = raw
        raw.setOnImageAvailableListener({ source ->
            guarded { // throws if every buffer is still in use
                val image = source.acquireNextImage()
                if (image != null) {
                    images[image.timestamp] = image
                    pair(image.timestamp)
                }
            }
        }, handler)
        camera.createCaptureSession(
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(preview), OutputConfiguration(raw.surface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device !== camera) return
                        session = s
                        startPreview()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) =
                        report("The camera refused these settings")
                })
        )
    }

    private fun closeWhenIdle(deadline: Long) {
        if (wanted != null) return // reopened in the meantime
        if ((current != null || precapture != null || waitingPress != null) && SystemClock.uptimeMillis() < deadline) {
            handler.postDelayed({ closeWhenIdle(deadline) }, 50)
        } else {
            shut()
        }
    }

    private fun shut() {
        handler.removeCallbacks(releaseFocus)
        focusRegion = null
        awaitingFocus = false
        precapture = null
        lastIso = 0
        session = null
        device?.close()
        device = null
        images.values.forEach { it.close() }
        images.clear()
        results.clear()
        current?.let { order ->
            if (order.long && order.added > 0) { // keep the part that was already exposed
                order.expected = order.added + order.lost
                saveIfComplete(order)
            } else {
                order.frames.forEach { it.first.close() }
                report("The last photo was not captured")
            }
        }
        current = null
        waitingPress = null
        if (!saving) main.post { events.onBusy(false) }
        previewSurface?.release()
        previewSurface = null
        // Queued behind any save still reading from this reader's images.
        reader?.let { old -> saver.execute { old.close() } }
        reader = null
        openIfPossible()
    }

    // ---- Requests ----

    private fun previewRequest(): CaptureRequest.Builder =
        device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface!!)
            applySettings(this, settings, still = false)
            val zoom = chars[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]!!
            if (settings.ownExposure) {
                // Slow shutters would make the preview crawl, so show the same light at a higher ISO.
                val light = effectiveIso(settings).toDouble() * effectiveNs(settings)
                var time = minOf(effectiveNs(settings), 1_000_000_000L / 15)
                if (light / time > isoRange.upper) time = minOf((light / isoRange.upper).toLong(), 100_000_000L)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, timeRange.clamp(time))
                set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp((light / time).toInt()))
            }
            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.clamp(settings.zoom * FZ_WIDE_MM / PHONE_WIDE_MM))
        }

    private fun startPreview() {
        if (session == null) return
        guarded { session?.setRepeatingRequest(previewRequest().build(), previewCallback, handler) }
    }

    private fun applySettings(b: CaptureRequest.Builder, s: CameraSettings, still: Boolean) {
        val region = focusRegion
        val focus = s.pro?.focus
        if (region != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        if (focus != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        } else if (region == null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        }
        s.pro?.kelvin?.let { kelvin ->
            val neutral = ColorMath.neutralFor(kelvin, color1, color2)
            val gains = doubleArrayOf(1 / neutral[0], 1.0, 1 / neutral[2])
            val least = gains.min() // the camera wants every gain to be at least 1
            val matrix = ColorMath.cameraToSrgb(neutral, color1, color2, forward1, forward2)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            val (red, green, blue) = gains.map { (it / least).toFloat() }
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(red, green, green, blue))
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                ColorSpaceTransform(Array(9) { Rational((matrix[it] * 10000).roundToInt(), 10000) }))
        }
        if (s.ownExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp(effectiveIso(s)))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, timeRange.clamp(effectiveNs(s)))
            if (still && s.flash == Flash.ON) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
        } else {
            b.set(
                CaptureRequest.CONTROL_AE_MODE, when (s.flash) {
                    Flash.OFF -> CameraMetadata.CONTROL_AE_MODE_ON
                    Flash.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                    Flash.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                }
            )
            val step = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]!!.toFloat()
            val range = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]!!
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, range.clamp((s.ev / step).roundToInt()))
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (awaitingFocus) {
                val state = result[CaptureResult.CONTROL_AF_STATE]
                if (state == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    state == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                ) {
                    awaitingFocus = false
                    val ok = state == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                    main.post { events.onFocus(ok) }
                }
            }
            precapture?.let { p ->
                val state = result[CaptureResult.CONTROL_AE_STATE]
                val waited = SystemClock.uptimeMillis() - p.startedAt
                if (state == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE) p.seen = true
                val done = p.seen && state != CameraMetadata.CONTROL_AE_STATE_PRECAPTURE
                if (done || (!p.seen && waited > 600) || waited > 2500) {
                    precapture = null
                    capture(p.order, flash = p.order.settings.flash == Flash.ON ||
                        state == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED)
                }
            }
            val iso = result[CaptureResult.SENSOR_SENSITIVITY] ?: return
            val time = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return
            if (precapture == null) { // the metering flash would spoil these
                lastIso = iso
                lastNs = time
            }
            if (++frame % 10 == 0) {
                val own = settings.ownExposure
                val shownIso = if (own) effectiveIso(settings) else iso
                val shownNs = if (own) effectiveNs(settings) else time
                main.post { events.onExposure(shownIso, shownNs) }
            }
        }
    }

    private fun capture(order: Order, flash: Boolean) = guarded {
        val s = session
        val metered = lastIso > 0 && lastNs > 0
        if (s == null) return@guarded finished()
        val own = order.settings.ownExposure
        order.meteredIso = if (own) effectiveIso(order.settings) else lastIso
        order.meteredNs = if (own) effectiveNs(order.settings) else lastNs
        order.exposureNs = order.meteredNs
        // No zoom here: RAW is always the full sensor, and the look engine does the crop.
        val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader!!.surface)
            applySettings(this, order.settings, still = true)
            setTag(order)
        }
        if (flash) order.exposureNs = minOf(order.exposureNs, timeRange.upper) // one frame only
        // The flash fires once, so a flash photo is a single frame.
        var count = if (flash || !metered) 1 else 6
        if (own && !flash) {
            val (parts, each) = ColorMath.splitExposure(order.exposureNs, timeRange.upper)
            order.long = parts > 1
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, timeRange.clamp(each))
            count = if (order.long) parts else if (order.exposureNs > 1_000_000_000L / 15) 4 else 6
        }
        if (!flash && metered && !own) {
            val plan = ColorMath.planBurst(lastIso, lastNs, isoRange.lower, isoRange.upper, timeRange.lower)
            request.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            request.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureNs)
            count = plan.frames
        }
        order.expected = count
        current = order
        try {
            val built = request.build()
            s.captureBurst(List(count) { built }, stillCallback, handler)
        } catch (e: Exception) {
            current = null
            finished()
            throw e
        }
        main.post { events.onCaptured() }
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val timestamp = result[CaptureResult.SENSOR_TIMESTAMP] ?: return lost(r)
            results[timestamp] = result
            pair(timestamp)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) = lost(r)

        override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, t: Surface, frame: Long) = lost(r)

        private fun lost(r: CaptureRequest) {
            val order = r.tag as Order
            if (order !== current) return
            order.lost++
            saveIfComplete(order)
        }
    }

    // ---- Saving ----

    private fun pair(timestamp: Long) {
        if (timestamp !in images || timestamp !in results) return
        val image = images.remove(timestamp)!!
        val result = results.remove(timestamp)!!
        val order = result.request.tag as Order
        if (order !== current) return image.close()
        order.frames += image to result
        if (order.long) add(order, image, result)
        saveIfComplete(order)
    }

    /** Long exposures can take 200 frames, so each is added to the total and let go at once. */
    private fun add(order: Order, image: Image, result: TotalCaptureResult) {
        order.frames.clear()
        order.frames += image to result // keeps the newest one's metadata
        order.added++
        val done = order.added.toFloat() / order.expected
        main.post { events.onLongExposure(done) }
        saver.execute {
            try {
                val sum = order.sum ?: ByteBuffer.allocateDirect(image.width * image.height * 4)
                    .order(ByteOrder.nativeOrder()).also { order.sum = it }
                val plane = image.planes[0]
                order.width = image.width
                order.height = image.height
                Engine.addFrame(plane.buffer, image.width, image.height, plane.rowStride / 2, sum)
                order.summed++
            } catch (e: Throwable) { // the photo is then simply one frame shorter
                Log.e(TAG, "long exposure frame failed", e)
            } finally {
                image.close()
            }
        }
    }

    private fun saveIfComplete(order: Order) {
        val got = if (order.long) order.added else order.frames.size
        if (got + order.lost < order.expected) return
        current = null
        if (order.frames.isEmpty()) {
            report("The photo was not captured. Try again.")
            return finished()
        }
        saving = true
        saver.execute {
            try {
                save(order)
            } catch (e: Throwable) { // includes OutOfMemoryError
                Log.e(TAG, "saving failed", e)
                report("Could not save the photo: ${e.message}")
            } finally {
                order.frames.forEach { it.first.close() }
                handler.post {
                    saving = false
                    finished()
                }
            }
        }
    }

    /** Ready for the next photo: takes it right away if the shutter was pressed meanwhile. */
    private fun finished() {
        val next = waitingPress
        waitingPress = null
        if (next != null && session != null) begin(next) else main.post { events.onBusy(false) }
    }

    private fun save(order: Order) {
        val name = "FZ_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(order.takenAt))
        val queue = PhotoQueue.get(context)
        if (order.long) return saveLong(order, name, queue)
        val (first, firstResult) = order.frames[0]
        val levels = levels(firstResult)
        var reference = 0
        val shot = if (order.frames.size == 1) {
            describe(name, first.width, first.height, firstResult, order, levels, copyPixels(first))
        } else {
            val out = ByteBuffer.allocateDirect(first.width * first.height * 2).order(ByteOrder.nativeOrder())
            val merged = Engine.merge(
                Array(order.frames.size) { order.frames[it].first.planes[0].buffer },
                first.width, first.height, first.planes[0].rowStride / 2,
                levels.black, levels.white, levels.noiseS, levels.noiseO, out
            )
            reference = merged[0].toInt()
            Log.i(TAG, "merged ${order.frames.size} frames, ${merged[1]} agreed")
            val cleaner = Levels(
                levels.black * Engine.MERGED_SCALE, levels.white * Engine.MERGED_SCALE,
                levels.noiseS / merged[1], levels.noiseO / merged[1]
            )
            describe(name, first.width, first.height, order.frames[reference].second, order, cleaner, out)
        }
        val file = queue.fileFor(name)
        shot.writeTo(file)
        main.post { events.onShotReady(file) }

        val (image, result) = order.frames[reference]
        if (order.settings.compare && order.frames.size > 1) {
            val single = queue.fileFor("${name}_single")
            describe("${name}_single", image.width, image.height, result, order, levels, copyPixels(image)).writeTo(single)
            main.post { events.onShotReady(single) }
        }
        if (order.settings.keepDng) {
            try {
                PhotoQueue.publish(context.contentResolver, "$name.dng", "image/x-adobe-dng", order.takenAt) { out ->
                    DngCreator(chars, result).use {
                        it.setOrientation(exifOrientation(order.rotation))
                        it.writeImage(out, image)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "DNG failed", e)
                report("The RAW copy was not saved: ${e.message}")
            }
        }
    }

    private fun saveLong(order: Order, name: String, queue: PhotoQueue) {
        val sum = order.sum
        check(sum != null && order.summed > 0) { "no frames arrived" }
        val out = ByteBuffer.allocateDirect(order.width * order.height * 2).order(ByteOrder.nativeOrder())
        Engine.average(sum, order.width, order.height, order.summed, out)
        order.sum = null
        val result = order.frames[0].second
        val each = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: timeRange.upper
        order.exposureNs = each * order.summed // shorter than asked if it was ended early
        order.meteredNs = order.exposureNs
        val one = levels(result)
        val averaged = Levels(
            one.black * Engine.LONG_SCALE, one.white * Engine.LONG_SCALE,
            one.noiseS / order.summed, one.noiseO / order.summed
        )
        val file = queue.fileFor(name)
        describe(name, order.width, order.height, result, order, averaged, out).writeTo(file)
        main.post { events.onShotReady(file) }
    }

    private class Levels(val black: Float, val white: Float, val noiseS: Float, val noiseO: Float)

    private fun levels(result: TotalCaptureResult): Levels {
        val noise = result[CaptureResult.SENSOR_NOISE_PROFILE]?.firstOrNull()
        return Levels(
            result[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL]?.average()?.toFloat()
                ?: chars[CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN]!!.getOffsetForIndex(0, 0).toFloat(),
            (chars[CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL] ?: 1023).toFloat(),
            noise?.first?.toFloat() ?: 0f, noise?.second?.toFloat() ?: 0f
        )
    }

    private fun describe(
        name: String, width: Int, height: Int, result: TotalCaptureResult, order: Order, levels: Levels, raw: ByteBuffer
    ): Shot {
        val s = order.settings
        val iso = result[CaptureResult.SENSOR_SENSITIVITY] ?: 100
        val time = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L
        val flash = result[CaptureResult.FLASH_STATE] == CameraMetadata.FLASH_STATE_FIRED
        val neutral = s.pro?.kelvin?.let { ColorMath.neutralFor(it, color1, color2) }
            ?: result[CaptureResult.SENSOR_NEUTRAL_COLOR_POINT]!!.map { it.toDouble() }.toDoubleArray()
        val matrix = ColorMath.cameraToSrgb(
            neutral,
            color1, color2, forward1, forward2
        )
        // Burst frames are darker on purpose, so the look follows what the phone metered.
        val lookIso = if (flash || order.meteredIso == 0) {
            ColorMath.virtualIso(iso, time / 1e9, flash)
        } else {
            // A long exposure does not need a high ISO, so it should not look as if it had one.
            ColorMath.virtualIso(order.meteredIso, minOf(order.meteredNs / 1e9, 1 / 34.0), false)
        }
        // Fully manual keeps the brightness the settings imply: a long exposure is an average,
        // so it is multiplied back up. Otherwise (0) the engine chooses.
        val exposure = if (s.pro?.fullyManual == true) MANUAL_GAIN * (order.exposureNs.toDouble() / time).toFloat() else 0f
        val params = floatArrayOf(
            levels.black, levels.white,
            (neutral[1] / neutral[0]).toFloat(), 1f, (neutral[1] / neutral[2]).toFloat(),
            *matrix,
            levels.noiseS, levels.noiseO,
            lookIso, exposure, if (s.pro?.fullyManual == true) 0f else s.ev, s.zoom,
            (order.takenAt % 1_000_000).toFloat()
        )
        val cfa = when (chars[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> intArrayOf(0, 1, 1, 2)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(2, 1, 1, 0)
            else -> throw IllegalStateException("unsupported sensor layout")
        }
        return Shot(
            name, width, height, cfa, params, exifOrientation(order.rotation), order.takenAt,
            iso, if (order.long) order.exposureNs else time, (FZ_WIDE_MM * s.zoom).roundToInt(), flash, s.dateStamp, raw
        )
    }

    private fun copyPixels(image: Image): ByteBuffer {
        val plane = image.planes[0]
        val rowBytes = image.width * 2
        val out = ByteBuffer.allocateDirect(rowBytes * image.height).order(ByteOrder.nativeOrder())
        val source = plane.buffer.duplicate()
        for (y in 0 until image.height) {
            val start = y * plane.rowStride
            source.limit(start + rowBytes)
            source.position(start)
            out.put(source)
        }
        out.rewind()
        return out
    }

    private fun exifOrientation(deviceRotation: Int) = when ((sensorRotation + deviceRotation) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun ColorSpaceTransform.toArray() =
        DoubleArray(9) { getElement(it % 3, it / 3).toDouble() } // (column, row)

    private fun report(message: String) {
        main.post { events.onError(message) }
    }

    /** The camera can vanish at any moment, so every call to it may throw. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "camera call failed", e)
            report("Camera problem: ${e.message}")
        }
    }

    companion object {
        /** Lists cameras and Samsung photo modes, including ones the phone does not advertise. */
        fun describePhone(context: Context): String = buildString {
            val manager = context.getSystemService(CameraManager::class.java)
            val listed = manager.cameraIdList.toSet()
            val names = mapOf(0 to "auto", 1 to "face retouch", 2 to "bokeh", 3 to "HDR", 4 to "night")
            appendLine("Samsung photo modes open to this app:")
            for (id in listed) {
                val modes = try {
                    manager.getCameraExtensionCharacteristics(id).supportedExtensions.map { names[it] ?: "mode $it" }
                } catch (e: Exception) {
                    listOf("could not check (${e.javaClass.simpleName})")
                }
                appendLine("  camera $id: ${modes.ifEmpty { listOf("none") }.joinToString()}")
            }
            appendLine().appendLine("Cameras:")
            for (id in (0..199).map(Int::toString)) {
                val c = try {
                    manager.getCameraCharacteristics(id)
                } catch (e: Exception) {
                    continue // no such camera
                }
                val lens = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.joinToString()
                val size = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]
                val side = if (c[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK) "back" else "front"
                appendLine("  $id${if (id in listed) "" else " (HIDDEN)"}: $side, $lens mm, sensor $size")
            }
        }

        private const val TAG = "CameraController"
        private const val MAX_FRAMES = 8
        private const val PREVIEW_WIDTH = 1440
        private const val PREVIEW_HEIGHT = 1080
        private const val FZ_WIDE_MM = 28f
        private const val PHONE_WIDE_MM = 26.8f

        private const val SLOWEST_AUTO = 1_000_000_000L / 8

        // Brightens RAW as much as this phone's own metering expects (3.27 on a test shot).
        private const val MANUAL_GAIN = 3.2f
    }
}
