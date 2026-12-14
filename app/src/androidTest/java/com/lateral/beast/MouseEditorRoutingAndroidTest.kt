package com.lateral.beast

import android.app.ActivityOptions
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.lateral.privileged.PrivilegedService
import com.lateral.privileged.UsbHelperLifecycleAndroidTest
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Test

class MouseEditorRoutingAndroidTest {
    @Test fun mouseClickWithMovementFindsHostedEditor() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bootstrap = UsbHelperLifecycleAndroidTest()
        assumeFalse(bootstrap.currentService()?.asBinder()?.pingBinder() == true)
        val display = checkNotNull(context.getSystemService(DisplayManager::class.java).displays.firstOrNull { it.displayId != 0 })
        fun await(label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 20000
            while (SystemClock.uptimeMillis() < end) { if (predicate()) return; Thread.sleep(80) }
            error("Timed out: $label")
        }
        val helper = bootstrap.launch()
        var scenario: ActivityScenario<ProtectedTileFixtureActivity>? = null
        var tile: TaskSurfaceView? = null
        var source = -1
        try {
            await("helper") { PrivilegedService.isBridgeReady() }
            scenario = ActivityScenario.launch(Intent(context, ProtectedTileFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), ActivityOptions.makeBasic().apply { launchDisplayId = display.displayId }.toBundle())
            scenario.onActivity { host ->
                val root = FrameLayout(host)
                tile = TaskSurfaceView(host).apply {
                    task = BeastTask(-902L, instrumentation.context.packageName, SecureFixtureActivity::class.java.name, "Editor", "Editor")
                    onDisplayReady = { source = it }
                }
                root.addView(tile, FrameLayout.LayoutParams(600, 800))
                host.setContentView(root)
            }
            await("hosted display") { source >= 0 }
            val component = "${instrumentation.context.packageName}/${SecureFixtureActivity::class.java.name}"
            instrumentation.uiAutomation.executeShellCommand("am start --display $source -n $component --ez editor true").close()
            await("editor connection") {
                var found = false
                val latch = java.util.concurrent.CountDownLatch(1)
                PrivilegedService.queryFocusedEditor(source) { found = it != null; latch.countDown() }
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                found
            }
            HostedTextInputSession.close()
            instrumentation.runOnMainSync {
                val now = SystemClock.uptimeMillis()
                fun send(action: Int, x: Float, buttons: Int) {
                    val event = MotionEvent.obtain(now, now, action, 1,
                        arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }),
                        arrayOf(MotionEvent.PointerCoords().apply { this.x = x; y = 400f; pressure = 1f; size = 1f }),
                        0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
                    tile!!.dispatchTouchEvent(event)
                    event.recycle()
                }
                send(MotionEvent.ACTION_DOWN, 300f, MotionEvent.BUTTON_PRIMARY)
                send(MotionEvent.ACTION_MOVE, 301f, MotionEvent.BUTTON_PRIMARY)
                send(MotionEvent.ACTION_UP, 301f, 0)
            }
            await("hosted keyboard target") { HostedTextInputSession.target?.displayId == source }
            assertEquals(instrumentation.context.packageName, HostedTextInputSession.target?.packageName)
        } finally {
            instrumentation.runOnMainSync { HostedTextInputSession.close(); tile?.release() }
            scenario?.close()
            helper.close()
        }
    }
}
