package com.lateral.beast

import android.animation.ValueAnimator
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator

internal data class WindowMotionPlan(val minimized: Set<Long>, val restored: Set<Long>, val reordered: Boolean) {
    val hasMotion get() = minimized.isNotEmpty() || restored.isNotEmpty() || reordered
}

internal fun windowMotionPlan(
    oldOrder: List<Long>,
    newOrder: List<Long>,
    wasMinimized: Set<Long>,
    nowMinimized: Set<Long>,
): WindowMotionPlan {
    val oldIds = oldOrder.toSet()
    val newIds = newOrder.toSet()
    return WindowMotionPlan(
        (oldIds - newIds).intersect(nowMinimized),
        (newIds - oldIds).intersect(wasMinimized),
        oldOrder.filter { it in newIds } != newOrder.filter { it in oldIds },
    )
}

/** Presentation only: no snapshots, retained exiting views, surface resize, or task routing. */
internal class DesktopWindowMotion(private val viewport: ViewGroup) {
    private val curve = PathInterpolator(.16f, 1f, .3f, 1f)
    private val active = mutableSetOf<View>()
    private val exits = mutableListOf<ValueAnimator>()
    private var generation = 0

    fun cancel() {
        generation++
        exits.forEach { it.cancel() }
        exits.clear()
        active.forEach {
            it.animate().cancel()
            it.translationX = 0f
            it.translationY = 0f
            it.scaleX = 1f
            it.alpha = 1f
        }
        active.clear()
    }

    fun play(
        plan: WindowMotionPlan,
        resized: Set<Long>,
        previous: Map<Long, View>,
        next: Map<Long, View>,
        color: Int,
        distance: Float,
        allowed: () -> Boolean,
    ) {
        // The caller invokes us before reparenting; start the new positions just before draw.
        val oldX = previous.mapValues { (_, view) -> view.x }
        val oldWidths = previous.mapValues { (_, view) -> view.width * view.scaleX }
        val oldBounds = previous.filterKeys { it in plan.minimized }.mapValues { (_, view) ->
            val rect = Rect()
            if (!view.getGlobalVisibleRect(rect)) return@mapValues Rect()
            val origin = IntArray(2)
            viewport.getLocationOnScreen(origin)
            rect.offset(-origin[0], -origin[1])
            if (!rect.intersect(0, 0, viewport.width, viewport.height)) rect.setEmpty()
            rect
        }
        cancel()
        if ((!plan.hasMotion && resized.isEmpty()) || !ValueAnimator.areAnimatorsEnabled() || !allowed() || !viewport.isLaidOut) return
        val ticket = generation
        androidx.core.view.OneShotPreDrawListener.add(viewport) {
            if (ticket != generation || !allowed() || !ValueAnimator.areAnimatorsEnabled()) return@add
            oldBounds.values.filterNot(Rect::isEmpty).forEach { rect ->
                val outline = GradientDrawable().apply {
                    setColor(android.graphics.Color.TRANSPARENT)
                    setStroke((distance / 10).toInt().coerceAtLeast(1), color)
                    bounds = rect
                }
                viewport.overlay.add(outline)
                val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 150L
                    interpolator = curve
                    addUpdateListener {
                        val p = it.animatedValue as Float
                        val dx = (rect.width() * .06f * p).toInt()
                        val dy = (rect.height() * .06f * p).toInt()
                        val drop = (distance * p).toInt()
                        outline.setBounds(rect.left + dx, rect.top + dy + drop, rect.right - dx, rect.bottom - dy + drop)
                        outline.alpha = (180 * (1f - p)).toInt()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            viewport.overlay.remove(outline)
                        }
                    })
                }
                exits += anim
                anim.start()
            }
            next.forEach { (id, view) ->
                val restore = id in plan.restored
                val offset = oldX[id]?.minus(view.left) ?: 0f
                // Commit the hosted size once, then interpolate only the card on screen.
                val oldWidth = oldWidths[id] ?: 0f
                val scale = if (id in resized && oldWidth > 0f && view.width > 0)
                    oldWidth / view.width else 1f
                if (!restore && offset == 0f && scale == 1f) return@forEach
                view.pivotX = 0f
                view.scaleX = scale
                view.translationX = offset
                if (restore) {
                    view.translationY = distance
                    view.alpha = .25f
                }
                active += view
                view.animate().translationX(0f).translationY(0f).scaleX(1f).alpha(1f)
                    .setDuration(if (restore) 190L else 180L).setInterpolator(curve).start()
            }
        }
    }
}
