package com.lateral.beast

import android.graphics.Matrix
import android.graphics.Rect
import android.view.View

/**
 * Use the clipped bounds only to select the hit target. Coordinates must
 * still be relative to the full card, including any offscreen portion.
 */
internal fun View.hostedWindowLocalPoint(
    globalX: Int,
    globalY: Int,
    requireInside: Boolean,
): FloatArray? {
    val visible = Rect()
    if (!getGlobalVisibleRect(visible) || (requireInside && !visible.contains(globalX, globalY))) return null

    val toGlobal = Matrix()
    val toLocal = Matrix()
    transformMatrixToGlobal(toGlobal)
    if (!toGlobal.invert(toLocal)) return null

    val point = floatArrayOf(globalX.toFloat(), globalY.toFloat())
    toLocal.mapPoints(point)
    return point
}
