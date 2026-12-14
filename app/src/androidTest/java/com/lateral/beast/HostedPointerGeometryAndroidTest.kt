package com.lateral.beast

import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedPointerGeometryAndroidTest {
    @Test fun clippedAndScaledCardUsesTheFullUnclippedCoordinateSpace() {
        ActivityScenario.launch(ProtectedTileFixtureActivity::class.java).use { scenario ->
            lateinit var card: View
            scenario.onActivity { activity ->
                val viewport = FrameLayout(activity)
                val strip = FrameLayout(activity)
                card = View(activity).apply { pivotX = 0f; scaleX = .75f }
                strip.addView(card, FrameLayout.LayoutParams(220, 100))
                viewport.addView(strip, FrameLayout.LayoutParams(120, 100))
                activity.setContentView(viewport)
                strip.scrollTo(60, 0)
            }
            scenario.onActivity {
                val visible = Rect()
                assertTrue(card.getGlobalVisibleRect(visible))
                assertTrue(visible.width() < card.width * card.scaleX)
                // With a 60px ancestor scroll and a .75x transition scale, the
                // first visible pixel represents x=80 in the app, not x=0.
                val local = card.hostedWindowLocalPoint(visible.left, visible.centerY(), true)
                assertNotNull(local)
                assertEquals(80f, checkNotNull(local)[0], .01f)
                assertEquals(50f, local[1], .01f)
                assertNull(card.hostedWindowLocalPoint(visible.right, visible.centerY(), true))
                val drag = card.hostedWindowLocalPoint(visible.left - 12, visible.centerY(), false)
                assertEquals(64f, checkNotNull(drag)[0], .01f)
            }
        }
    }
}
