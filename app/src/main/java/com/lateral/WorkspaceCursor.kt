package com.lateral

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Cursor state rendered by the Beast workspace itself.
 *
 * Keeping this separate from Android's system pointer mirrors uxspace: raw mouse
 * deltas are useful even when Android has captured or hidden its own cursor.
 */
object WorkspaceCursor {
    data class Position(val xFraction: Float, val yFraction: Float, val visible: Boolean,
        val alpha: Float = if (visible) 1f else 0f, val laser: Boolean = false)
    data class Viewport(val displayId: Int, val width: Int, val height: Int)
    data class HorizontalTransform(val displayId: Int, val scaleX: Float)
    data class InputGeometry(val viewport: Viewport, val scaleX: Float)

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val scrollListeners = CopyOnWriteArraySet<(Float) -> Unit>()

    @Volatile private var position = Position(.5f, .5f, false)
    @Volatile private var viewport: Viewport? = null
    @Volatile private var horizontalTransform: HorizontalTransform? = null
    private var presentedLaser: Pair<InputGeometry, Position>? = null

    private val handler = Handler(Looper.getMainLooper())
    private var interactionActive = false
    private var fadeStartedAt = 0L
    private val fadeFrame = object : Runnable {
        override fun run() {
            val alpha = (1f - (SystemClock.uptimeMillis() - fadeStartedAt) / FADE_DURATION_MS.toFloat())
                .coerceIn(0f, 1f)
            position = position.copy(visible = alpha > 0f, alpha = alpha)
            listeners.forEach { it() }
            if (alpha > 0f) handler.postDelayed(this, 16L)
        }
    }
    private val beginFade = Runnable {
        fadeStartedAt = SystemClock.uptimeMillis()
        fadeFrame.run()
    }

    /** Touch contact or held buttons pin the pointer; every input restores it immediately. */
    fun activity(active: Boolean = interactionActive) {
        interactionActive = active
        handler.removeCallbacks(beginFade)
        handler.removeCallbacks(fadeFrame)
        position = position.copy(visible = true, alpha = 1f)
        listeners.forEach { it() }
        if (!active && !position.laser) handler.postDelayed(beginFade, IDLE_DELAY_MS)
    }

    /** Drop all animation work when the controller disconnects or leaves the foreground. */
    fun hide() {
        presentedLaser = null
        handler.removeCallbacks(beginFade)
        handler.removeCallbacks(fadeFrame)
        interactionActive = false
        position = position.copy(visible = false, alpha = 0f)
        listeners.forEach { it() }
    }

    fun setLaser(enabled: Boolean) {
        if (position.laser == enabled) return
        position = position.copy(laser = enabled)
        hide()
    }

    fun position(): Position = position

    fun inputGeometry(displayId: Int): InputGeometry? = viewport(displayId)?.let {
        InputGeometry(it, horizontalTransform?.takeIf { transform -> transform.displayId == displayId }?.scaleX ?: 1f)
    }

    fun recordLaserDraw(displayId: Int, state: Position) {
        if (!state.laser || !state.visible) return
        inputGeometry(displayId)?.let { presentedLaser = it to state }
    }

    fun lastLaserDraw(displayId: Int): Pair<InputGeometry, Position>? =
        presentedLaser?.takeIf { it.first == inputGeometry(displayId) }
    fun viewport(displayId: Int): Viewport? = viewport?.takeIf { it.displayId == displayId }

    fun publishViewport(displayId: Int, width: Int, height: Int) {
        if (displayId < 0 || width <= 0 || height <= 0) return
        viewport = Viewport(displayId, width, height)
    }

    /** Matches the centred horizontal render correction used by BeastActivity. */
    fun publishHorizontalTransform(displayId: Int, scaleX: Float) {
        if (displayId < 0) return
        horizontalTransform = HorizontalTransform(displayId, scaleX.coerceIn(.1f, 1f))
    }

    /** Maps a content-space cursor coordinate to the display-space input coordinate. */
    fun inputX(displayId: Int, contentX: Float, width: Float): Float {
        val scale = horizontalTransform?.takeIf { it.displayId == displayId }?.scaleX ?: 1f
        return width / 2f + (contentX - width / 2f) * scale
    }

    fun moveTo(x: Float, y: Float, width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        position = position.copy(
            xFraction = (x / width).coerceIn(0f, 1f),
            yFraction = (y / height).coerceIn(0f, 1f),
        )
        activity()
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    fun scroll(wheel: Float) {
        if (wheel != 0f) scrollListeners.forEach { it(wheel) }
    }

    private const val IDLE_DELAY_MS = 3_000L
    private const val FADE_DURATION_MS = 250L

    fun addScrollListener(listener: (Float) -> Unit) {
        scrollListeners += listener
    }

    fun removeScrollListener(listener: (Float) -> Unit) {
        scrollListeners -= listener
    }
}
