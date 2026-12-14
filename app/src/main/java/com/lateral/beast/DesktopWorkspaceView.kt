package com.lateral.beast

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.HorizontalScrollView
import com.lateral.InputSettings
import kotlin.math.roundToInt

/** Only scrollbar and window gestures belong to this layer; gaps pass through to Omalauncher. */
internal class DesktopWorkspaceView(
    context: Context,
    private val showOverflowScrollbar: Boolean = true,
    private val occupies: (Int, Int) -> Boolean,
) : HorizontalScrollView(context) {
    private var windowGesture = false
    private var scrollbarGesture = false
    private var scrollbarPointer = MotionEvent.INVALID_POINTER_ID
    // Where in the thumb the pointer grabbed, so the thumb doesn't jump on DOWN.
    private var grabFraction = .5f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var laidOutScrollRange = 0

    private data class Scrollbar(
        val left: Float,
        val right: Float,
        val top: Float,
        val bottom: Float,
        val thumbWidth: Float,
        val range: Int,
    ) {
        val travel = right - left - thumbWidth
        fun thumbLeft(scrollX: Int) = left + travel * scrollX.coerceIn(0, range) / range
        fun hit(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
    }

    init {
        if (showOverflowScrollbar) isHorizontalScrollBarEnabled = false // The overlay does not inset content.
    }

    private fun horizontalRange(): Int {
        val child = getChildAt(0) ?: return 0
        val viewport = width - paddingLeft - paddingRight
        return if (viewport > 0) (child.width - viewport).coerceAtLeast(0) else 0
    }

    private fun scrollbar(): Scrollbar? {
        if (!showOverflowScrollbar) return null
        val range = horizontalRange()
        if (range <= 0) return null
        val child = getChildAt(0)
        val viewport = width - paddingLeft - paddingRight
        val bottom = (height - paddingBottom).toFloat()
        // Draw/hit only over the strip's existing lower padding, never its app content.
        val band = (8f * density).coerceAtMost(child.paddingBottom.toFloat())
        val left = paddingLeft + 8f * density
        val right = width - paddingRight - 8f * density
        val trackWidth = right - left
        val minThumb = 28f * density
        if (band <= 0f || bottom <= band || trackWidth <= minThumb + 1f) return null
        val thumbWidth = (trackWidth * viewport / child.width).coerceIn(minThumb, trackWidth - 1f)
        return Scrollbar(left, right, bottom - band, bottom, thumbWidth, range)
    }

    /** Same hitbox as dispatchTouchEvent, for shell callers using external-display coordinates. */
    fun isScrollbarHitAt(screenX: Int, screenY: Int): Boolean {
        if (!isShown) return false
        val bar = scrollbar() ?: return false
        val screenToLocal = Matrix()
        transformMatrixToLocal(screenToLocal)
        val point = floatArrayOf(screenX.toFloat(), screenY.toFloat())
        screenToLocal.mapPoints(point)
        return bar.hit(point[0], point[1])
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val range = horizontalRange()
        if (range != laidOutScrollRange) {
            laidOutScrollRange = range
            invalidate()
        }
    }

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        val bar = scrollbar() ?: return
        val half = ((bar.bottom - bar.top) * .27f).coerceAtMost(2f * density)
        val centerY = scrollY + (bar.top + bar.bottom) * .5f
        val offsetX = scrollX.toFloat()
        val thumb = offsetX + bar.thumbLeft(scrollX)
        barPaint.color = InputSettings.theme.darkBackground
        barPaint.alpha = 218
        canvas.drawRoundRect(offsetX + bar.left, centerY - half, offsetX + bar.right, centerY + half,
            half, half, barPaint)
        barPaint.color = InputSettings.accentColor
        barPaint.alpha = if (scrollbarGesture) 255 else 190
        canvas.drawRoundRect(thumb, centerY - half, thumb + bar.thumbWidth, centerY + half,
            half, half, barPaint)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scrollbarGesture = false
            scrollbarPointer = MotionEvent.INVALID_POINTER_ID
            val bar = scrollbar()
            val primary = !event.isFromSource(InputDevice.SOURCE_MOUSE) ||
                (event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0
            if (primary && bar?.hit(event.x, event.y) == true) {
                windowGesture = false
                scrollbarGesture = true
                scrollbarPointer = event.getPointerId(0)
                // A focus reveal or fling might still be moving the strip. Give only
                // the superclass, not hosted children, a DOWN/CANCEL to stop it.
                super.onTouchEvent(event)
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                try { super.onTouchEvent(cancel) } finally { cancel.recycle() }

                val fromThumb = event.x - bar.thumbLeft(scrollX)
                val grabbedThumb = fromThumb in 0f..bar.thumbWidth
                grabFraction = if (grabbedThumb) fromThumb / bar.thumbWidth else .5f
                if (!grabbedThumb) dragScrollbar(bar, event.x)
                invalidate()
                return true
            }
            windowGesture = occupies(event.rawX.toInt(), event.rawY.toInt())
        }
        if (scrollbarGesture) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val lifted = event.actionMasked == MotionEvent.ACTION_POINTER_UP &&
                        event.getPointerId(event.actionIndex) == scrollbarPointer
                    if (event.actionMasked != MotionEvent.ACTION_POINTER_UP || lifted) {
                        val index = event.findPointerIndex(scrollbarPointer)
                        if (index >= 0) scrollbar()?.let { dragScrollbar(it, event.getX(index)) }
                        if (lifted) scrollbarPointer = MotionEvent.INVALID_POINTER_ID
                    }
                }
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                scrollbarGesture = false
                scrollbarPointer = MotionEvent.INVALID_POINTER_ID
                invalidate()
            }
            return true
        }
        if (!windowGesture) return false
        // Keep the entire gesture with its original target, even when it moves into a gap.
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            windowGesture = false
        }
        return handled
    }

    private fun dragScrollbar(bar: Scrollbar, x: Float) {
        val fraction = ((x - bar.left - grabFraction * bar.thumbWidth) / bar.travel).coerceIn(0f, 1f)
        scrollTo((fraction * bar.range).roundToInt(), scrollY)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!occupies(event.rawX.toInt(), event.rawY.toInt())) return false
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val bar = scrollbar() ?: return
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 1f,
            scrollX.coerceIn(0, bar.range).toFloat() / bar.range,
        )
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        // Keep HorizontalScrollView's built-in directional actions.
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id) {
            val bar = scrollbar() ?: return false
            val progress = arguments?.getFloat(
                AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN,
            ) ?: return false
            if (!progress.isFinite() || progress !in 0f..1f) return false
            smoothScrollTo((progress * bar.range).roundToInt(), scrollY)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
}
