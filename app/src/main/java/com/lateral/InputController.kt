package com.lateral

import android.view.Display
import android.view.MotionEvent
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import com.lateral.beast.BeastInputRouter
import com.lateral.privileged.PrivilegedService
import kotlin.math.roundToInt

/** Phone-trackpad and raw Bluetooth/USB mouse input for the rendered Beast cursor. */
class InputController(private val onStatusUpdate: (String) -> Unit) {
    var cursorX = 0f
        private set
    var cursorY = 0f
        private set
    var sensitivity = 1.4f

    private var currentDisplay: Display? = null
    private var touchActive = false
    private var buttonState = 0
    private var pressedDisplay: Display? = null
    private var directPointerCaptured = false
    private var directPointerButton = 0
    private var coordinateWidth = 0f
    private var coordinateHeight = 0f
    private data class LaserContact(
        val display: Display,
        val geometry: WorkspaceCursor.InputGeometry,
        val helperGeneration: Long,
        val direct: Boolean,
        val startX: Float,
        val startY: Float,
        val localX: Float,
        val localY: Float,
        val gain: Float,
        var x: Float,
        var y: Float,
    )
    private var laserContact: LaserContact? = null
    private var deferredAim: Pair<Float, Float>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingScrollDisplayId = -1
    private var pendingScrollX = 0
    private var pendingScrollY = 0
    private var pendingScrollAmount = 0f
    private var pendingHorizontalScroll = 0f
    private var scrollFrameQueued = false
    private val flushScroll = Runnable {
        scrollFrameQueued = false
        val displayId = pendingScrollDisplayId
        val amount = pendingScrollAmount.coerceIn(-MAX_SCROLL_AXIS, MAX_SCROLL_AXIS)
        val horizontal = pendingHorizontalScroll.coerceIn(-MAX_SCROLL_AXIS, MAX_SCROLL_AXIS)
        pendingScrollAmount = 0f
        pendingHorizontalScroll = 0f
        if (displayId >= 0 && (amount != 0f || horizontal != 0f)) {
            if (!BeastInputRouter.scroll(displayId, pendingScrollX, pendingScrollY, amount, horizontal)) {
                PrivilegedService.scrollOnDisplay(
                    displayId,
                    pendingScrollX,
                    pendingScrollY,
                    amount * InputSettings.scrollSensitivity,
                    horizontal * InputSettings.scrollSensitivity,
                )
            }
        }
    }

    fun setDisplay(display: Display?) {
        val previous = currentDisplay
        if (previous?.displayId != display?.displayId) {
            flushPendingScroll()
            cancelActiveButtons()
        }
        currentDisplay = display
        if (display == null) WorkspaceCursor.hide()
        if (display != null && previous?.displayId != display.displayId) {
            val (width, height) = logicalBounds(display)
            coordinateWidth = width
            coordinateHeight = height
            cursorX = width / 2f
            cursorY = height / 2f
            publishCursor(display, width, height)
        }
    }

    fun handleEvent(event: TrackpadEvent) {
        val display = currentDisplay ?: return
        if (event is TrackpadEvent.Contact) touchActive = event.active
        WorkspaceCursor.activity(touchActive || buttonState != 0)
        when (event) {
            is TrackpadEvent.Contact -> Unit
            is TrackpadEvent.Move -> moveBy(display, event.dx, event.dy)
            TrackpadEvent.LeftDown -> button(display, BTN_LEFT, true)
            TrackpadEvent.LeftUp -> button(display, BTN_LEFT, false)
            TrackpadEvent.LeftClick -> click(display, BTN_LEFT)
            TrackpadEvent.RightClick -> click(display, BTN_RIGHT)
            is TrackpadEvent.Scroll -> {
                // Edge scrolling behaves like a scrollbar while two-finger input
                // behaves like content scrolling. Each source can be inverted
                // independently in Input Settings.
                val baseDirection = if (event.source == TrackpadEvent.ScrollSource.EDGE) 1f else -1f
                val invert = if (event.source == TrackpadEvent.ScrollSource.EDGE) {
                    InputSettings.invertScrollbarScroll
                } else {
                    InputSettings.invertTwoFingerScroll
                }
                val direction = if (invert) -baseDirection else baseDirection
                scroll(display, event.dy * direction * TOUCHPAD_SCROLL_MULTIPLIER,
                    event.dx * direction * TOUCHPAD_SCROLL_MULTIPLIER)
            }
            is TrackpadEvent.Pinch -> pinch(display, event.scale)
        }
    }

