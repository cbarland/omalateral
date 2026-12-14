package com.lateral

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/** A black, still-touchable controller surface. Never locks or powers off a display. */
class PhonePowerSavingLayout(
    context: Context,
    content: View,
    onMouseEvent: (TrackpadEvent) -> Unit,
    private val onExit: () -> Unit,
) : FrameLayout(context) {
    private val darkTrackpad = TrackpadView(context).apply {
        this.onMouseEvent = onMouseEvent
        visibility = View.GONE
        contentDescription = "Power-saving touchpad. Touch with three fingers to restore PhoneUI."
    }
    private var blackedOut = false
    private var gestureInProgress = false
    private var drainGesture = false

    init {
        setBackgroundColor(Color.BLACK)
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(darkTrackpad, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setBlackedOut(value: Boolean) {
        if (blackedOut == value) return
        // A keyboard/dialog transition must not turn a touchpad gesture into a
        // key press, or leave a hosted app's mouse button held down.
        if (gestureInProgress) drainGesture = true
        darkTrackpad.cancelActiveGesture()
        blackedOut = value
        darkTrackpad.visibility = if (value) View.VISIBLE else View.GONE
        invalidate()
    }

    fun cancelActiveGesture() {
        darkTrackpad.cancelActiveGesture()
        if (gestureInProgress) drainGesture = true
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (blackedOut) {
            // Suppress controller decoration while keeping the trackpad laid out
            // and touchable. No bright overlay or hidden button receives taps.
            canvas.drawColor(Color.BLACK)
        } else {
            super.dispatchDraw(canvas)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val ended = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        if (event.actionMasked == MotionEvent.ACTION_DOWN) drainGesture = false
        gestureInProgress = !ended
        if (drainGesture) {
            if (ended) drainGesture = false
            return true
        }
        if (blackedOut && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount >= 3) {
            // Three-finger touch has no existing trackpad action. Cancel its stream
            // before revealing controls, and swallow all remaining pointers.
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            drainGesture = true
            onExit()
            return true
        }
        return super.dispatchTouchEvent(event)
    }
}
