package com.example.fzlook

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

private enum class Knob(val label: String) { ISO("ISO"), SHUTTER("SHUTTER"), EV("EV"), FOCUS("FOCUS"), WB("WB") }

class MainActivity : AppCompatActivity(), CameraController.Events, PhotoQueue.Listener {

    private val preview by lazy { findViewById<TextureView>(R.id.preview) }
    private val finder by lazy { findViewById<FinderFrame>(R.id.finder) }
    private val blink by lazy { findViewById<View>(R.id.blink) }
    private val focusRing by lazy { findViewById<View>(R.id.focusRing) }
    private val countdown by lazy { findViewById<TextView>(R.id.countdown) }
    private val info by lazy { findViewById<TextView>(R.id.info) }
    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val lastPhoto by lazy { findViewById<ImageButton>(R.id.lastPhoto) }
    private val shutter by lazy { findViewById<ShutterButton>(R.id.shutter) }
    private val flash by lazy { findViewById<ImageButton>(R.id.flash) }
    private val timer by lazy { findViewById<ImageButton>(R.id.timer) }
    private val dial by lazy { findViewById<DialView>(R.id.dial) }
    private val chips by lazy {
        mapOf(
            Knob.ISO to R.id.proIso, Knob.SHUTTER to R.id.proShutter, Knob.EV to R.id.proEv,
            Knob.FOCUS to R.id.proFocus, Knob.WB to R.id.proWb
        ).mapValues { findViewById<TextView>(it.value) }
    }
    private val sheet by lazy { findViewById<View>(R.id.sheet) }
    private val scrim by lazy { findViewById<View>(R.id.scrim) }
    private val zoomChips by lazy {
        mapOf(1f to R.id.zoom28, 1.5f to R.id.zoom42, 2f to R.id.zoom56).mapValues { findViewById<TextView>(it.value) }
    }

    private var camera: CameraController? = null
    private lateinit var queue: PhotoQueue
    private var settings = CameraSettings()
    private var timerSeconds = 0
    private var secondsLeft = 0
    private var rotation = 0
    private var resumed = false
    private var sounds = true
    private var knob = Knob.ISO
    private var nowIso = 0
    private var nowNs = 0L
    private var offBy = 0f // stops from an average brightness, fully manual only
    private var longExposure = false
    private val handler = Handler(Looper.getMainLooper())
    private val sound = MediaActionSound()
    private val saved by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private lateinit var orientation: OrientationEventListener