    /** Raw evdev deltas forwarded by the shell helper after it captures a physical mouse. */
    fun handleMouseDelta(dx: Int, dy: Int, wheel: Int) {
        if (laserContact != null) return
        val display = currentDisplay ?: return
        if (dx != 0 || dy != 0 || wheel != 0) WorkspaceCursor.activity(touchActive || buttonState != 0)
        if (dx != 0 || dy != 0) {
            val (width, height) = syncLogicalBounds(display)
            // Match uxspace's raw-mouse calibration: roughly 800 HID ticks span
            // the workspace once, independent of Android's system cursor.
            moveBy(
                display,
                dx * width / RAW_MOUSE_REFERENCE_TICKS,
                dy * height / RAW_MOUSE_REFERENCE_TICKS,
            )
        }
        if (wheel != 0) scroll(display, wheel.toFloat())
    }

    fun handleMouseButton(code: Int, pressed: Boolean) {
        if (laserContact != null) return
        val display = currentDisplay ?: return
        if (code !in BTN_LEFT..BTN_MIDDLE) return
        button(display, code, pressed)
    }

    internal fun aimLaser(xFraction: Float, yFraction: Float) {
        if (laserContact != null) {
            deferredAim = xFraction to yFraction
            return
        }
        val display = currentDisplay ?: return
        if (buttonState != 0) return
        val (width, height) = syncLogicalBounds(display)
        val x = (xFraction * width).coerceIn(0f, width - 1f)
        val y = (yFraction * height).coerceIn(0f, height - 1f)
        if (x.roundToInt() == cursorX.roundToInt() && y.roundToInt() == cursorY.roundToInt() &&
            WorkspaceCursor.position().visible) return
        cursorX = x
        cursorY = y
        publishCursor(display, width, height)
    }

    internal fun tapLaser() {
        if (startLaserTouch(0f, 0f, 1)) updateLaserTouch(0f, 0f, MotionEvent.ACTION_UP)
    }

    internal fun startLaserTouch(localX: Float, localY: Float, padWidth: Int): Boolean {
        val display = currentDisplay ?: return false
        if (laserContact != null || buttonState != 0 || padWidth <= 0 || !display.isValid ||
            !WorkspaceCursor.position().laser || !PrivilegedService.isBridgeReady()) return false
        val (geometry, rendered) = WorkspaceCursor.lastLaserDraw(display.displayId) ?: return false
        val w = geometry.viewport.width.toFloat()
        val h = geometry.viewport.height.toFloat()
        val x = (rendered.xFraction * w).coerceIn(0f, w - 1f)
        val y = (rendered.yFraction * h).coerceIn(0f, h - 1f)
        val screenX = (w / 2f + (x - w / 2f) * geometry.scaleX).roundToInt()
        val screenY = y.roundToInt()
        val newer = WorkspaceCursor.position()
        deferredAim = newer.xFraction to newer.yFraction
        val generation = PrivilegedService.helperGeneration
        val direct = BeastInputRouter.pointer(display.displayId, screenX, screenY, MotionEvent.ACTION_DOWN,
            MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_PRIMARY)
        if (!direct) PrivilegedService.injectTouch(display.displayId, screenX, screenY, MotionEvent.ACTION_DOWN)
        laserContact = LaserContact(display, geometry, generation, direct, x, y, localX, localY, w / padWidth, x, y)
        cursorX = x
        cursorY = y
        publishCursor(display, w, h)
        return true
    }

