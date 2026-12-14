package com.lateral

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTrackpadOnlyAndroidTest {
    @Test fun mainActivityOffersTheTrackpadWithoutExperimentalPointerActions() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val views = mutableListOf<View>()
                fun collect(view: View) {
                    views.add(view)
                    if (view is ViewGroup) {
                        for (i in 0 until view.childCount) collect(view.getChildAt(i))
                    }
                }
                collect(activity.window.decorView)
                val pads = views.filterIsInstance<TrackpadView>()
                val pad = pads.single { it.isShown }
                assertTrue(pads.any { it !== pad && it.visibility == View.GONE && it.contentDescription.toString().startsWith("Power-saving touchpad") })
                assertEquals(View.VISIBLE, pad.visibility)
                assertEquals(1f, (pad.layoutParams as LinearLayout.LayoutParams).weight, 0f)
                assertTrue(views.any { it.contentDescription == "Toggle phone power-saving touchpad" && it.isClickable })
                assertFalse(views.any { view ->
                    val label = view.contentDescription?.toString().orEmpty() + " " +
                        (view as? TextView)?.text?.toString().orEmpty()
                    label.contains("laser pointer", ignoreCase = true) ||
                        label.contains("gyro", ignoreCase = true) ||
                        view.contentDescription == "Use trackpad"
                })
            }
        }
    }
}
