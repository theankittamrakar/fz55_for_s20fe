package com.example.fzlook

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.ImageFormat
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
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Finds out what this phone really gives to apps: dumps everything each camera reports,
 * then saves real RAW shots from every rear lens that claims RAW.
 */
class CheckActivity : AppCompatActivity() {

    /** physicalId is set when the lens is only reachable through a logical camera. */
    private data class Lens(val openId: String, val physicalId: String?) {
        val name get() = if (physicalId == null) "cam$openId" else "cam$openId-phys$physicalId"
    }

    private class Shot(val image: Image, val result: TotalCaptureResult)

    private lateinit var manager: CameraManager
    private lateinit var status: TextView
    private lateinit var button: Button
    private val report = StringBuilder()
    private val cameraThread = HandlerThread("check-camera").apply { start() }
    private val handler by lazy { Handler(cameraThread.looper) }
    private val executor = Executor { handler.post(it) }

    private val askCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) start() else say("Camera permission is needed for the check.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(CameraManager::class.java)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this).apply {
            setTextIsSelectable(true)
            text = "Point the phone at a still scene indoors, hold it steady and press Start.\n"
        }
        button = Button(this).apply {
            text = "Start"
            setOnClickListener {
                if (checkSelfPermission(Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                ) start() else askCamera.launch(Manifest.permission.CAMERA)
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
            addView(button)
            addView(ScrollView(context).apply { addView(status) })
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraThread.quitSafely()
    }

    private fun say(line: String) = runOnUiThread { status.append(line + "\n") }

    private fun start() {
        button.isEnabled = false
        report.setLength(0)
        thread {
            try {
                runCheck()
            } catch (e: Exception) {
                report.appendLine("CHECK FAILED: ${e.stackTraceToString()}")
                say("Check failed: $e")
            }
            try {
                val name = "fzcheck_${System.currentTimeMillis()}.txt"
                save(MediaStore.Downloads.EXTERNAL_CONTENT_URI, name, "text/plain", "Download/FZLook") {
                    it.write(report.toString().toByteArray())
                }
                say("\nDone. Report: Download/FZLook/$name\nRAW files: Pictures/FZLook")
            } catch (e: Exception) {
                say("Could not save the report: $e")
            }
            runOnUiThread { button.isEnabled = true }
        }
    }

    private fun runCheck() {
        report.appendLine("${Build.MANUFACTURER} ${Build.MODEL} ${Build.DEVICE} ${Build.HARDWARE}")
        report.appendLine("Android ${Build.VERSION.RELEASE} build ${Build.DISPLAY}")

        // Samsung hides some lenses from cameraIdList, so also try ids directly.
        val listed = manager.cameraIdList.toList()
        val all = (listed + (0..130).map { it.toString() }).distinct()
            .mapNotNull { id -> characteristics(id)?.let { id to it } }
        val lenses = LinkedHashSet<Lens>()
        report.appendLine("Listed ids: $listed   Reachable ids: ${all.map { it.first }}")

        for ((id, chars) in all) {
            val back = chars[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK
            describe("CAMERA $id (listed=${id in listed})", id, chars)
            if (back && hasRaw(chars)) lenses.add(Lens(id, null))
            for (physical in chars.physicalCameraIds) {
                val pc = characteristics(physical) ?: continue
                if (all.none { it.first == physical }) describe("PHYSICAL $physical of $id", physical, pc)
                if (back && hasRaw(pc)) lenses.add(Lens(id, physical))
            }
        }
        if (lenses.isEmpty()) say("No rear camera offers RAW.")

        for (lens in lenses) {
            say("Testing RAW on ${lens.name}...")
            try {
                testRaw(lens)
            } catch (e: Exception) {
                report.appendLine("RAW ${lens.name} FAILED: ${e.stackTraceToString()}")
                say("  failed: $e")
            }
        }
    }

    private fun characteristics(id: String): CameraCharacteristics? =
        try { manager.getCameraCharacteristics(id) } catch (e: Exception) { null }

    private fun rawSizes(c: CameraCharacteristics) =
        c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()

    private fun hasRaw(c: CameraCharacteristics) = rawSizes(c).isNotEmpty()

    private fun describe(title: String, id: String, c: CameraCharacteristics) {
        report.appendLine("\n===== $title =====")
        for (key in c.keys) report.appendLine("${key.name} = ${show(c[key])}")
        val mm = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.joinToString()
        say("Camera $id: ${mm}mm, RAW ${if (hasRaw(c)) "yes ${rawSizes(c)}" else "no"}")
    }

    @SuppressLint("MissingPermission") // checked before start()
    private fun testRaw(lens: Lens) {
        val chars = manager.getCameraCharacteristics(lens.physicalId ?: lens.openId)
        val size = rawSizes(chars).maxByOrNull { it.width.toLong() * it.height }!!
        // The small YUV stream only exists so auto exposure and focus can settle.
        val meter = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)
        val raw = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 2)
        var device: CameraDevice? = null
        try {
            meter.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)

            val opened = CompletableFuture<CameraDevice>()
            manager.openCamera(lens.openId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    // Close a camera that arrives after we gave up waiting.
                    if (!opened.complete(d)) d.close()
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    opened.completeExceptionally(IllegalStateException("camera disconnected"))
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    opened.completeExceptionally(IllegalStateException("camera error $error"))
                }
            })
            try {
                device = opened.get(8, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                opened.cancel(false)
                throw e
            }
            val cam = device!!

            val ready = CompletableFuture<CameraCaptureSession>()
            val outputs = listOf(meter, raw).map { reader ->
                OutputConfiguration(reader.surface).apply {
                    lens.physicalId?.let { setPhysicalCameraId(it) }
                }
            }
            cam.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            ready.complete(s)
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            ready.completeExceptionally(IllegalStateException("session refused"))
                        }
                    })
            )
            val session = ready.get(8, TimeUnit.SECONDS)

            val preview = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(meter.surface)
            }
            session.setRepeatingRequest(preview.build(), null, handler)
            Thread.sleep(2000)

            val auto = shoot(cam, session, raw) {}
            val used = resultFor(auto, lens)
            saveShot(lens, "auto", chars, auto)

            // Same brightness at high ISO, to compare real noise with the reported profile.
            val iso = used[CaptureResult.SENSOR_SENSITIVITY]
            val time = used[CaptureResult.SENSOR_EXPOSURE_TIME]
            val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
            val timeRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]
            if (iso != null && time != null && isoRange != null && timeRange != null) {
                val highIso = isoRange.clamp(1600)
                val highTime = timeRange.clamp(time * iso / highIso)
                val high = shoot(cam, session, raw) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_SENSITIVITY, highIso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, highTime)
                }
                saveShot(lens, "iso$highIso", chars, high)
            }
        } finally {
            device?.close()
            meter.close()
            raw.close()
        }
    }

    private fun shoot(
        cam: CameraDevice,
        session: CameraCaptureSession,
        raw: ImageReader,
        adjust: CaptureRequest.Builder.() -> Unit
    ): Shot {
        val image = CompletableFuture<Image>()
        val result = CompletableFuture<TotalCaptureResult>()
        raw.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.let { if (!image.complete(it)) it.close() }
        }, handler)
        val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
            adjust()
        }
        session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult
            ) {
                result.complete(t)
            }

            override fun onCaptureFailed(
                s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure
            ) {
                result.completeExceptionally(IllegalStateException("capture failed: ${f.reason}"))
            }
        }, handler)
        try {
            return Shot(image.get(10, TimeUnit.SECONDS), result.get(10, TimeUnit.SECONDS))
        } catch (e: Exception) {
            if (!image.cancel(false) && !image.isCompletedExceptionally) image.get().close()
            throw e
        }
    }

    @Suppress("DEPRECATION") // the replacement needs API 31; minSdk is 29
    private fun resultFor(shot: Shot, lens: Lens): CaptureResult =
        lens.physicalId?.let { shot.result.physicalCameraResults[it] } ?: shot.result

    private fun saveShot(lens: Lens, label: String, chars: CameraCharacteristics, shot: Shot) {
        shot.image.use { image ->
            val result = resultFor(shot, lens)
            report.appendLine("\n===== SHOT ${lens.name} $label ${image.width}x${image.height} =====")
            for (key in result.keys) report.appendLine("${key.name} = ${show(result[key])}")
            val name = "CHECK_${lens.name}_${label}_${System.currentTimeMillis()}.dng"
            save(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, name, "image/x-adobe-dng",
                "Pictures/FZLook"
            ) { out -> DngCreator(chars, result).use { it.writeImage(out, image) } }
            say("  saved $name")
        }
    }

    private fun save(
        collection: Uri, name: String, mime: String, folder: String, write: (OutputStream) -> Unit
    ) {
        val uri = contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        }) ?: throw IllegalStateException("could not create $name")
        try {
            contentResolver.openOutputStream(uri)!!.use(write)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun show(v: Any?): String = when (v) {
        is IntArray -> v.contentToString()
        is LongArray -> v.contentToString()
        is FloatArray -> v.contentToString()
        is DoubleArray -> v.contentToString()
        is ByteArray -> v.contentToString()
        is BooleanArray -> v.contentToString()
        is Array<*> -> v.joinToString(prefix = "[", postfix = "]") { show(it) }
        is android.util.Pair<*, *> -> "(${v.first}, ${v.second})"
        else -> v.toString()
    }
}