    internal fun updateLaserTouch(localX: Float, localY: Float, action: Int) {
        val contact = laserContact ?: return
        if (currentDisplay?.displayId != contact.display.displayId ||
            WorkspaceCursor.inputGeometry(contact.display.displayId) != contact.geometry ||
            !contact.display.isValid || contact.helperGeneration != PrivilegedService.helperGeneration) {
            cancelLaserTouch()
            return
        }
        val w = contact.geometry.viewport.width.toFloat()
        val h = contact.geometry.viewport.height.toFloat()
        contact.x = (contact.startX + (localX - contact.localX) * contact.gain).coerceIn(0f, w - 1f)
        contact.y = (contact.startY + (localY - contact.localY) * contact.gain).coerceIn(0f, h - 1f)
        dispatchLaserTouch(contact, action)
        if (action == MotionEvent.ACTION_UP) finishLaserTouch(restoreAim = true)
        else {
            cursorX = contact.x
            cursorY = contact.y
            publishCursor(contact.display, w, h)
        }
    }

    internal fun cancelLaserTouch(restoreAim: Boolean = true) {
        val contact = laserContact
        if (contact != null && contact.display.isValid && contact.helperGeneration == PrivilegedService.helperGeneration) {
            dispatchLaserTouch(contact, MotionEvent.ACTION_CANCEL)
        }
        finishLaserTouch(restoreAim)
    }

    private fun dispatchLaserTouch(contact: LaserContact, action: Int) {
        val half = contact.geometry.viewport.width / 2f
        val x = (half + (contact.x - half) * contact.geometry.scaleX).roundToInt()
        val y = contact.y.roundToInt()
        if (contact.direct) {
            val buttons = if (action == MotionEvent.ACTION_MOVE) MotionEvent.BUTTON_PRIMARY else 0
            BeastInputRouter.pointer(contact.display.displayId, x, y, action, MotionEvent.BUTTON_PRIMARY, buttons)
        } else {
            PrivilegedService.injectTouch(contact.display.displayId, x, y, action)
        }
    }

    private fun finishLaserTouch(restoreAim: Boolean) {
        laserContact = null
        val aim = deferredAim
        deferredAim = null
        if (restoreAim && aim != null) aimLaser(aim.first, aim.second)
    }

    fun sendText(text: String) {
        val display = currentDisplay ?: return
        if (PrivilegedService.state == PrivilegedService.State.READY) {
            PrivilegedService.text(display.displayId, text)
        } else {
            onStatusUpdate("Pair the privileged input helper first")
        }
    }

    private fun moveBy(display: Display, dx: Float, dy: Float) {
        val (width, height) = syncLogicalBounds(display)
        val moveX = (dx * sensitivity).roundToInt()
        val moveY = (dy * sensitivity).roundToInt()
        if (moveX == 0 && moveY == 0) return
        cursorX = (cursorX + moveX).coerceIn(0f, width - 1f)
        cursorY = (cursorY + moveY).coerceIn(0f, height - 1f)
        publishCursor(display, width, height)
        if (buttonState != 0) {
            // A deliberate hold followed by movement is a real drag. Keep the
            // pressed pointer moving instead of only moving Beast's visual cursor.
            val (inputX, inputY) = inputPoint(display, width)
            if (directPointerCaptured) {
                BeastInputRouter.pointer(
                    display.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_MOVE,
                    directPointerButton,
                    buttonState,
                )
            } else {
                PrivilegedService.injectMouse(
                    display.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_MOVE,
                    buttonState,
                )
            }
        }
    }