    private val closeSheet = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showSheet(false)
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openCamera() else toast("FZ Look needs the camera. Allow it in the phone's settings.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        queue = PhotoQueue.get(this)
        onBackPressedDispatcher.addCallback(this, closeSheet)

        settings = settings.copy(
            flash = Flash.entries.getOrElse(saved.getInt("flash", 0)) { Flash.OFF },
            keepDng = saved.getBoolean("dng", true),
            dateStamp = saved.getBoolean("stamp", false),
            compare = saved.getBoolean("compare", false)
        )
        timerSeconds = saved.getInt("timer", 0)
        sounds = saved.getBoolean("sound", true)
        finder.grid = saved.getBoolean("grid", false)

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
                if (degrees == ORIENTATION_UNKNOWN) return
                // Turn only when clearly past the corner, so icons do not flicker at 45 degrees.
                val off = abs((degrees - rotation + 540) % 360 - 180)
                if (off > 55) turnTo((degrees + 45) / 90 * 90 % 360)
            }
        }

        shutter.setOnClickListener { press() }
        lastPhoto.setOnClickListener { startActivity(Intent(this, GalleryActivity::class.java)) }
        setUpTopBar()
        setUpSheet()
        setUpGestures()
        zoomChips.forEach { (zoom, chip) -> chip.setOnClickListener { tick(it); zoomTo(zoom) } }
        zoomTo(1f)
        findViewById<View>(R.id.modeAuto).setOnClickListener { tick(it); setPro(false) }
        findViewById<View>(R.id.modePro).setOnClickListener { tick(it); setPro(true) }
        chips.forEach { (k, chip) -> chip.setOnClickListener { tick(it); knob = k; showMode() } }
        showMode()
    }

    // ---- Controls ----

    private fun tick(view: View) = view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

    /** The screen stays upright; the icons turn with the phone instead. */
    private fun turnTo(degrees: Int) {
        rotation = degrees
        for (view in listOf(flash, timer, findViewById(R.id.options), lastPhoto) + zoomChips.values) {
            var by = (-degrees - view.rotation) % 360
            if (by > 180) by -= 360 else if (by < -180) by += 360
            view.animate().rotationBy(by).setDuration(220).start()
        }
    }

    private fun setUpTopBar() {
        flash.setOnClickListener {
            tick(it)
            // Automatic flash needs automatic exposure.
            val next = Flash.entries[(settings.flash.ordinal + 1) % 3]
            change(settings.copy(flash = if (settings.ownExposure && next == Flash.AUTO) Flash.ON else next))
            showTopBar()
        }
        timer.setOnClickListener {
            tick(it)
            timerSeconds = when (timerSeconds) { 0 -> 2; 2 -> 10; else -> 0 }
            saved.edit().putInt("timer", timerSeconds).apply()
            showTopBar()
        }
        showTopBar()
    }

    private fun showTopBar() {
        val lit = ColorStateList.valueOf(getColor(R.color.accent))
        val plain = ColorStateList.valueOf(getColor(R.color.text))
        val (icon, name) = when (settings.flash) {
            Flash.OFF -> R.drawable.ic_flash_off to "Flash off"
            Flash.AUTO -> R.drawable.ic_flash_auto to "Flash automatic"
            Flash.ON -> R.drawable.ic_flash_on to "Flash on"
        }
        flash.setImageResource(icon)
        flash.contentDescription = name
        flash.imageTintList = if (settings.flash == Flash.OFF) plain else lit
        timer.contentDescription = if (timerSeconds == 0) "Timer off" else "Timer $timerSeconds seconds"
        timer.imageTintList = if (timerSeconds == 0) plain else lit
        findViewById<TextView>(R.id.timerBadge).text = if (timerSeconds == 0) "" else "$timerSeconds"
    }

    private fun setUpSheet() {
        fun option(id: Int, on: Boolean, key: String, action: (Boolean) -> Unit) =
            findViewById<SwitchCompat>(id).run {
                isChecked = on
                setOnCheckedChangeListener { view, checked ->
                    tick(view)
                    saved.edit().putBoolean(key, checked).apply()
                    action(checked)
                }
            }
        option(R.id.optGrid, finder.grid, "grid") { finder.grid = it }
        option(R.id.optStamp, settings.dateStamp, "stamp") { change(settings.copy(dateStamp = it)) }
        option(R.id.optSound, sounds, "sound") { sounds = it }
        option(R.id.optDng, settings.keepDng, "dng") { change(settings.copy(keepDng = it)) }
        option(R.id.optCompare, settings.compare, "compare") { change(settings.copy(compare = it)) }
        findViewById<View>(R.id.optCheck).setOnClickListener { checkPhone() }
        findViewById<View>(R.id.options).setOnClickListener { tick(it); showSheet(true) }
        scrim.setOnClickListener { showSheet(false) }
    }

    private fun showSheet(show: Boolean) {
        closeSheet.isEnabled = show
        if (show) {
            scrim.alpha = 0f
            scrim.visibility = View.VISIBLE
            sheet.visibility = View.INVISIBLE
            sheet.post {
                sheet.translationY = sheet.height.toFloat()
                sheet.visibility = View.VISIBLE
                sheet.animate().translationY(0f).setDuration(240).withEndAction(null).start()
            }
            scrim.animate().alpha(1f).setDuration(240).withEndAction(null).start()
        } else {
            sheet.animate().translationY(sheet.height.toFloat()).setDuration(180)
                .withEndAction { sheet.visibility = View.GONE }.start()
            scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        }
    }

    private fun checkPhone() {
        toast("Checking...")
        thread {
            val report = try {
                CameraController.describePhone(applicationContext)
            } catch (e: Exception) {
                "The check failed: ${e.message}"
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                AlertDialog.Builder(this).setTitle("Phone cameras").setMessage(report)
                    .setPositiveButton("Copy") { _, _ ->
                        getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Phone cameras", report))
                    }.setNegativeButton("Close", null).show()
            }
        }
    }

    private fun setPro(on: Boolean) {
        if (on == (settings.pro != null)) return
        change(settings.copy(pro = if (on) lastPro else null, ev = 0f))
        showMode()
    }

    /** Changes one Pro setting and remembers them all for the next visit to Pro. */
    private fun changePro(edit: (Pro) -> Pro) {
        val pro = edit(settings.pro ?: return)
        lastPro = pro
        val flash = if (pro.ownExposure && settings.flash == Flash.AUTO) Flash.OFF else settings.flash
        change(settings.copy(pro = pro, flash = flash))
        showTopBar()
        showChips()
    }

    /** Auto has one dial, for brightness. Pro has five settings that take turns on it. */
    private fun showMode() {
        val pro = settings.pro
        findViewById<TextView>(R.id.modeAuto).setTextColor(getColor(if (pro == null) R.color.accent else R.color.dim))
        findViewById<TextView>(R.id.modePro).setTextColor(getColor(if (pro != null) R.color.accent else R.color.dim))
        findViewById<View>(R.id.proRow).visibility = if (pro == null) View.GONE else View.VISIBLE
        showChips()
        if (pro == null) return showBrightnessDial("BRIGHTNESS")
        val auto = "AUTO"
        when (knob) {
            Knob.EV -> showBrightnessDial("EV")
            Knob.ISO -> dial.show("ISO", listOf(auto) + Steps.iso.map { "$it" }, Steps.iso.indexOf(pro.iso) + 1, 0,
                { it == 0 || it % 3 == 1 }) { at -> changePro { it.copy(iso = Steps.iso.getOrNull(at - 1)) } }
            Knob.SHUTTER -> dial.show("SHUTTER", listOf(auto) + Steps.shutterNs.map(Steps::shutterName),
                Steps.shutterNs.indexOf(pro.exposureNs) + 1, 0,
                { it % 3 == 0 }) { at -> changePro { it.copy(exposureNs = Steps.shutterNs.getOrNull(at - 1)) } }
            Knob.FOCUS -> {
                val steps = Steps.focus(camera?.closestFocus ?: 10f)
                dial.show("FOCUS", listOf(auto) + steps.map(Steps::focusName), steps.indexOf(pro.focus) + 1, 0,
                    { it == 0 || it % 6 == 1 }) { at -> changePro { it.copy(focus = steps.getOrNull(at - 1)) } }
            }
            Knob.WB -> dial.show("WB", listOf(auto) + Steps.kelvin.map { "${it}K" }, Steps.kelvin.indexOf(pro.kelvin) + 1, 0,
                { it == 0 || it % 5 == 3 }) { at -> changePro { it.copy(kelvin = Steps.kelvin.getOrNull(at - 1)) } }
        }
    }

    private fun showBrightnessDial(title: String) {
        val steps = (-20..20).toList() // tenths of a stop
        dial.show(title, steps.map(::stops), (settings.ev * 10).roundToInt() + 20, 20, { it % 5 == 0 }) {
            change(settings.copy(ev = steps[it] / 10f))
            showChips()
        }
    }

    private fun stops(tenths: Int) = if (tenths == 0) "0" else String.format(Locale.US, "%+.1f", tenths / 10f)

    /** Yellow marks a setting fixed by hand. White ones are automatic and show what the phone chose. */
    private fun showChips() {
        val pro = settings.pro ?: return
        for ((k, chip) in chips) {
            val (value, fixed) = when (k) {
                Knob.ISO -> (if (nowIso > 0) "${pro.iso ?: nowIso}" else "-") to (pro.iso != null)
                Knob.SHUTTER -> Steps.shutterName(pro.exposureNs ?: nowNs) to (pro.exposureNs != null)
                // With ISO and shutter both fixed there is nothing left to adjust, so EV becomes a light meter.
                Knob.EV -> if (pro.fullyManual) stops((offBy * 10).roundToInt().coerceIn(-50, 50)) to false
                else stops((settings.ev * 10).roundToInt()) to (settings.ev != 0f)
                Knob.FOCUS -> (pro.focus?.let(Steps::focusName) ?: "Auto") to (pro.focus != null)
                Knob.WB -> (pro.kelvin?.let { "${it}K" } ?: "Auto") to (pro.kelvin != null)
            }
            val name = if (k == Knob.EV && pro.fullyManual) "METER" else k.label
            chip.text = SpannableStringBuilder("$name\n$value").apply {
                setSpan(RelativeSizeSpan(.72f), 0, name.length, 0)
                setSpan(ForegroundColorSpan(getColor(if (k == knob) R.color.accent else R.color.dim)), 0, name.length, 0)
                setSpan(ForegroundColorSpan(getColor(if (fixed) R.color.accent else R.color.text)), name.length, length, 0)
            }
            chip.contentDescription = "$name $value" + if (fixed) ", set by hand" else ""
            chip.isSelected = k == knob
        }
    }

    /** With a fixed ISO or shutter the phone stops metering, so the app measures the preview itself. */
    private val measure = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 200)
            if (!settings.ownExposure || longExposure || !preview.isAvailable) return
            val small = preview.getBitmap(24, 32) ?: return
            val pixels = IntArray(24 * 32)
            small.getPixels(pixels, 0, 24, 0, 0, 24, 32)
            small.recycle()
            var sum = 0.0
            for (p in pixels) {
                val v = (.299 * (p shr 16 and 255) + .587 * (p shr 8 and 255) + .114 * (p and 255)) / 255
                sum += log2(v.pow(2.2) + .002)
            }
            offBy = (sum / pixels.size - log2(.16)).toFloat()
            camera?.meter(offBy)
        }
    }

    @SuppressLint("ClickableViewAccessibility") // the zoom chips and shutter cover the same actions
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
                focusRing.x = e.x - focusRing.width / 2f
                focusRing.y = e.y - focusRing.height / 2f
                focusRing.alpha = 1f
                focusRing.scaleX = 1.35f
                focusRing.scaleY = 1.35f
                focusRing.visibility = View.VISIBLE
                focusRing.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(160).start()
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
        // Past 3x a crop of this sensor has too few pixels left to look like a photo.
        change(settings.copy(zoom = value.coerceIn(1f, 3f)))
        zoomChips.forEach { (zoom, chip) ->
            chip.setTextColor(getColor(if (abs(zoom - settings.zoom) < .03f) R.color.accent else R.color.text))
        }
    }

    private fun change(new: CameraSettings) {
        settings = new
        saved.edit().putInt("flash", new.flash.ordinal).apply()
        camera?.update(new)
    }

    /** Approximates the look live. Softness and noise only exist in the saved photo. */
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
        handler.post(measure)
        queue.listener = this
        showNewestPhoto()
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
        handler.removeCallbacks(measure)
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
            val c = camera ?: CameraController(applicationContext, this).also { camera = it }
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
        if (event.repeatCount == 0) {
            tick(shutter)
            press()
        }
        return true
    }

    private fun press() {
        when {
            longExposure -> camera?.finishLongExposure()
            secondsLeft > 0 -> cancelTimer()
            timerSeconds > 0 -> {
                secondsLeft = timerSeconds
                count.run()
            }
            else -> camera?.takePhoto(rotation)
        }
    }

    private val count = object : Runnable {
        override fun run() {
            if (secondsLeft == 0) {
                countdown.visibility = View.GONE
                camera?.takePhoto(rotation)
                return
            }
            countdown.text = secondsLeft.toString()
            countdown.visibility = View.VISIBLE
            countdown.scaleX = 1.3f
            countdown.scaleY = 1.3f
            countdown.animate().scaleX(1f).scaleY(1f).setDuration(250).start()
            tick(countdown)
            secondsLeft--
            handler.postDelayed(this, 1000)
        }
    }

    private fun cancelTimer() {
        handler.removeCallbacks(count)
        secondsLeft = 0
        countdown.visibility = View.GONE
    }

    override fun onExposure(iso: Int, exposureNs: Long) {
        if (longExposure) return // its message stays up
        nowIso = iso
        nowNs = exposureNs
        val zoom = "${(28 * settings.zoom).roundToInt()}mm"
        // Pro shows these on its own buttons.
        info.text = if (settings.pro != null) zoom else "${Steps.shutterName(exposureNs)}  ISO $iso  $zoom"
        showChips()
    }

    override fun onLongExposure(done: Float) {
        longExposure = done < 1
        shutter.progress = if (longExposure) done else null
        info.text = if (longExposure) "Hold still. Press again to finish early." else ""
    }

    override fun onFocus(success: Boolean) {
        focusRing.setBackgroundResource(if (success) R.drawable.focus_ring_ok else R.drawable.focus_ring)
        if (success) tick(focusRing)
        focusRing.animate().alpha(0f).setStartDelay(600).setDuration(300).start()
    }

    /** The moment of the photo: a blink, a click, and a stand-in thumbnail straight away. */
    override fun onCaptured() {
        if (sounds) sound.play(MediaActionSound.SHUTTER_CLICK)
        blink.animate().cancel()
        blink.alpha = 1f
        blink.animate().alpha(0f).setStartDelay(50).setDuration(160).start()
        val w = 168
        if (preview.isAvailable) preview.getBitmap(w, w * 4 / 3)?.let { full ->
            popThumbnail(Bitmap.createBitmap(full, 0, (full.height - w) / 2, w, w))
        }
    }

    private fun popThumbnail(bitmap: Bitmap) {
        lastPhoto.setImageBitmap(bitmap)
        lastPhoto.scaleX = .7f
        lastPhoto.scaleY = .7f
        lastPhoto.animate().scaleX(1f).scaleY(1f).setDuration(220).start()
    }

    override fun onBusy(busy: Boolean) {
        shutter.busy = busy
        if (!busy) {
            longExposure = false
            shutter.progress = null
        }
        shutter.stateDescription = if (busy) "Saving, press again to queue another photo" else null
    }

    override fun onShotReady(file: File) = queue.enqueue(file)

    override fun onError(message: String) = toast(message)

    override fun onQueueChanged(waiting: Int) {
        status.text = when (waiting) {
            0 -> ""
            1 -> "Developing"
            else -> "Developing $waiting"
        }
    }

    override fun onPhotoSaved(uri: Uri, millis: Long) = showThumbnail(uri)

    override fun onPhotoFailed(message: String) = toast("A photo could not be processed: $message")

    private fun showNewestPhoto() = thread {
        val newest = Photos.all(applicationContext).firstOrNull()
        handler.post { if (newest != null) showThumbnail(newest) else lastPhoto.setImageDrawable(null) }
    }

    private fun showThumbnail(uri: Uri) {
        thread {
            val bitmap = try {
                contentResolver.loadThumbnail(uri, Size(256, 256), null)
            } catch (e: java.io.IOException) {
                return@thread // deleted meanwhile
            }
            handler.post { if (!isDestroyed) lastPhoto.setImageBitmap(bitmap) }
        }
    }

    private fun toast(message: String) {
        if (!isDestroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private var lastPro = Pro()

        /** The phone's preview already has contrast, so this adds only part of the engine's curve. */
        private const val PREVIEW_LOOK = """
            uniform shader content;
            uniform float2 size;
            half4 main(float2 p) {
                float3 c = float3(content.eval(p).rgb);
                c = clamp((c * 0.7 + c * c * (3.0 - 2.0 * c) * 0.3) * 1.03, 0.0, 1.0);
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
