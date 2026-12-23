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
import kotlin.math.roundToInt

private enum class Knob(val label: String) {
    ISO("ISO"), SHUTTER("SHUTTER"), EV("EV"), FOCUS("FOCUS"), WB("WB"),
    PRESET("LOOK"), SOFTNESS("SOFTNESS"), GRAIN("GRAIN"), COLOUR("COLOUR"), CONTRAST("CONTRAST")
}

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
            Knob.FOCUS to R.id.proFocus, Knob.WB to R.id.proWb,
            Knob.PRESET to R.id.lookPreset, Knob.SOFTNESS to R.id.lookSoft, Knob.GRAIN to R.id.lookGrain,
            Knob.COLOUR to R.id.lookColour, Knob.CONTRAST to R.id.lookContrast
        ).mapValues { findViewById<TextView>(it.value) }
    }
    private val sheet by lazy { findViewById<View>(R.id.sheet) }
    private val scrim by lazy { findViewById<View>(R.id.scrim) }
    private val zoomChips by lazy {
        mapOf(1f to R.id.zoom28, 1.5f to R.id.zoom42, 2f to R.id.zoom56).mapValues { findViewById<TextView>(it.value) }
    }
    private val wideChip by lazy { findViewById<TextView>(R.id.zoomWide) }
    private val teleChip by lazy { findViewById<TextView>(R.id.zoomTele) }
    private val lookButton by lazy { findViewById<TextView>(R.id.look) }

    private var camera: CameraController? = null
    private lateinit var queue: PhotoQueue
    private var settings = CameraSettings()
    private var timerSeconds = 0
    private var secondsLeft = 0
    private var rotation = 0
    private var resumed = false
    private var sounds = true
    private var proKnob = Knob.ISO
    private var lookKnob = Knob.PRESET
    private var looking = false // the look panel is open
    private var lastPro = Pro()
    private var myTaste: Taste? = null
    private var now: Reading? = null
    private var stops: Float? = null // the preview's brightness against an ordinary photo
    private var lastMillis = 0L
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
        restore()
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
        zoomChips.forEach { (zoom, chip) -> chip.setOnClickListener { tick(it); zoomTo(zoom, null) } }
        zoomTo(1f, null)
        findViewById<View>(R.id.modeAuto).setOnClickListener { tick(it); setPro(false) }
        findViewById<View>(R.id.modePro).setOnClickListener { tick(it); setPro(true) }
        chips.forEach { (k, chip) ->
            chip.setOnClickListener {
                tick(it)
                when {
                    k == Knob.EV && settings.pro?.fullyManual == true ->
                        toast("With ISO and shutter both set by hand, this shows how bright the photo will be.")
                    k >= Knob.PRESET -> { lookKnob = k; showMode() }
                    else -> { proKnob = k; showMode() }
                }
            }
        }
        lookButton.setOnClickListener { tick(it); looking = !looking; showMode() }
        showMode()
    }

    /** Pro settings and the look come back after a restart. */
    private fun restore() {
        fun taste(text: String?) = text?.split(",")?.mapNotNull { it.toIntOrNull()?.coerceIn(0, 200) }
            ?.takeIf { it.size == 4 }?.let { Taste(it[0], it[1], it[2], it[3]) }
        myTaste = taste(saved.getString("myLook", null))
        lastPro = Pro(
            saved.getInt("proIso", 0).takeIf { it > 0 }, saved.getLong("proNs", 0).takeIf { it > 0 },
            saved.getFloat("proFocus", -1f).takeIf { it >= 0 }, saved.getInt("proKelvin", 0).takeIf { it > 0 }
        )
        settings = settings.copy(
            taste = taste(saved.getString("look", null)) ?: Taste(),
            pro = if (saved.getBoolean("pro", false)) lastPro else null
        )
        if (settings.ownExposure && settings.flash == Flash.AUTO) settings = settings.copy(flash = Flash.OFF)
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
        findViewById<View>(R.id.optRetry).setOnClickListener { tick(it); queue.retryFailed(); showSheet(false) }
    }

    private fun showSheet(show: Boolean) {
        closeSheet.isEnabled = show
        if (show) {
            val failed = queue.failed().size
            findViewById<TextView>(R.id.optRetry).run {
                visibility = if (failed > 0) View.VISIBLE else View.GONE
                text = if (failed == 1) "Try again: 1 unfinished photo" else "Try again: $failed unfinished photos"
            }
            findViewById<TextView>(R.id.version).text = "Version " + packageManager.getPackageInfo(packageName, 0).versionName +
                if (lastMillis > 0) String.format(Locale.US, "  -  last photo developed in %.1f s", lastMillis / 1000f) else ""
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
        looking = false
        if (on != (settings.pro != null)) {
            saved.edit().putBoolean("pro", on).apply()
            change(settings.copy(pro = if (on) lastPro else null, ev = 0f))
        }
        showMode()
    }

    /** Changes one Pro setting and remembers them all for the next visit to Pro. */
    private fun changePro(edit: (Pro) -> Pro) {
        val pro = edit(settings.pro ?: return)
        lastPro = pro
        saved.edit().putInt("proIso", pro.iso ?: 0).putLong("proNs", pro.exposureNs ?: 0)
            .putFloat("proFocus", pro.focus ?: -1f).putInt("proKelvin", pro.kelvin ?: 0).apply()
        val flash = if (pro.ownExposure && settings.flash == Flash.AUTO) Flash.OFF else settings.flash
        change(settings.copy(pro = pro, flash = flash, ev = if (pro.fullyManual) 0f else settings.ev))
        showTopBar()
        showChips()
    }

    private fun changeTaste(taste: Taste, mine: Boolean) {
        fun text(t: Taste) = "${t.softness},${t.grain},${t.colour},${t.contrast}"
        if (mine) myTaste = taste
        saved.edit().putString("look", text(taste)).putString("myLook", myTaste?.let(::text)).apply()
        change(settings.copy(taste = taste))
        if (preview.width > 0) showLook(preview.width, preview.height)
        showChips()
    }

    private fun looks() = LOOKS + listOfNotNull(myTaste?.let { "Mine" to it })
    private fun lookName() = looks().firstOrNull { it.second == settings.taste }?.first ?: "Mine"

    /** Auto has one dial, for brightness. Pro and the look have five settings that take turns on it. */
    private fun showMode() {
        val pro = settings.pro
        findViewById<TextView>(R.id.modeAuto).setTextColor(getColor(if (pro == null) R.color.accent else R.color.dim))
        findViewById<TextView>(R.id.modePro).setTextColor(getColor(if (pro != null) R.color.accent else R.color.dim))
        findViewById<View>(R.id.proRow).visibility = if (pro == null || looking) View.GONE else View.VISIBLE
        findViewById<View>(R.id.lookRow).visibility = if (looking) View.VISIBLE else View.GONE
        if (pro?.fullyManual == true && proKnob == Knob.EV) proKnob = Knob.ISO
        showChips()
        when {
            looking -> showLookDial()
            pro == null -> showBrightnessDial("BRIGHTNESS")
            proKnob == Knob.EV -> showBrightnessDial("EV")
            proKnob == Knob.FOCUS && lens()?.focuses == false ->
                dial.show("FOCUS", listOf("FIXED"), 0, false, { false }, onTap = {}) {}
            else -> showProDial(pro)
        }
    }

    private fun lens() = settings.lens ?: camera?.lenses?.main
    private fun isoSteps() = lens()?.isoRange?.let { r -> Steps.iso.filter { it in r } } ?: Steps.iso
    private fun shutterSteps() = Steps.shutterNs.filter { it >= (lens()?.timeRange?.lower ?: 0L) }
    private fun focusSteps() = Steps.focus(lens()?.closestFocus ?: 10f)

    /** Where the phone's own choice sits on the dial, so that rolling starts from there. */
    private fun automaticPosition(): Int {
        val now = now
        return when (proKnob) {
            Knob.ISO -> Steps.nearest(isoSteps().map { it.toDouble() }, (now?.iso ?: 200).toDouble())
            Knob.SHUTTER -> Steps.nearest(shutterSteps().map { it / 1e9 }, (now?.exposureNs ?: 16_666_666L) / 1e9)
            Knob.FOCUS -> (now?.focus ?: 0f).let { f -> focusSteps().let { s -> s.indices.minBy { abs(s[it] - f) } } }
            else -> Steps.nearest(Steps.kelvin.map { it.toDouble() }, (now?.kelvin ?: 5500).toDouble())
        }
    }

    private fun showProDial(pro: Pro) {
        fun <T> dialFor(title: String, steps: List<T>, chosen: T?, name: (T) -> String, major: (Int) -> Boolean, set: (Pro, T?) -> Pro) =
            dial.show(
                title, steps.map(name), if (chosen == null) automaticPosition() else maxOf(0, steps.indexOf(chosen)),
                chosen == null, major, onTap = { changePro { set(it, null) }; showMode() }
            ) { at -> changePro { set(it, steps[at]) } }
        when (proKnob) {
            Knob.ISO -> dialFor("ISO", isoSteps(), pro.iso, { "$it" }, { it % 3 == 0 }) { p, v -> p.copy(iso = v) }
            Knob.SHUTTER -> dialFor("SHUTTER", shutterSteps(), pro.exposureNs, Steps::shutterName, { it % 3 == 0 }) { p, v ->
                p.copy(exposureNs = v)
            }
            Knob.FOCUS -> dialFor("FOCUS", focusSteps(), pro.focus, Steps::focusName, { it % 6 == 0 }) { p, v -> p.copy(focus = v) }
            else -> dialFor("WB", Steps.kelvin, pro.kelvin, { "${it}K" }, { it % 5 == 2 }) { p, v -> p.copy(kelvin = v) }
        }
    }

    private fun showBrightnessDial(title: String) {
        val steps = (-20..20).toList() // tenths of a stop
        dial.show(
            title, steps.map(::stopsText), (settings.ev * 10).roundToInt() + 20, false, { it % 5 == 0 },
            onTap = { dial.rollTo(20) }
        ) {
            change(settings.copy(ev = steps[it] / 10f))
            showChips()
        }
    }

    private fun showLookDial() {
        if (lookKnob == Knob.PRESET) {
            val looks = looks()
            val at = looks.indexOfFirst { it.second == settings.taste }
            dial.show("LOOK", looks.map { it.first }, at, false, { true }, 84f, onTap = { dial.rollTo(0) }) {
                changeTaste(looks[it].second, mine = false)
            }
            return
        }
        val steps = (0..20).map { it * 10 }
        dial.show(
            lookKnob.label, steps.map { "$it" }, amount(lookKnob) / 10, false, { it % 5 == 0 }, onTap = { dial.rollTo(10) }
        ) { at ->
            val t = settings.taste
            changeTaste(
                when (lookKnob) {
                    Knob.SOFTNESS -> t.copy(softness = steps[at])
                    Knob.GRAIN -> t.copy(grain = steps[at])
                    Knob.COLOUR -> t.copy(colour = steps[at])
                    else -> t.copy(contrast = steps[at])
                }, mine = true
            )
        }
    }

    private fun amount(k: Knob) = when (k) {
        Knob.SOFTNESS -> settings.taste.softness
        Knob.GRAIN -> settings.taste.grain
        Knob.COLOUR -> settings.taste.colour
        else -> settings.taste.contrast
    }

    private fun stopsText(tenths: Int) = if (tenths == 0) "0" else String.format(Locale.US, "%+.1f", tenths / 10f)

    /** Yellow marks a setting fixed by hand. White ones are automatic and show what the phone chose. */
    private fun showChips() {
        lookButton.text = lookName()
        lookButton.contentDescription = "Look: ${lookName()}"
        lookButton.setTextColor(getColor(if (looking) R.color.accent else R.color.text))
        val pro = settings.pro ?: Pro()
        val now = now
        for ((k, chip) in chips) {
            if ((k >= Knob.PRESET) != looking) continue // not on screen
            val (value, fixed) = when (k) {
                Knob.ISO -> "${pro.iso ?: now?.iso ?: "-"}" to (pro.iso != null)
                Knob.SHUTTER -> Steps.shutterName(pro.exposureNs ?: now?.exposureNs ?: 0) to (pro.exposureNs != null)
                // With ISO and shutter both fixed there is nothing left to adjust, so EV becomes a light meter.
                Knob.EV -> if (pro.fullyManual) {
                    val off = (stops ?: 0f) + (now?.missing ?: 0f)
                    stopsText((off * 10).roundToInt().coerceIn(-50, 50)) to false
                } else stopsText((settings.ev * 10).roundToInt()) to (settings.ev != 0f)
                Knob.FOCUS -> if (lens()?.focuses == false) "Fixed" to false
                else (pro.focus?.let(Steps::focusName) ?: "Auto") to (pro.focus != null)
                Knob.WB -> (pro.kelvin?.let { "${it}K" } ?: "Auto") to (pro.kelvin != null)
                Knob.PRESET -> lookName() to false
                else -> "${amount(k)}" to (amount(k) != 100)
            }
            val name = if (k == Knob.EV && pro.fullyManual) "METER" else k.label
            val chosen = k == if (looking) lookKnob else proKnob
            chip.text = SpannableStringBuilder("$name\n$value").apply {
                setSpan(RelativeSizeSpan(.72f), 0, name.length, 0)
                setSpan(ForegroundColorSpan(getColor(if (chosen) R.color.accent else R.color.dim)), 0, name.length, 0)
                setSpan(ForegroundColorSpan(getColor(if (fixed) R.color.accent else R.color.text)), name.length, length, 0)
            }
            chip.contentDescription = "$name $value" + if (fixed) ", set by hand" else ""
            chip.isSelected = chosen
        }
    }

    /** Measures the preview: photos are developed to match it, and Pro's automatic half steers by it. */
    private val measure = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 200)
            if (longExposure || now == null || !preview.isAvailable) return
            val small = preview.getBitmap(32, 32 * 4 / 3) ?: return
            val pixels = IntArray(small.width * small.height)
            small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
            val measured = ColorMath.stopsOf(pixels, small.width, small.height)
            small.recycle()
            stops = measured
            if (settings.ownExposure) camera?.meter(measured)
        }
    }

    @SuppressLint("ClickableViewAccessibility") // the zoom chips and shutter cover the same actions
    private fun setUpGestures() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomTo(settings.zoom * d.scaleFactor, settings.lens)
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

    /** [lens] is null for the main one. Pinching stays on a lens; the buttons change it. */
    private fun zoomTo(value: Float, lens: Lens?) {
        val lenses = camera?.lenses
        val range = when {
            lens == null -> 1f..3f // past 3x a crop of this sensor has too few pixels left
            lens === lenses?.wide -> WIDE_ZOOM..1f
            else -> teleZoom(lens)..5f // 140 mm, where the FZ55 ends too
        }
        val switched = lens !== settings.lens
        if (switched) forgetReading()
        change(settings.copy(lens = lens, zoom = value.coerceIn(range)))
        fun mark(chip: TextView, on: Boolean) = chip.setTextColor(getColor(if (on) R.color.accent else R.color.text))
        zoomChips.forEach { (zoom, chip) -> mark(chip, lens == null && abs(zoom - settings.zoom) < .03f) }
        mark(wideChip, lens != null && lens === lenses?.wide)
        mark(teleChip, lens != null && lens === lenses?.tele)
        if (switched) showMode() // the other lens has other limits
    }

    private fun teleZoom(tele: Lens) = tele.mm / 28 * 1.03f

    private fun showLensButtons(lenses: Lenses) {
        lenses.wide?.let { wide ->
            wideChip.visibility = View.VISIBLE
            wideChip.setOnClickListener { tick(it); zoomTo(WIDE_ZOOM, wide) }
        }
        lenses.tele?.let { tele ->
            val mm = (28 * teleZoom(tele)).roundToInt()
            teleChip.text = "$mm"
            teleChip.contentDescription = "Telephoto, $mm millimetres"
            teleChip.visibility = View.VISIBLE
            teleChip.setOnClickListener { tick(it); zoomTo(teleZoom(tele), tele) }
        }
    }

    /** What was measured before the camera restarted says nothing about the new picture. */
    private fun forgetReading() {
        now = null
        stops = null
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
        shader.setFloatUniform("colour", settings.taste.colour / 100f)
        shader.setFloatUniform("contrast", settings.taste.contrast / 100f)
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
            val c = camera ?: CameraController(applicationContext, this).also {
                camera = it
                showLensButtons(it.lenses)
                showMode()
            }
            forgetReading()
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
            else -> camera?.takePhoto(rotation, stops)
        }
    }

    private val count = object : Runnable {
        override fun run() {
            if (secondsLeft == 0) {
                countdown.visibility = View.GONE
                camera?.takePhoto(rotation, stops)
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

    override fun onExposure(now: Reading) {
        if (longExposure) return // its message stays up
        this.now = now
        val zoom = "${(28 * settings.zoom).roundToInt()}mm"
        val pro = settings.pro
        val fixed = pro != null && !looking && when (proKnob) {
            Knob.ISO -> pro.iso != null
            Knob.SHUTTER -> pro.exposureNs != null
            Knob.FOCUS -> pro.focus != null
            Knob.WB -> pro.kelvin != null
            else -> false
        }
        // Pro shows the exposure on its own buttons.
        info.text = when {
            fixed -> "$zoom  tap the dial for AUTO"
            pro != null -> zoom
            else -> "${Steps.shutterName(now.exposureNs)}  ISO ${now.iso}  $zoom"
        }
        if (pro != null && !looking && proKnob != Knob.EV && lens()?.let { proKnob != Knob.FOCUS || it.focuses } != false) {
            dial.follow(automaticPosition())
        }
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

    override fun onPhotoSaved(uri: Uri, millis: Long) {
        lastMillis = millis
        showThumbnail(uri)
    }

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
        private const val WIDE_ZOOM = .5f

        /** Softness, grain, colour, contrast. */
        private val LOOKS = listOf(
            "FZ55" to Taste(), "Crisp" to Taste(30, 50, 100, 100), "Dreamy" to Taste(160, 60, 90, 70),
            "Gritty" to Taste(100, 180, 110, 140), "Vivid" to Taste(80, 80, 140, 120), "Mono" to Taste(90, 140, 0, 120)
        )

        /** The phone's preview already has contrast, so this adds only part of the engine's curve. */
        private const val PREVIEW_LOOK = """
            uniform shader content;
            uniform float2 size;
            uniform float colour;
            uniform float contrast;
            half4 main(float2 p) {
                float3 c = float3(content.eval(p).rgb);
                c = clamp(mix(c, c * c * (3.0 - 2.0 * c), 0.3 * contrast) * 1.03, 0.0, 1.0);
                float y = dot(c, float3(0.299, 0.587, 0.114));
                c = y + (c - y) * 1.12 * colour;
                float dark = max(0.0, 1.0 - y / 0.43) * min(1.0, colour);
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
