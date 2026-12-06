package local.bikeflock

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Drag the thumb from the left all the way to the right to fire; it then snaps back.
 * Touches that don't start on the thumb are ignored, so a stray tap can't fire it.
 */
class SlideToFire(context: Context) : View(context) {
    var onFire: (() -> Unit)? = null
    var label = "slide to fire ›››"

    private var pos = 0f            // 0..1
    private var dragging = false
    private var grabOffset = 0f
    private val dp = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 50, 50, 55) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 150, 40, 30) }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(240, 90, 60) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY; textSize = 16 * dp; textAlign = Paint.Align.CENTER
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (64 * dp).toInt())
    }

    private fun thumbSize() = height.toFloat()
    private fun travel() = width - thumbSize()

    override fun onDraw(c: Canvas) {
        val r = height / 2f
        c.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, track)
        val x = pos * travel()
        if (x > 0) c.drawRoundRect(RectF(0f, 0f, x + thumbSize(), height.toFloat()), r, r, fill)
        c.drawText(label, width / 2f, height / 2f + text.textSize / 3, text)
        c.drawCircle(x + r, r, r - 4 * dp, thumb)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = pos * travel()
                if (e.x < x - 8 * dp || e.x > x + thumbSize() + 8 * dp) return false
                dragging = true; grabOffset = e.x - x
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                pos = ((e.x - grabOffset) / travel()).coerceIn(0f, 1f)
                invalidate()
                if (pos >= 0.97f) {
                    dragging = false
                    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    onFire?.invoke()
                    snapBack()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) { dragging = false; snapBack() }
                return true
            }
        }
        return false
    }

    private fun snapBack() {
        ValueAnimator.ofFloat(pos, 0f).apply {
            duration = 250
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }
}
