package com.example.fzlook

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/** Holds the preview at 3:4 and draws the grid lines. */
class FinderFrame(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    var grid = false
        set(value) {
            field = value
            invalidate()
        }
    private val line = Paint().apply {
        color = 0x59FFFFFF
        strokeWidth = resources.displayMetrics.density
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        val fits = w * 4 <= h * 3
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(if (fits) w else h * 3 / 4, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(if (fits) w * 4 / 3 else h, MeasureSpec.EXACTLY)
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!grid) return
        for (i in 1..2) {
            canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), line)
            canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, line)
        }
    }
}

/** A ruler you roll with a thumb. Every mark is a setting, and each one clicks. */
class DialView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private var gap = 16 * dp
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * dp; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val smallText = 12 * resources.displayMetrics.scaledDensity
    private val bigText = 14 * resources.displayMetrics.scaledDensity
    private var title = ""
    private var labels = listOf("")
    private var auto = false
    private var onTap: () -> Unit = {}
    private var numbered: (Int) -> Boolean = { true }
    private var position = 0f // in steps
    private var index = 0
    private var onChange: (Int) -> Unit = {}
    private var settle: ValueAnimator? = null
    private var lastX = 0f
    private var moved = false
    private var velocity: VelocityTracker? = null

    init {
        isFocusable = true
        setOnClickListener { onTap() }
    }

    /**
     * [auto] means the phone picks the value: the dial then shows it through [follow], and takes
     * over from there when it is rolled. [numbered] picks the marks that get a label.
     */
    fun show(
        title: String, labels: List<String>, selected: Int, auto: Boolean, numbered: (Int) -> Boolean,
        spacing: Float = 16f, onTap: () -> Unit, onChange: (Int) -> Unit
    ) {
        settle?.cancel()
        this.title = title
        this.labels = labels
        this.auto = auto
        this.numbered = numbered
        this.onTap = onTap
        this.onChange = onChange
        gap = spacing * dp
        index = selected.coerceIn(0, labels.lastIndex)
        position = index.toFloat()
        describe()
        invalidate()
    }

    /** Shows what the phone has just chosen, unless a thumb is on the dial. */
    fun follow(at: Int) {
        if (!auto || velocity != null || settle?.isRunning == true || at !in labels.indices || at == index) return
        index = at
        position = at.toFloat()
        describe()
        invalidate()
    }

    private fun shown() = if (auto) "AUTO" else labels[index]

    private fun describe() {
        contentDescription = title
        stateDescription = shown()
    }

    private fun moveTo(value: Float) {
        position = value.coerceIn(0f, labels.lastIndex.toFloat())
        val now = position.roundToInt()
        if (now != index) {
            index = now
            auto = false
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            describe()
            onChange(now)
        }
        invalidate()
    }

    fun rollTo(target: Int) {
        settle?.cancel()
        settle = ValueAnimator.ofFloat(position, target.toFloat()).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { moveTo(it.animatedValue as Float) }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settle?.cancel()
                lastX = event.x
                moved = false
                velocity = VelocityTracker.obtain().apply { addMovement(event) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                if (!moved && abs(event.x - lastX) < 6 * dp) return true
                moved = true
                moveTo(position - (event.x - lastX) / gap)
                lastX = event.x
            }
            MotionEvent.ACTION_UP -> {
                if (moved) {
                    velocity?.computeCurrentVelocity(1000)
                    val glide = -(velocity?.xVelocity ?: 0f) * .18f / gap
                    rollTo((position + glide).roundToInt().coerceIn(0, labels.lastIndex))
                } else performClick()
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> {
                rollTo(index)
                endTouch()
            }
        }
        return true
    }

    private fun endTouch() {
        velocity?.recycle()
        velocity = null
    }

    override fun onDraw(canvas: Canvas) {
        val centre = width / 2f
        val base = height - 6 * dp
        val chosenLabel = "$title  ${shown()}"
        text.textSize = bigText
        val room = text.measureText(chosenLabel) / 2 + 10 * dp // kept clear for the chosen label
        text.color = accent
        canvas.drawText(chosenLabel, centre, 18 * dp, text)
        text.textSize = smallText
        text.color = 0xFFA8A59C.toInt()
        val from = (position - centre / gap).toInt() - 1
        val to = (position + centre / gap).toInt() + 1
        for (i in maxOf(0, from)..minOf(labels.lastIndex, to)) {
            val x = centre + (i - position) * gap
            val near = 1 - abs(x - centre) / centre // fades out like a wheel turning away
            if (near <= 0) continue
            val major = numbered(i)
            tick.color = 0xFFF2F0EA.toInt()
            tick.alpha = (near * if (major) 230 else 130).toInt()
            canvas.drawLine(x, base, x, base - (if (major) 12 else 7) * dp, tick)
            if (major && abs(x - centre) > room + text.measureText(labels[i]) / 2) {
                text.alpha = (near * 220).toInt()
                canvas.drawText(labels[i], x, 18 * dp, text)
            }
        }
        tick.color = accent
        canvas.drawLine(centre, base + 2 * dp, centre, base - 18 * dp, tick)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        if (index < labels.lastIndex) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (index > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val step = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        settle?.cancel()
        moveTo((index + step).toFloat())
        return true
    }
}

/** The shutter: gives under the thumb, and turns a ring while photos are being merged. */
class ShutterButton(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * dp
        strokeCap = Paint.Cap.ROUND
    }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private var press = 1f
        set(value) {
            field = value
            invalidate()
        }
    private var angle = 0f
    private var squeeze: ValueAnimator? = null
    private val spin = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 900
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    var busy = false
        set(value) {
            if (field == value) return
            field = value
            if (value) spin.start() else spin.cancel()
            invalidate()
        }

    /** 0..1 fills the ring during a long exposure; null means it is not one. */
    var progress: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun setPressed(pressed: Boolean) {
        if (pressed != isPressed) {
            squeeze?.cancel()
            squeeze = ValueAnimator.ofFloat(press, if (pressed) .86f else 1f).apply {
                duration = if (pressed) 60 else 180
                addUpdateListener { press = it.animatedValue as Float }
                start()
            }
            if (pressed) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        super.setPressed(pressed)
    }

    override fun onDetachedFromWindow() {
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val r = c - 4 * dp
        ring.color = if (busy) 0x55F2F0EA else 0xFFF2F0EA.toInt()
        canvas.drawCircle(c, c, r, ring)
        if (busy) {
            ring.color = accent
            val done = progress
            canvas.drawArc(c - r, c - r, c + r, c + r, if (done == null) angle - 90 else -90f, if (done == null) 100f else done * 360, false, ring)
        }
        disc.color = 0xFFF2F0EA.toInt()
        canvas.drawCircle(c, c, (r - 7 * dp) * press, disc)
        disc.color = accent
        canvas.drawCircle(c, c, 4 * dp * press, disc)
    }
}