    private fun button(display: Display, code: Int, pressed: Boolean) {
        val androidButton = when (code) {
            BTN_LEFT -> MotionEvent.BUTTON_PRIMARY
            BTN_RIGHT -> MotionEvent.BUTTON_SECONDARY
            BTN_MIDDLE -> MotionEvent.BUTTON_TERTIARY
            else -> return
        }
        val oldButtonState = buttonState
        if (pressed && oldButtonState == 0) pressedDisplay = display
        val targetDisplay = pressedDisplay ?: display
        val (width, _) = if (targetDisplay.displayId == currentDisplay?.displayId) {
            syncLogicalBounds(targetDisplay)
        } else {
            logicalBounds(targetDisplay)
        }
        buttonState = if (pressed) oldButtonState or androidButton else oldButtonState and androidButton.inv()
        WorkspaceCursor.activity(touchActive || buttonState != 0)
        val (inputX, inputY) = inputPoint(targetDisplay, width)
        if (pressed && oldButtonState == 0) {
            directPointerCaptured = BeastInputRouter.pointer(
                targetDisplay.displayId,
                inputX,
                inputY,
                MotionEvent.ACTION_DOWN,
                androidButton,
                buttonState,
            )
            directPointerButton = if (directPointerCaptured) androidButton else 0
            if (!directPointerCaptured) {
                PrivilegedService.injectMouse(
                    targetDisplay.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_DOWN,
                    buttonState,
                )
            }
        } else if (directPointerCaptured) {
            // Keep a captured stream on one hosted surface. Additional simultaneous
            // physical buttons are ignored rather than leaking a mismatched DOWN to
            // BeastActivity; the first released button ends the captured gesture.
            if (!pressed) {
                BeastInputRouter.pointer(
                    targetDisplay.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_UP,
                    androidButton,
                    buttonState,
                )
            }
        } else {
            PrivilegedService.injectMouse(
                targetDisplay.displayId,
                inputX,
                inputY,
                if (pressed) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP,
                buttonState,
            )
        }
        if (buttonState == 0) {
            pressedDisplay = null
            directPointerCaptured = false
            directPointerButton = 0
        }
        onStatusUpdate("Beast button $code ${if (pressed) "down" else "up"}")
    }

    /** End an in-flight stream on the display that received DOWN, never on a new display. */
    fun cancelActiveButtons() {
        cancelLaserTouch(restoreAim = false)
        touchActive = false
        WorkspaceCursor.hide()
        val target = pressedDisplay ?: run {
            buttonState = 0
            directPointerCaptured = false
            directPointerButton = 0
            return
        }
        if (buttonState != 0) {
            val (width, _) = logicalBounds(target)
            val (inputX, inputY) = inputPoint(target, width)
            if (directPointerCaptured) {
                BeastInputRouter.pointer(
                    target.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_CANCEL,
                    directPointerButton,
                    0,
                )
            } else {
                PrivilegedService.injectMouse(
                    target.displayId,
                    inputX,
                    inputY,
                    MotionEvent.ACTION_CANCEL,
                    0,
                )
            }
        }
        buttonState = 0
        pressedDisplay = null
        directPointerCaptured = false
        directPointerButton = 0
    }

    private fun click(display: Display, code: Int) {
        val (width, _) = syncLogicalBounds(display)
        val androidButton = androidButton(code) ?: return
        if (buttonState and androidButton != 0) return
        // Keep DOWN and UP in one helper operation. Previously two independent
        // worker submissions could leave DOWN waiting far longer than intended.
        val (inputX, inputY) = inputPoint(display, width)
        if (!BeastInputRouter.click(display.displayId, inputX, inputY, androidButton)) {
            PrivilegedService.clickMouse(
                display.displayId,
                inputX,
                inputY,
                androidButton,
            )
        }
        onStatusUpdate("Beast ${if (code == BTN_RIGHT) "right click" else "click"}")
    }

    private fun scroll(display: Display, amount: Float, horizontal: Float = 0f) {
        val (width, _) = syncLogicalBounds(display)
        if (amount == 0f && horizontal == 0f) return
        if (pendingScrollDisplayId != -1 && pendingScrollDisplayId != display.displayId) flushPendingScroll()
        pendingScrollDisplayId = display.displayId
        val (inputX, inputY) = inputPoint(display, width)
        pendingScrollX = inputX
        pendingScrollY = inputY
        pendingScrollAmount += amount
        pendingHorizontalScroll += horizontal
        if (!scrollFrameQueued) {
            scrollFrameQueued = true
            mainHandler.postDelayed(flushScroll, SCROLL_BATCH_INTERVAL_MS)
        }
        onStatusUpdate("Beast scroll")
    }

