package com.example.fzlook

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), CameraController.Events, PhotoQueue.Listener {

    private lateinit var preview: TextureView
    private lateinit var focusRing: View
    private lateinit var countdown: TextView
    private lateinit var info: TextView
    private lateinit var queueText: TextView
    private lateinit var lastPhoto: ImageButton
    private lateinit var slider1: SeekBar
    private lateinit var slider2: SeekBar
    private lateinit var label1: TextView
    private lateinit var label2: TextView
    private lateinit var manualRow: View
    private lateinit var zoomButtons: Map<Float, Button>

    private var camera: CameraController? = null
    private lateinit var queue: PhotoQueue
    private var settings = CameraSettings()
    private var timerSeconds = 0
    private var secondsLeft = 0
    private var rotation = 0
    private var lastUri: Uri? = null
    private var resumed = false
    private var savedMessage = ""
    private val handler = Handler(Looper.getMainLooper())
    private val sound = MediaActionSound()
    private val saved by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private lateinit var orientation: OrientationEventListener

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openCamera() else toast("FZ Look needs the camera. Allow it in the phone's settings.")
    }

    @SuppressLint("ClickableViewAccessibility") // the shutter and zoom buttons cover the same actions
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = findViewById(R.id.preview)
        focusRing = findViewById(R.id.focusRing)
        countdown = findViewById(R.id.countdown)
        info = findViewById(R.id.info)
        queueText = findViewById(R.id.queue)
        lastPhoto = findViewById(R.id.lastPhoto)
        slider1 = findViewById(R.id.slider1)
        slider2 = findViewById(R.id.slider2)
        label1 = findViewById(R.id.label1)
        label2 = findViewById(R.id.label2)
        manualRow = findViewById(R.id.manualRow)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        queue = PhotoQueue.get(this)

        settings = settings.copy(
            flash = Flash.entries.getOrElse(saved.getInt("flash", 0)) { Flash.OFF },
            keepDng = saved.getBoolean("dng", true)
        )
        timerSeconds = saved.getInt("timer", 0)

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                showLook(w, h)
                openCamera()
            }

            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = showLook(w, h)
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                camera?.close()
                return true
            }
        }
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) rotation = (degrees + 45) / 90 * 90 % 360
            }
        }

        findViewById<View>(R.id.shutter).setOnClickListener { shutter() }
        lastPhoto.setOnClickListener { openLastPhoto() }
        setUpOptions()
        setUpSliders()
        setUpGestures()
        findLastPhoto()
    }

    private fun setUpOptions() {
        val flash: Button = findViewById(R.id.flash)
        val timer: Button = findViewById(R.id.timer)
        val dng: Button = findViewById(R.id.dng)
        val mode: Button = findViewById(R.id.mode)
        fun showLabels() {
            flash.text = when (settings.flash) {
                Flash.OFF -> "Flash off"
                Flash.AUTO -> "Flash auto"
                Flash.ON -> "Flash on"
            }
            timer.text = if (timerSeconds == 0) "Timer off" else "Timer ${timerSeconds}s"
            dng.text = if (settings.keepDng) "RAW kept" else "RAW off"
            mode.text = if (settings.manual == null) "Auto" else "Manual"
        }
        flash.setOnClickListener {
            // Metering for auto flash needs auto exposure, so manual only has off and on.
            val next = Flash.entries[(settings.flash.ordinal + 1) % 3]
            change(settings.copy(flash = if (settings.manual != null && next == Flash.AUTO) Flash.ON else next))
            showLabels()
        }
        timer.setOnClickListener {
            timerSeconds = when (timerSeconds) { 0 -> 2; 2 -> 10; else -> 0 }
            saved.edit().putInt("timer", timerSeconds).apply()
            showLabels()
        }
        dng.setOnClickListener {
            change(settings.copy(keepDng = !settings.keepDng))
            showLabels()
        }
        mode.setOnClickListener {
            val manual = settings.manual == null
            change(settings.copy(
                manual = if (manual) Manual(ISO_STEPS[0], SHUTTER_STEPS[DEFAULT_SHUTTER].second) else null,
                flash = if (manual && settings.flash == Flash.AUTO) Flash.OFF else settings.flash,
                ev = 0f
            ))
            setUpSliders()
            showLabels()
        }
        zoomButtons = mapOf(
            1f to findViewById(R.id.zoom28), 50f / 28 to findViewById(R.id.zoom50), 5f to findViewById(R.id.zoom140)
        )
        zoomButtons.forEach { (zoom, button) -> button.setOnClickListener { zoomTo(zoom) } }
        zoomTo(1f)
        showLabels()
    }

    /** Auto shows one slider (brightness); manual shows ISO and shutter speed. */
    private fun setUpSliders() {
        slider1.setOnSeekBarChangeListener(null)
        slider2.setOnSeekBarChangeListener(null)
        val manual = settings.manual
        manualRow.visibility = if (manual == null) View.GONE else View.VISIBLE
        if (manual == null) {
            slider1.contentDescription = "Brightness"
            slider1.max = 18
            slider1.progress = 9 + (settings.ev * 3).roundToInt()
            label1.text = evLabel(settings.ev)
            onMove(slider1) {
                val ev = (it - 9) / 3f
                label1.text = evLabel(ev)
                change(settings.copy(ev = ev))
            }
        } else {
            slider1.contentDescription = "ISO"
            slider1.max = ISO_STEPS.lastIndex
            slider1.progress = ISO_STEPS.indexOf(manual.iso)
            label1.text = "ISO ${manual.iso}"
            onMove(slider1) {
                label1.text = "ISO ${ISO_STEPS[it]}"
                change(settings.copy(manual = settings.manual?.copy(iso = ISO_STEPS[it])))
            }
            slider2.max = SHUTTER_STEPS.lastIndex
            slider2.progress = SHUTTER_STEPS.indexOfFirst { it.second == manual.exposureNs }
            label2.text = SHUTTER_STEPS[slider2.progress].first
            onMove(slider2) {
                label2.text = SHUTTER_STEPS[it].first
                change(settings.copy(manual = settings.manual?.copy(exposureNs = SHUTTER_STEPS[it].second)))
            }
        }
    }

    private fun evLabel(ev: Float) = if (ev == 0f) "EV 0" else String.format(Locale.US, "EV %+.1f", ev)

    private fun onMove(bar: SeekBar, action: (Int) -> Unit) =
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) action(progress)
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpGestures() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomTo(settings.zoom * d.scaleFactor)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                camera?.focusAt(e.x / preview.width, e.y / preview.height)
                focusRing.animate().cancel()
                focusRing.setBackgroundResource(R.drawable.focus_ring)
                focusRing.x = preview.x + e.x - focusRing.width / 2f
                focusRing.y = preview.y + e.y - focusRing.height / 2f
                focusRing.alpha = 1f
                focusRing.visibility = View.VISIBLE
                return true
            }
        })
        preview.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) tap.onTouchEvent(event)
            true
        }
    }

    private fun zoomTo(value: Float) {
        change(settings.copy(zoom = value.coerceIn(1f, 5f)))
        zoomButtons.forEach { (zoom, button) ->
            val on = kotlin.math.abs(zoom - settings.zoom) < .02f
            button.setTextColor(if (on) Color.rgb(255, 200, 60) else Color.WHITE)
        }
    }

    private fun change(new: CameraSettings) {
        settings = new
        saved.edit().putInt("flash", new.flash.ordinal).putBoolean("dng", new.keepDng).apply()
        camera?.update(new)
    }

    /** Approximates the look live. Smearing and noise only exist in the saved photo. */
    private fun showLook(width: Int, height: Int) {
        val shader = RuntimeShader(PREVIEW_LOOK)
        shader.setFloatUniform("size", width.toFloat(), height.toFloat())
        preview.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
    }

    // ---- Lifecycle ----

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        queue.listener = this
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera()
        } else if (!saved.getBoolean("asked", false)) {
            saved.edit().putBoolean("asked", true).apply()
            askCamera.launch(Manifest.permission.CAMERA)
        } else {
            info.text = "Camera access is off. Tap here to allow it."
            info.setOnClickListener { askCamera.launch(Manifest.permission.CAMERA) }
        }
    }

    override fun onPause() {
        resumed = false
        cancelTimer()
        orientation.disable()
        camera?.close()
        super.onPause()
    }

    override fun onDestroy() {
        // During a recreate the new screen has already taken over the queue.
        if (queue.listener === this) queue.listener = null
        camera?.release()
        sound.release()
        super.onDestroy()
    }

    private fun openCamera() {
        val texture = preview.surfaceTexture ?: return
        if (!resumed || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        info.setOnClickListener(null)
        info.isClickable = false
        try {
            val c = camera ?: CameraController(this.applicationContext, this).also { camera = it }
            c.update(settings)
            c.open(texture)
        } catch (e: Exception) {
            toast("Could not use the camera: ${e.message}")
        }
    }

    // ---- Taking photos ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_DOWN && keyCode != KeyEvent.KEYCODE_VOLUME_UP) {
            return super.onKeyDown(keyCode, event)
        }
        if (event.repeatCount == 0) shutter()
        return true
    }

    private fun shutter() {
        when {
            secondsLeft > 0 -> cancelTimer()
            timerSeconds > 0 -> {
                secondsLeft = timerSeconds
                tick.run()
            }
            else -> camera?.takePhoto(rotation)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (secondsLeft == 0) {
                countdown.visibility = View.GONE
                camera?.takePhoto(rotation)
                return
            }
            countdown.text = secondsLeft.toString()
            countdown.visibility = View.VISIBLE
            secondsLeft--
            handler.postDelayed(this, 1000)
        }
    }

    private fun cancelTimer() {
        handler.removeCallbacks(tick)
        secondsLeft = 0
        countdown.visibility = View.GONE
    }

    override fun onExposure(iso: Int, exposureNs: Long) {
        val seconds = exposureNs / 1e9
        val shutter = if (seconds <= 0) "" else "  1/${(1 / seconds).roundToInt()}s"
        info.text = "ISO $iso$shutter  ${(28 * settings.zoom).roundToInt()}mm"
    }

    override fun onFocus(success: Boolean) {
        focusRing.setBackgroundResource(if (success) R.drawable.focus_ring_ok else R.drawable.focus_ring)
        focusRing.animate().alpha(0f).setStartDelay(600).setDuration(300).start()
    }

    override fun onCaptured() {
        sound.play(MediaActionSound.SHUTTER_CLICK)
        preview.animate().alpha(.2f).setDuration(40).withEndAction {
            preview.animate().alpha(1f).setDuration(120).start()
        }.start()
    }

    override fun onShotReady(file: File) = queue.enqueue(file)

    override fun onError(message: String) = toast(message)

    override fun onQueueChanged(waiting: Int) {
        queueText.text = when (waiting) {
            0 -> savedMessage
            1 -> "Developing 1 photo..."
            else -> "Developing $waiting photos..."
        }
    }

    override fun onPhotoSaved(uri: Uri, millis: Long) {
        showLastPhoto(uri)
        savedMessage = String.format(Locale.US, "Saved in %.1fs", millis / 1000f) // shown once the queue is empty
    }

    override fun onPhotoFailed(message: String) {
        savedMessage = ""
        toast("A photo could not be processed: $message")
    }

    // ---- Last photo ----

    private fun findLastPhoto() {
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        contentResolver.query(
            images, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?",
            arrayOf("Pictures/FZLook%", "image/jpeg"), "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { if (it.moveToFirst()) showLastPhoto(ContentUris.withAppendedId(images, it.getLong(0))) }
    }

    private fun showLastPhoto(uri: Uri) {
        try {
            lastPhoto.setImageBitmap(contentResolver.loadThumbnail(uri, Size(256, 256), null))
            lastUri = uri
        } catch (e: java.io.IOException) {
            lastUri = null // deleted in the gallery
        }
    }

    private fun openLastPhoto() {
        val uri = lastUri ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: android.content.ActivityNotFoundException) {
            toast("No gallery app found")
        }
    }

    private fun toast(message: String) {
        if (!isDestroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private val ISO_STEPS = listOf(100, 200, 400, 800, 1600, 3200)

        // The FZ55 goes to 30 s; this phone's RAW stops near 1/7 s.
        private val SHUTTER_STEPS = listOf(2000, 1000, 500, 250, 125, 60, 30, 15, 8)
            .map { "1/${it}s" to 1_000_000_000L / it }
        private const val DEFAULT_SHUTTER = 4

        /** Same curve, saturation, shadow tint and falloff as fzengine.cpp. */
        private const val PREVIEW_LOOK = """
            uniform shader content;
            uniform float2 size;
            half4 main(float2 p) {
                float3 c = float3(content.eval(p).rgb);
                c = clamp((c * 0.62 + c * c * (3.0 - 2.0 * c) * 0.38) * 1.03, 0.0, 1.0);
                float y = dot(c, float3(0.299, 0.587, 0.114));
                c = y + (c - y) * 1.12;
                float dark = max(0.0, 1.0 - y / 0.43);
                float cb = -0.0137 * dark;
                float cr = -0.0196 * dark;
                c += float3(1.402 * cr, -0.344 * cb - 0.714 * cr, 1.772 * cb);
                float2 d = (p / size - 0.5) * 2.0;
                float r2 = dot(d, d) * 0.5;
                c *= 1.0 - 0.06 * r2 * r2;
                return half4(half3(clamp(c, 0.0, 1.0)), 1.0);
            }
        """
    }
}