    private fun pinch(display: Display, scale: Float) {
        val (width, height) = syncLogicalBounds(display)
        flushPendingScroll()
        val adjustedScale = adjustPinchScale(scale)
        val baseSpan = (minOf(width, height) * PINCH_BASE_SPAN_FRACTION).roundToInt()
        val targetSpan = (baseSpan * adjustedScale).roundToInt()
        val inputX = WorkspaceCursor.inputX(display.displayId, cursorX, width).roundToInt()
        if (BeastInputRouter.pinch(display.displayId, inputX, cursorY.roundToInt(), scale)) {
            onStatusUpdate("Beast ${if (adjustedScale > 1f) "zoom in" else "zoom out"}")
            return
        }
        PrivilegedService.pinchOnDisplay(
            display.displayId,
            inputX,
            cursorY.roundToInt(),
            baseSpan,
            targetSpan.coerceIn(PINCH_MIN_SPAN_PX, PINCH_MAX_SPAN_PX),
            PINCH_DURATION_MS,
        )
        onStatusUpdate("Beast ${if (adjustedScale > 1f) "zoom in" else "zoom out"}")
    }

    private fun adjustPinchScale(scale: Float): Float =
        (1f + (scale - 1f) * InputSettings.pinchZoomSensitivity)
            .coerceIn(MIN_PINCH_SCALE, MAX_PINCH_SCALE)

    private fun flushPendingScroll() {
        mainHandler.removeCallbacks(flushScroll)
        if (!scrollFrameQueued && pendingScrollAmount == 0f && pendingHorizontalScroll == 0f) return
        flushScroll.run()
    }

    private fun androidButton(code: Int): Int? = when (code) {
        BTN_LEFT -> MotionEvent.BUTTON_PRIMARY
        BTN_RIGHT -> MotionEvent.BUTTON_SECONDARY
        BTN_MIDDLE -> MotionEvent.BUTTON_TERTIARY
        else -> null
    }

    private fun publishCursor(display: Display, width: Float, height: Float) {
        WorkspaceCursor.moveTo(
            cursorX,
            cursorY,
            width,
            height,
        )
    }

    private fun inputPoint(display: Display, width: Float): Pair<Int, Int> =
        WorkspaceCursor.inputX(display.displayId, cursorX, width).roundToInt() to cursorY.roundToInt()

    private fun syncLogicalBounds(display: Display): Pair<Float, Float> {
        val (width, height) = logicalBounds(display)
        if (coordinateWidth > 0f && coordinateHeight > 0f &&
            (coordinateWidth != width || coordinateHeight != height)
        ) {
            cursorX = cursorX / coordinateWidth * width
            cursorY = cursorY / coordinateHeight * height
        }
        coordinateWidth = width
        coordinateHeight = height
        return width to height
    }

    @Suppress("DEPRECATION")
    private fun logicalBounds(display: Display): Pair<Float, Float> {
        WorkspaceCursor.viewport(display.displayId)?.let {
            return it.width.toFloat() to it.height.toFloat()
        }
        val size = Point()
        display.getRealSize(size)
        return size.x.coerceAtLeast(1).toFloat() to size.y.coerceAtLeast(1).toFloat()
    }

    private companion object {
        const val BTN_LEFT = 272
        const val BTN_RIGHT = 273
        const val BTN_MIDDLE = 274
        const val RAW_MOUSE_REFERENCE_TICKS = 800f
        const val TOUCHPAD_SCROLL_MULTIPLIER = .20f
        const val SCROLL_BATCH_INTERVAL_MS = 16L
        const val MAX_SCROLL_AXIS = 4f
        const val PINCH_BASE_SPAN_FRACTION = .18f
        const val PINCH_MIN_SPAN_PX = 96
        const val PINCH_MAX_SPAN_PX = 1_200
        const val PINCH_DURATION_MS = 32
        const val MIN_PINCH_SCALE = .5f
        const val MAX_PINCH_SCALE = 2f
    }
}
