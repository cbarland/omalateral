package com.lateral.beast

import android.app.ActivityOptions
import android.os.ParcelFileDescriptor
import com.lateral.privileged.PrivilegedService
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lateral.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Device regression for real PhoneUI and Beast activities on separate displays. */
@RunWith(AndroidJUnit4::class)
class HostedFocusReceivingAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun normalUnscopedKeyboardTargetsSelectedHostedEditor() = runReceiverGate(Scenario.KEYBOARD)

    @Test fun phoneTrackpadScrollTargetsSelectedHostedApp() = runReceiverGate(Scenario.SCROLL)

    @Test fun independentReceiverGetsPhoneTrackpadScroll() = runReceiverGate(Scenario.INDEPENDENT_SCROLL)

    @Test fun independentReceiverGetsUnscopedKeyboard() = runReceiverGate(Scenario.INDEPENDENT_KEYBOARD)

    @Test fun pickerSwitchTypeScrollAndTypeAgain() = runReceiverGate(Scenario.COMBINED)

    @Test fun rawClickSelectTypeScrollAndTypeAgain() = runReceiverGate(Scenario.RAW_COMBINED)

    @Test fun bulkControlsLeavePhoneAndOtherWorkspaceAlone() = runReceiverGate(Scenario.BULK_SCOPE)

    private enum class Scenario { KEYBOARD, SCROLL, STRIP, INDEPENDENT_SCROLL, INDEPENDENT_KEYBOARD, COMBINED, RAW_COMBINED, BULK_SCOPE, MOTION, WIDTH, HANDOFF, GYRO, HORIZONTAL }

    @Test fun flatStripRevealsWindowsWithoutMovingPhoneOrRelaunchingApps() = runReceiverGate(Scenario.STRIP)

    @Test fun windowTransitionsMoveAndSettleWithoutReplacingTasks() = runReceiverGate(Scenario.MOTION)

    @Test fun framedWidthSurvivesClosingAndRelaunchingExistingApp() = runReceiverGate(Scenario.WIDTH)

    @Test fun excludedOnboardingHandsOffWithoutBlankWindow() = runReceiverGate(Scenario.HANDOFF)

    @Test fun phoneTrackpadScrollsHorizontally() = runReceiverGate(Scenario.HORIZONTAL)

    @Test fun phoneGyroKeepsTouchOnTheRenderedTarget() = runReceiverGate(Scenario.GYRO)

    private fun runReceiverGate(scenario: Scenario) {
        val displays = context.getSystemService(DisplayManager::class.java)
        val workspaceDisplay = checkNotNull(displays.displays.firstOrNull {
            it.displayId != 0 && it.name == "Emulator 2D Display"
        }) { "Create the emulator secondary display with adb emu multidisplay add 1 1920 1080 160 0" }
        val displayId = workspaceDisplay.displayId
        var beast: BeastActivity? = null
        var phone: MainActivity? = null
        var helperPid = ""
        val previousAutoStart = com.lateral.DesktopShellSettings.autoStart(context)
        // The disposable AVD is reused. A prior test or UI walkthrough may have left desktop mode off.
        com.lateral.DesktopShellSettings.setAutoStart(context, true)
        val independent = scenario in setOf(Scenario.INDEPENDENT_SCROLL, Scenario.INDEPENDENT_KEYBOARD, Scenario.COMBINED, Scenario.RAW_COMBINED, Scenario.BULK_SCOPE, Scenario.GYRO, Scenario.HORIZONTAL)
        val fixturePackage = if (independent) "dev.lateral.inputcanary" else instrumentation.context.packageName
        val widthPrefs = context.getSharedPreferences("workspace_tasks", android.content.Context.MODE_PRIVATE)
        val widthKey = "framed_width.v1." + fixturePackage
        val originalWidth = if (scenario == Scenario.WIDTH) widthPrefs.getString(widthKey, null) else null
        if (scenario == Scenario.WIDTH) widthPrefs.edit().remove(widthKey).apply()
        try {
            val apk = context.applicationInfo.sourceDir
            val pipes = instrumentation.uiAutomation.executeShellCommandRw("sh")
            val input = ParcelFileDescriptor.AutoCloseOutputStream(pipes[1])
            val output = ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader()
            input.write("echo \$\$; exec env CLASSPATH='$apk' app_process /system/bin --nice-name=lateral_usb_test com.lateral.privileged.PrivilegedServer --usb-adb-bootstrap\n".toByteArray())
            input.flush()
            val startup = java.util.concurrent.FutureTask {
                helperPid = checkNotNull(output.readLine()).trim()
                check(output.readLine() == "LATERAL_USB_READY") { "Production helper did not become ready" }
            }
            Thread(startup, "emulator-usb-bootstrap").apply { isDaemon = true; start() }
            startup.get(20, java.util.concurrent.TimeUnit.SECONDS)
            input.close()
            output.close()
            waitUntil("USB bootstrap READY") { PrivilegedService.bridgeTransport() == PrivilegedService.BridgeTransport.USB }
            PrivilegedService.taskSnapshots().filter { it.packageName == fixturePackage || it.packageName == instrumentation.context.packageName }
                .forEach { PrivilegedService.removeTask(it.taskId) }
            instrumentation.runOnMainSync {
                WorkspaceState.tasks.filter { it.packageName == fixturePackage || it.packageName == instrumentation.context.packageName }.forEach {
                    it.androidTaskId?.let { taskId -> PrivilegedService.removeTask(taskId) }
                    WorkspaceState.removeClosed(it.id)
                }
            }
            if (scenario == Scenario.BULK_SCOPE) {
                val ordinary = android.content.Intent().setClassName(instrumentation.context.packageName, FixtureOneActivity::class.java.name)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                instrumentation.runOnMainSync {
                    context.startActivity(ordinary, ActivityOptions.makeBasic().apply { launchDisplayId = Display.DEFAULT_DISPLAY }.toBundle())
                }
                waitUntil("disposable ordinary phone app exists on display 0", onMain = false) {
                    PrivilegedService.taskSnapshots().any {
                        it.packageName == instrumentation.context.packageName && it.displayId == Display.DEFAULT_DISPLAY
                    }
                }
            }
            // Launch PhoneUI on display 0 and prove a routed touch changes visible UI state.
            val phoneIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
                .setClass(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
            instrumentation.runOnMainSync { context.startActivity(phoneIntent) }
            waitUntil("PhoneUI resumes") {
                phone = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull()
                phone != null
            }
            val options = ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
            val beastIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
                .setClass(context, BeastActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
            instrumentation.runOnMainSync { context.startActivity(beastIntent, options.toBundle()) }
            waitUntil("Beast activity resumes") {
                beast = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<BeastActivity>().firstOrNull()
                beast != null
            }
            Thread.sleep(1500)
            assertEquals(displayId, beast?.display?.displayId)
            check(context.packageManager.getApplicationInfo(fixturePackage, 0).enabled)
            if (scenario == Scenario.HANDOFF) {
                checkStartupHandoff(checkNotNull(phone), checkNotNull(beast), fixturePackage)
                return
            }
            lateinit var first: BeastTask
            lateinit var second: BeastTask
            instrumentation.runOnMainSync {
                first = WorkspaceState.launchNew(fixturePackage,
                    if (independent) "$fixturePackage.Receiver" else FixtureOneActivity::class.java.name, "Fixture One")
                second = WorkspaceState.launchNew(fixturePackage,
                    if (independent) "$fixturePackage.Second" else FixtureTwoActivity::class.java.name, "Fixture Two")
            }
            waitUntil("two hosted fixture tasks") { first.androidTaskId != null && second.androidTaskId != null && first.placement == TaskPlacement.BEAST_VISIBLE && second.placement == TaskPlacement.BEAST_VISIBLE }
            if (scenario == Scenario.STRIP) checkWindowStrip(checkNotNull(phone), checkNotNull(beast), first, second)
            else if (scenario == Scenario.MOTION) checkWindowMotion(checkNotNull(phone), checkNotNull(beast), first, second)
            else if (scenario == Scenario.GYRO) checkGyroTouchOwnership(checkNotNull(phone), checkNotNull(beast), first, second)
            else if (scenario == Scenario.WIDTH) checkWidthPersistence(checkNotNull(beast), first, second)
            else if (scenario == Scenario.BULK_SCOPE) checkBulkScope(checkNotNull(phone), checkNotNull(beast), first, second)
            else checkFixtureInput(checkNotNull(phone), checkNotNull(beast), first, second,
                scenario in setOf(Scenario.SCROLL, Scenario.INDEPENDENT_SCROLL, Scenario.HORIZONTAL), independent, scenario == Scenario.COMBINED || scenario == Scenario.RAW_COMBINED, scenario == Scenario.RAW_COMBINED, scenario == Scenario.HORIZONTAL)

        } finally {
            PrivilegedService.taskSnapshots().filter { it.packageName == fixturePackage || it.packageName == instrumentation.context.packageName }
                .forEach { runCatching { PrivilegedService.removeTask(it.taskId) } }
            instrumentation.runOnMainSync { WorkspaceState.tasks.filter { it.packageName == fixturePackage || it.packageName == instrumentation.context.packageName }.forEach { it.androidTaskId?.let { id -> runCatching { PrivilegedService.removeTask(id) } }; WorkspaceState.removeClosed(it.id) } }
            if (helperPid.matches(Regex("[0-9]+"))) shell("kill $helperPid")
            phone?.finishAndRemoveTask()
            beast?.finishAndRemoveTask()
            com.lateral.DesktopShellSettings.setAutoStart(context, previousAutoStart)
            if (scenario == Scenario.WIDTH) {
                widthPrefs.edit().apply {
                    if (originalWidth == null) remove(widthKey) else putString(widthKey, originalWidth)
                }.apply()
            }

        }
    }

    private fun checkFixtureInput(phone: MainActivity, beast: BeastActivity, first: BeastTask, second: BeastTask, scrollOnly: Boolean, independent: Boolean, combined: Boolean, rawSelection: Boolean, horizontal: Boolean) {
        val fixturePackage = instrumentation.context.packageName
        fun receipt(task: BeastTask): String {
            val name = task.activityName.substringAfterLast('.')
            if (!independent) return shell("run-as $fixturePackage cat shared_prefs/$name.xml")
            val identity = "$name display=${task.androidDisplayId} task=${task.androidTaskId}"
            return shell("logcat -d -s IndependentInput:I").lineSequence().filter { identity in it }.joinToString("\n")
        }
        for (task in listOf(first, second)) {
            assertTrue("External fixture lives on its own hosted display", task.androidDisplayId > 0)
                        waitUntil("editor fixture ready", onMain = false) {
                if (independent) "ready " in receipt(task) else receipt(task).contains("name=\"ready\" value=\"true\"")
            }
        }
        val cardsField = BeastActivity::class.java.getDeclaredField("cards").apply { isAccessible = true }
        val controllerField = MainActivity::class.java.getDeclaredField("inputController").apply { isAccessible = true }
        fun select(task: BeastTask) {
            instrumentation.runOnMainSync {
                val card = checkNotNull((cardsField.get(beast) as Map<*, *>)[task.id] as? View)
                val target = android.graphics.Rect()
                assertTrue("The hosted app is onscreen", card.getGlobalVisibleRect(target))
                val controller = controllerField.get(phone) as com.lateral.InputController
                controller.handleEvent(com.lateral.TrackpadEvent.Move(
                    (target.centerX() - controller.cursorX) / controller.sensitivity,
                    (target.centerY() - controller.cursorY) / controller.sensitivity,
                ))
                controller.handleEvent(com.lateral.TrackpadEvent.LeftClick)
            }
            waitUntil("input focus follows selected fixture") { WorkspaceState.focusedTaskId == task.id }
        }
        fun phoneText(): String {
            var value = ""
            instrumentation.runOnMainSync { value = (field(phone, "beastSearchField") as android.widget.EditText).text.toString() }
            return value
        }
        val initialPhoneText = phoneText()
        fun selectInPicker(task: BeastTask) {
            fun find(root: View, matches: (View) -> Boolean): View? {
                if (root.isShown && matches(root)) return root
                if (root is android.view.ViewGroup) {
                    for (i in 0 until root.childCount) find(root.getChildAt(i), matches)?.let { return it }
                }
                return null
            }
            fun activate(view: () -> View) {
                instrumentation.runOnMainSync {
                    val control = view()
                    assertTrue("User-facing control is visible", control.isShown)
                    assertTrue(control.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                }
            }
            val menuField = BeastActivity::class.java.getDeclaredField("workspaceMenu").apply { isAccessible = true }
            Thread.sleep(BeastControlDebouncer.DEBOUNCE_MS + 50L)
            activate { checkNotNull(find(beast.window.decorView) { it.contentDescription?.startsWith("Open windows") == true }) }
            waitUntil("window picker opens") { (menuField.get(beast) as? android.app.Dialog)?.isShowing == true }
            activate {
                val menu = menuField.get(beast) as android.app.Dialog
                val options = mutableListOf<View>()
                fun gather(node: View) {
                    if (node.isShown && node.contentDescription?.startsWith("${task.label}. Workspace") == true) options += node
                    if (node is android.view.ViewGroup) for (i in 0 until node.childCount) gather(node.getChildAt(i))
                }
                gather(menu.window!!.decorView)
                val duplicateIndex = WorkspaceState.tasks.filter { it.label == task.label }.indexOfFirst { it.id == task.id }
                checkNotNull(options.getOrNull(duplicateIndex))
            }
            waitUntil("window picker selects exact existing task") {
                WorkspaceState.focusedTaskId == task.id && (menuField.get(beast) as? android.app.Dialog)?.isShowing != true
            }
        }
        fun scrollAfterSelection(target: BeastTask, inactive: BeastTask) {
            // Selecting a window can animate the strip. Aim at its content once it
            // has settled; selection and cursor position are independent.
            instrumentation.waitForIdleSync()
            waitUntil("focused card is fully revealed") {
            val card = (cardsField.get(beast) as Map<*, *>)[target.id] as View
            val viewport = field(beast, "workspaceSurface") as android.widget.HorizontalScrollView
            card.left >= viewport.scrollX &&
                (card.right <= viewport.scrollX + viewport.width || card.width >= viewport.width)
            }
            if (!independent) select(target)
            val point = android.graphics.Point()
            lateinit var surface: TaskSurfaceView
            lateinit var controller: com.lateral.InputController
            instrumentation.runOnMainSync {
            val card = (cardsField.get(beast) as Map<*, *>)[target.id] as View
            surface = card.javaClass.getDeclaredField("surface").apply { isAccessible = true }.get(card) as TaskSurfaceView
            val bounds = android.graphics.Rect()
            assertTrue("Hosted surface is visible", surface.getGlobalVisibleRect(bounds))
            point.set(bounds.centerX(), bounds.centerY())
            controller = controllerField.get(phone) as com.lateral.InputController
            controller.handleEvent(com.lateral.TrackpadEvent.Move(
                (point.x - controller.cursorX) / controller.sensitivity,
                (point.y - controller.cursorY) / controller.sensitivity,
            ))
            }
            val gestureEvents = java.util.Collections.synchronizedList(mutableListOf<com.lateral.TrackpadEvent>())
            val trackpadBounds = android.graphics.Rect()
            instrumentation.runOnMainSync {
            val pad = field(phone, "trackpad") as com.lateral.TrackpadView
            assertTrue("PhoneUI trackpad enabled; autoStart=${com.lateral.DesktopShellSettings.autoStart(context)} " +
                "external=${BeastActivity.findExternalDisplay(phone)?.displayId}", pad.isEnabled)
            assertTrue(pad.getGlobalVisibleRect(trackpadBounds))
            val original = pad.onMouseEvent
            pad.onMouseEvent = { event -> gestureEvents += event; original?.invoke(event) }
            }
            fun scrollY(task: BeastTask): Int {
            val value = receipt(task)
            val pattern = if (independent) Regex("scrolled .* y=(\\d+)") else Regex("name=\"scrollY\" value=\"(\\d+)\"")
            return pattern.findAll(value).lastOrNull()?.groupValues?.get(1)?.toInt() ?: 0
            }
            val secondaryY = scrollY(inactive)
            val initialY = scrollY(target)
            val center = trackpadBounds.exactCenterX()
            val y = trackpadBounds.top + trackpadBounds.height() * .25f
            val spacing = trackpadBounds.width() * .12f
            val start = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int, count: Int, offset: Float) {
            val props = Array(count) { index -> MotionEvent.PointerProperties().apply {
                id = index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coords = Array(count) { index -> MotionEvent.PointerCoords().apply {
                x = center + (if (index == 0) -spacing else spacing) + (if (horizontal) offset else 0f)
                this.y = y + if (horizontal) 0f else offset
                pressure = 1f
                size = 1f
            } }
            val event = MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, Display.DEFAULT_DISPLAY)
                assertTrue("Phone touch accepted", instrumentation.uiAutomation.injectInputEvent(event, true))
            }
            finally { event.recycle() }
            }
            val pointerOne = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            val travel = if (horizontal) -trackpadBounds.width() * .075f else trackpadBounds.height() * .14f
            fun swipe() {
                touch(MotionEvent.ACTION_DOWN, 1, 0f)
                touch(MotionEvent.ACTION_POINTER_DOWN or pointerOne, 2, 0f)
                for (i in 1..4) touch(MotionEvent.ACTION_MOVE, 2, travel * i)
                touch(MotionEvent.ACTION_POINTER_UP or pointerOne, 2, travel * 4)
                touch(MotionEvent.ACTION_UP, 1, travel * 4)
            }
            val strip = field(beast, "workspaceSurface") as DesktopWorkspaceView
            val initialStrip = strip.scrollX
            swipe()
            if (horizontal) {
                waitUntil("two-finger horizontal gesture moves app content", onMain = false) {
                    receipt(target).lineSequence().any { "hscrolled " in it && !it.endsWith(" x=0") }
                }
                assertTrue("inactive app receives no wheel",
                    receipt(inactive).lineSequence().none { "wheel " in it })
                assertEquals(initialY, scrollY(target))
                assertEquals("hosted wheel does not pan strip", initialStrip, strip.scrollX)
                instrumentation.runOnMainSync {
                    strip.getChildAt(0).minimumWidth = strip.width * 2
                    strip.getChildAt(0).requestLayout()
                }
                waitUntil("workspace overflows") { strip.getChildAt(0).width >= strip.width * 2 }
                val bounds = android.graphics.Rect()
                instrumentation.runOnMainSync {
                    strip.scrollTo(0, 0)
                    assertTrue(strip.getGlobalVisibleRect(bounds))
                    controller.handleEvent(com.lateral.TrackpadEvent.Move(
                        (bounds.centerX() - controller.cursorX) / controller.sensitivity,
                        (bounds.bottom - 2 - controller.cursorY) / controller.sensitivity,
                    ))
                }
                swipe()
                waitUntil("two fingers over a workspace gap pan the strip") { strip.scrollX > 0 }
                instrumentation.runOnMainSync {
                    strip.scrollTo(0, 0)
                    val mid = bounds.left + bounds.width() / 4
                    val yBar = bounds.bottom - 2
                    assertTrue(strip.isScrollbarHitAt(mid, yBar))
                    fun pointer(x: Int, action: Int) = beast.routeAppPointer(
                        beast.display!!.displayId, x, yBar, action, MotionEvent.BUTTON_PRIMARY,
                        if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_PRIMARY,
                    )
                    assertTrue(pointer(mid, MotionEvent.ACTION_DOWN))
                    assertTrue(pointer(bounds.left + bounds.width() * 3 / 4, MotionEvent.ACTION_MOVE))
                    assertTrue(pointer(bounds.left + bounds.width() * 3 / 4, MotionEvent.ACTION_UP))
                    assertTrue("drag moves the scrollbar", strip.scrollX > 0)
                }
                return
            }
            if (synchronized(gestureEvents) { gestureEvents.none { it is com.lateral.TrackpadEvent.Scroll } }) {
            val dispatch = shell("dumpsys input").lineSequence().filter { line ->
                "FocusedDisplay" in line || ("displayId=0" in line && "inputConfig=" in line)
            }.toList().takeLast(30).joinToString("\n")
            val reasons = shell("logcat -d -s InputDispatcher:V HostedKeyboardFocus:D")
                .lineSequence().toList().takeLast(28).joinToString("\n")
            throw AssertionError("PhoneUI emitted no scroll; events=$gestureEvents pad=$trackpadBounds " +
                "phoneWindowFocus=${phone.hasWindowFocus()} pickerTarget=${target.androidTaskId}; $dispatch\n$reasons")
            }
            try {
            waitUntil("PhoneUI two-finger gesture moves the active app content", onMain = false) { scrollY(target) != initialY }
            } catch (failure: AssertionError) {
            val before = receipt(target)
            var surfaceRouted = false
            var workspaceRouted = false
            var cursor = ""
            instrumentation.runOnMainSync {
                cursor = "${controller.cursorX},${controller.cursorY}"
                workspaceRouted = beast.routeAppScroll(beast.display!!.displayId, point.x, point.y, -3f)
                surfaceRouted = surface.routeScrollAt(point.x, point.y, -3f)
            }
            val helperDelivered = runCatching {
                waitUntil("app receives the direct helper wheel", onMain = false) {
                    receipt(target).contains(if (independent) "wheel " else "name=\"wheelCount\"")
                }
            }.isSuccess
            val afterHelper = receipt(target)
            val hosted = context.getSystemService(DisplayManager::class.java).getDisplay(target.androidDisplayId)
            val size = android.graphics.Point()
            if (hosted != null) hosted.getRealSize(size) else instrumentation.runOnMainSync {
                size.set(
                    TaskSurfaceView::class.java.getDeclaredMethod("hostedWidth").apply { isAccessible = true }.invoke(surface) as Int,
                    TaskSurfaceView::class.java.getDeclaredMethod("hostedHeight").apply { isAccessible = true }.invoke(surface) as Int,
                )
            }
            val control = shell("input mouse -d ${target.androidDisplayId} scroll ${size.x / 2} ${size.y / 2} --axis VSCROLL,-3 2>&1")
            val shellDelivered = runCatching {
                waitUntil("app receives the Android shell wheel control", onMain = false) {
                    receipt(target) != afterHelper
                }
            }.isSuccess
            throw AssertionError(
                "PhoneUI events: $gestureEvents, cursor=$cursor target=$point; " +
                    "workspace=$workspaceRouted surface=$surfaceRouted; first before: $before " +
                    "helperDelivered=$helperDelivered afterHelper=$afterHelper; " +
                    "shellDelivered=$shellDelivered shell=$control; first after shell: ${receipt(target)}; " +
                    "second: ${receipt(inactive)}", failure,
            )
            }
            assertEquals("inactive fixture does not move", secondaryY, scrollY(inactive))
        }
        if (independent && !scrollOnly) {
            val phoneTask = phone.taskId
            val taskIds = listOf(first.androidTaskId, second.androidTaskId)
            for ((task, character) in listOf(first to "a", second to "b")) {
                if (rawSelection) select(task) else selectInPicker(task)
                assertEquals(taskIds, listOf(first.androidTaskId, second.androidTaskId))
                assertEquals(phoneTask, phone.taskId)
                assertEquals(Display.DEFAULT_DISPLAY, phone.display?.displayId)
                val code = if (character == "a") android.view.KeyEvent.KEYCODE_A else android.view.KeyEvent.KEYCODE_B
                val other = if (task.id == first.id) second else first
                val expected = "code=$code"
                val before = receipt(other)
                shell("input keyboard text $character")
                try {
                    waitUntil("selected independent editor receives $character", onMain = false) {
                        receipt(task).lineSequence().any { "key " in it && it.endsWith(expected) }
                    }
                } catch (failure: AssertionError) {
                    val originalSelected = receipt(task)
                    val originalOther = receipt(other)
                    val handoffTrace = shell("logcat -d -s HostedKeyboardFocus:D")
                    val taskId = checkNotNull(task.androidTaskId)
                    val liveBefore = PrivilegedService.taskSnapshots()
                    val phoneBefore = liveBefore.firstOrNull { it.taskId == phone.taskId }
                    // Test-only control on the exact synthetic task, after preserving the failed receipt.
                    val focus = shell("am task focus $taskId 2>&1")
                    shell("input keyboard text c")
                    val delivered = runCatching {
                        waitUntil("Android explicit focus delivers the follow-up key", onMain = false) {
                            receipt(task).lineSequence().any { "key " in it && it.endsWith("code=31") }
                        }
                    }.isSuccess
                    val phoneAfter = PrivilegedService.taskSnapshots().firstOrNull { it.taskId == phone.taskId }
                    throw AssertionError(
                        "selected=$originalSelected otherBefore=$before otherAfter=$originalOther; " +
                            "handoffTrace=$handoffTrace explicitFocus=$focus keyboardDelivered=$delivered selectedAfter=${receipt(task)} " +
                            "otherAfterControl=${receipt(other)} phoneTask=${phone.taskId} phoneDisplayBefore=${phoneBefore?.displayId} phoneDisplayAfter=${phoneAfter?.displayId}",
                        failure,
                    )
                }
                assertFalse("Inactive editor received $character", receipt(other).lineSequence().any { "key " in it && it.endsWith(expected) })
                if (combined) {
                    scrollAfterSelection(task, other)
                    val followUp = if (character == "a") "d" else "e"
                    val followCode = if (character == "a") android.view.KeyEvent.KEYCODE_D else android.view.KeyEvent.KEYCODE_E
                    shell("input keyboard text $followUp")
                    waitUntil("key after scroll reaches selected task", onMain = false) {
                        receipt(task).lineSequence().any { "key " in it && it.endsWith("code=$followCode") }
                    }
                    assertFalse("Key after scroll leaked into inactive task",
                        receipt(other).lineSequence().any { "key " in it && it.endsWith("code=$followCode") })
                    assertEquals(phoneTask, phone.taskId)
                    assertEquals(Display.DEFAULT_DISPLAY, phone.display?.displayId)
                }
            }
            assertEquals(initialPhoneText, phoneText())
            return
        }
        if (!scrollOnly) {
            fun nativeFocus() = shell("dumpsys window displays").lineSequence()
                .filter { it.contains("mTopFocusedDisplayId=") || it.contains("mCurrentFocus=") }
                .joinToString("; ")
            for ((task, expected) in listOf(first to "alpha", second to "bravo")) {
                select(task)
                val focusBefore = nativeFocus()
                shell("input keyboard text $expected")
                try {
                    waitUntil("text arrives in display ${task.androidDisplayId}", onMain = false) {
                        receipt(task).contains(">$expected</string>")
                    }
                } catch (failure: AssertionError) {
                    throw AssertionError(
                        "Selected ${task.activityName}; before: $focusBefore; after: ${nativeFocus()}; " +
                            "first receipt: ${receipt(first)}; second receipt: ${receipt(second)}",
                        failure,
                    )
                }
            }
            assertTrue("First editor retained its own text", receipt(first).contains(">alpha</string>"))
            assertTrue("Second editor retained its own text", receipt(second).contains(">bravo</string>"))
            assertEquals(initialPhoneText, phoneText())
            return
        }

        if (independent) selectInPicker(first) else select(first)
        scrollAfterSelection(first, second)
        assertEquals(initialPhoneText, phoneText())
    }

    private fun checkBulkScope(phone: MainActivity, beast: BeastActivity, first: BeastTask, second: BeastTask) {
        val phoneTask = phone.taskId
        val firstId = checkNotNull(first.androidTaskId)
        val secondId = checkNotNull(second.androidTaskId)
        val initial = PrivilegedService.taskSnapshots()
        val phoneSurvivors = initial.filter { it.displayId == Display.DEFAULT_DISPLAY }.map { it.taskId }.toSet()
        assertTrue("At least one ordinary phone task in the fixture", phoneSurvivors.any { it != phoneTask })
        val other = if (WorkspaceState.activeWorkspace == 2) 3 else 2
        instrumentation.runOnMainSync {
            WorkspaceState.minimize(first.id)
            WorkspaceState.minimize(second.id)
            WorkspaceState.moveToWorkspace(second.id, other, follow = false)
        }
        assertEquals(TaskPlacement.BEAST_MINIMIZED, first.placement)
        assertEquals(TaskPlacement.BEAST_MINIMIZED, second.placement)
        fun invokeMenu(name: String) = instrumentation.runOnMainSync {
            BeastActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(beast)
        }
        val menuField = BeastActivity::class.java.getDeclaredField("workspaceMenu").apply { isAccessible = true }
        fun clickCommand(title: String) {
            waitUntil("menu is ready") { (menuField.get(beast) as? android.app.Dialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val window = checkNotNull((menuField.get(beast) as android.app.Dialog).window)
                fun find(view: View): View? {
                    if (view.isShown && view.isClickable && view.contentDescription?.startsWith(title) == true) return view
                    if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                    return null
                }
                val command = checkNotNull(find(window.decorView)) { "Missing accessible command $title" }
                assertTrue(command.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            }
        }
        invokeMenu("showWorkspaceMenu")
        clickCommand("SHOW ALL")
        waitUntil("only this workspace restores") {
            first.placement == TaskPlacement.BEAST_VISIBLE && second.placement == TaskPlacement.BEAST_MINIMIZED
        }
        Thread.sleep(BeastControlDebouncer.DEBOUNCE_MS + 50L)
        assertEquals("The emulator fixture will close only its own task", listOf(first.id), WorkspaceState.closeAllCandidates().map { it.id })
        invokeMenu("confirmCloseAllTasks")
        clickCommand("CLOSE WORKSPACE WINDOWS")
        waitUntil("selected hosted task closes", onMain = false) {
            PrivilegedService.taskSnapshots().none { it.taskId == firstId }
        }
        val after = PrivilegedService.taskSnapshots()
        assertTrue("Other-workspace task retained", after.any { it.taskId == secondId })
        assertTrue("Phone tasks retained on display 0", phoneSurvivors.all { id -> after.any { it.taskId == id && it.displayId == Display.DEFAULT_DISPLAY } })
    }

    private fun checkGyroTouchOwnership(phone: MainActivity, beast: BeastActivity, first: BeastTask, second: BeastTask) {
        val cards = BeastActivity::class.java.getDeclaredField("cards").apply { isAccessible = true }
        val input = MainActivity::class.java.getDeclaredField("inputController").apply { isAccessible = true }.get(phone) as com.lateral.InputController
        val id = checkNotNull(beast.display).displayId
        fun receipts(task: BeastTask): List<String> = shell("logcat -d -s IndependentInput:I")
            .lineSequence().filter { "touch " in it && "task=${task.androidTaskId} " in it }.toList()
        fun point(task: BeastTask): Pair<Float, Float> {
            val card = checkNotNull((cards.get(beast) as Map<*, *>)[task.id] as? View)
            val surface = card.javaClass.getDeclaredField("surface").apply { isAccessible = true }.get(card) as View
            val rect = android.graphics.Rect()
            assertTrue(surface.getGlobalVisibleRect(rect))
            val viewport = checkNotNull(com.lateral.WorkspaceCursor.viewport(id))
            return rect.centerX().toFloat() / viewport.width to rect.centerY().toFloat() / viewport.height
        }
        val gyro = MainActivity::class.java.getDeclaredMethod("getGyroPointer").apply { isAccessible = true }
            .invoke(phone) as com.lateral.GyroPointer
        val neutral = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        instrumentation.runOnMainSync { phone.attachGyroControlsForTest() }
        val mode = field(phone, "gyroModeCommand")
        val pad = field(phone, "gyroTapPad")
        val recenter = field(phone, "gyroRecenterCommand")
        instrumentation.runOnMainSync {
            WorkspaceState.setMode(first.id, PresentationMode.PHONE)
            WorkspaceState.setMode(second.id, PresentationMode.PHONE)
            assertTrue(mode.performClick())
            gyro.acceptPose(neutral)
        }
        waitUntil("PhoneUI switches from trackpad to laser mode") {
            pad.isShown && pad.isEnabled && recenter.isShown && !field(phone, "trackpad").isShown &&
                com.lateral.WorkspaceCursor.position().laser
        }
        val downAt = android.os.SystemClock.uptimeMillis()
        fun touch(action: Int, y: Float) {
            val event = MotionEvent.obtain(downAt, android.os.SystemClock.uptimeMillis(), action, 100f, y, 0)
            try { assertTrue(pad.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        fun aimThenDown() {
            val (ax, ay) = point(first)
            val (bx, by) = point(second)
            input.aimLaser(ax, ay)
            // Deliberately exercise the real renderer, then queue a different aim before DOWN.
            val bitmap = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            try { field(beast, "cursorOverlay").draw(android.graphics.Canvas(bitmap)) } finally { bitmap.recycle() }
            input.aimLaser(bx, by)
            touch(MotionEvent.ACTION_DOWN, 180f)
        }
        val originalPhone = phone.taskId
        val initialFirst = receipts(first).size
        val initialSecond = receipts(second).size
        instrumentation.runOnMainSync { aimThenDown() }
        waitUntil("last drawn cursor receives native touchscreen DOWN", onMain = false) {
            receipts(first).drop(initialFirst).any { "action=0" in it && "tool=1" in it }
        }
        instrumentation.runOnMainSync {
            val (x, y) = point(second)
            input.aimLaser(x, y)
        }
        assertTrue("phone rotation alone does not deliver a move", receipts(first).drop(initialFirst).none { "action=2" in it })
        instrumentation.runOnMainSync { touch(MotionEvent.ACTION_MOVE, 120f) }
        waitUntil("finger drag reaches the original window", onMain = false) {
            receipts(first).drop(initialFirst).any { "action=2" in it }
        }
        instrumentation.runOnMainSync { touch(MotionEvent.ACTION_UP, 100f) }
        waitUntil("original native touch ends", onMain = false) {
            receipts(first).drop(initialFirst).any { "action=1" in it && "tool=1" in it }
        }
        fun y(line: String) = line.substringAfter(" y=").substringBefore(' ').toFloat()
        val trace = receipts(first).drop(initialFirst)
        assertTrue(y(trace.first { "action=1" in it }) < y(trace.first { "action=2" in it }))
        assertEquals("no touch jumps to the second app", initialSecond, receipts(second).size)

        val cancellationStart = receipts(first).size
        val oldScale = com.lateral.WorkspaceCursor.inputGeometry(id)!!.scaleX
        instrumentation.runOnMainSync {
            aimThenDown()
            com.lateral.WorkspaceCursor.publishHorizontalTransform(id, if (oldScale == .8f) .9f else .8f)
            touch(MotionEvent.ACTION_MOVE, 150f)
            touch(MotionEvent.ACTION_UP, 130f)
            com.lateral.WorkspaceCursor.publishHorizontalTransform(id, oldScale)
        }
        waitUntil("geometry change cancels rather than forwarding a stale UP", onMain = false) {
            val actions = receipts(first).drop(cancellationStart)
            actions.any { "action=3" in it } && actions.none { "action=1" in it }
        }
        // UP may activate the native editor. Recenter is correctly disabled while typing.
        instrumentation.runOnMainSync { HostedTextInputSession.close() }
        waitUntil("recenter is available after leaving the keyboard") { recenter.isEnabled && gyro.active }
        val beforeCenter = receipts(first).size + receipts(second).size
        instrumentation.runOnMainSync {
            gyro.invalidateCenter()
            assertTrue(recenter.performClick())
            gyro.acceptPose(floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f))
            assertFalse("vertical phone is not yet a valid center", gyro.ready)
            assertFalse("no rendered laser is armed", pad.isEnabled)
            gyro.acceptPose(neutral)
            assertTrue("valid pose arms the gyro after recenter", gyro.ready)
            assertEquals(.5f, com.lateral.WorkspaceCursor.position().xFraction, .002f)
            assertEquals(.5f, com.lateral.WorkspaceCursor.position().yFraction, .002f)
            assertTrue(field(phone, "trackpadModeCommand").performClick())
        }
        assertEquals("Recenter is local, not a remote touch", beforeCenter, receipts(first).size + receipts(second).size)
        waitUntil("trackpad returns independently", onMain = true) {
            field(phone, "trackpad").isShown && !pad.isShown && !com.lateral.WorkspaceCursor.position().laser
        }
        assertEquals(originalPhone, phone.taskId)
        assertEquals(Display.DEFAULT_DISPLAY, phone.display?.displayId)
    }

    private fun checkStartupHandoff(phone: MainActivity, beast: BeastActivity, fixturePackage: String) {
        lateinit var first: BeastTask
        instrumentation.runOnMainSync {
            first = WorkspaceState.launchNew(fixturePackage, LaunchHandoffFixtureActivity::class.java.name, "Starting document")
        }
        val phoneId = phone.taskId
        waitUntil("excluded startup activity is live on the provisioned display") {
            first.pendingDisplayId?.let { it > 0 } == true && first.androidTaskId == null
        }
        val source = checkNotNull(first.pendingDisplayId)
        waitUntil("onboarding Activity starts the replacement from the expected display", onMain = false) {
            shell("logcat -d -s StartupHandoffFixture:I").contains("replacement launched from display=$source")
        }
        waitUntil("replacement document appears as a separate task") {
            WorkspaceState.visibleTasks().any {
                it.packageName == fixturePackage && it.activityName == LaunchHandoffDocumentActivity::class.java.name &&
                    it.androidTaskId != null
            }
        }
        waitUntil("abandoned blank startup card leaves the desktop") {
            WorkspaceState.visibleTasks().none { it.id == first.id }
        }
        instrumentation.runOnMainSync {
            assertEquals(1, WorkspaceState.visibleTasks().count { it.packageName == fixturePackage })
            assertEquals(phoneId, phone.taskId)
            assertEquals(Display.DEFAULT_DISPLAY, phone.display?.displayId)
            assertNotEquals(Display.DEFAULT_DISPLAY, beast.display?.displayId)
        }
    }

    private fun checkWidthPersistence(beast: BeastActivity, first: BeastTask, second: BeastTask) {
        val prefs = context.getSharedPreferences("workspace_tasks", android.content.Context.MODE_PRIVATE)
        val key = "framed_width.v1." + first.packageName
        val old = prefs.getString(key, null)
        val firstAndroidId = checkNotNull(first.androidTaskId)
        val seen = BeastActivity::class.java.getDeclaredField("cards").apply { isAccessible = true }
        val menu = BeastActivity::class.java.getDeclaredField("workspaceMenu").apply { isAccessible = true }
        fun card(task: BeastTask) = checkNotNull((seen.get(beast) as Map<*, *>)[task.id] as? BeastTaskCard)
        fun find(view: View, matches: (String) -> Boolean): View? {
            if (view.isShown && view.contentDescription?.let { matches(it.toString()) } == true) return view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) {
                find(view.getChildAt(i), matches)?.let { return it }
            }
            return null
        }
        fun click(view: () -> View) = instrumentation.runOnMainSync {
            assertTrue(view().performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        try {
            fun chooseWidth(name: String, contracting: Boolean) {
                Thread.sleep(BeastControlDebouncer.DEBOUNCE_MS + 50L)
                click { checkNotNull(find(card(first)) { it.startsWith("Window actions:") }) }
                waitUntil("window actions opens") { (menu.get(beast) as? android.app.Dialog)?.isShowing == true }
                val changed = java.util.concurrent.CountDownLatch(1)
                val window = beast.window.decorView
                val deadline = android.os.SystemClock.uptimeMillis() + 1500L
                window.postOnAnimation(object : Runnable {
                    override fun run() {
                        val scale = card(first).scaleX
                        if (if (contracting) scale > 1.01f else scale < .99f) changed.countDown()
                        else if (android.os.SystemClock.uptimeMillis() < deadline) window.postOnAnimation(this)
                    }
                })
                click { checkNotNull(find((menu.get(beast) as android.app.Dialog).window!!.decorView) { it.startsWith(name) }) }
                assertTrue("$name shows an intermediate window size", changed.await(2, java.util.concurrent.TimeUnit.SECONDS))
                waitUntil("$name settles to unscaled final content") { card(first).scaleX == 1f }
            }
            assertTrue("The test requires Android animations on", android.animation.ValueAnimator.areAnimatorsEnabled())
            chooseWidth("PHONE WIDTH", contracting = true)
            waitUntil("explicit phone width is stored and other window is unchanged") {
                first.mode == PresentationMode.PHONE && second.mode == PresentationMode.TABLET &&
                    prefs.getString(key, null) == "PHONE" && card(first).width < card(second).width
            }
            chooseWidth("TABLET WIDTH", contracting = false)
            assertEquals("TABLET", prefs.getString(key, null))
            chooseWidth("PHONE WIDTH", contracting = true)
            instrumentation.runOnMainSync { WorkspaceState.setMode(first.id, PresentationMode.FULLSCREEN) }
            assertEquals("PHONE", prefs.getString(key, null))
            instrumentation.runOnMainSync { WorkspaceState.setMode(first.id, PresentationMode.PHONE) }
            waitUntil("fullscreen returns to phone width") { first.mode == PresentationMode.PHONE && card(first).parent === field(beast, "taskStrip") }
            Thread.sleep(BeastControlDebouncer.DEBOUNCE_MS + 50L)
            click { checkNotNull(find(card(first)) { it == "Close window" }) }
            waitUntil("closed window removed from registry") { WorkspaceState.tasks.none { it.id == first.id } }
            lateinit var reopened: BeastTask
            instrumentation.runOnMainSync { reopened = WorkspaceState.launchNew(first.packageName, first.activityName, first.label) }
            waitUntil("new Android task keeps the chosen width") {
                reopened.androidTaskId != null && reopened.placement == TaskPlacement.BEAST_VISIBLE &&
                    reopened.mode == PresentationMode.PHONE && card(reopened).width in 1 until card(second).width
            }
            assertNotEquals(firstAndroidId, reopened.androidTaskId)

            val display = checkNotNull(beast.display)
            val profileKey = com.lateral.DisplayPreferences.target(beast, display)
            val original = com.lateral.DisplayPreferences.load(beast, profileKey)
            val surfaceField = BeastTaskCard::class.java.getDeclaredField("surface").apply { isAccessible = true }
            fun surface() = surfaceField.get(card(reopened)) as TaskSurfaceView
            val sourceDpi = surface().targetDensityDpi
            val sourceScale = surface().renderScale
            val oldTaskId = reopened.androidTaskId
            val initialShellHeight = (field(beast, "toolbar") as View).height
            try {
                val newUiScale = if (original.uiScale < 1.30f) 1.35f else 1.10f
                instrumentation.runOnMainSync {
                    com.lateral.DisplayPreferences.save(beast, profileKey, original.copy(uiScale = newUiScale))
                }
                waitUntil("shell resizes separately from hosted app density") {
                    val shell = field(beast, "toolbar") as View
                    shell.height > 0 && shell.height != initialShellHeight &&
                        surface().isAvailable && card(reopened).parent === field(beast, "taskStrip")
                }
                assertEquals(sourceDpi, surface().targetDensityDpi)
                assertEquals(sourceScale, surface().renderScale, .001f)
                assertEquals(oldTaskId, reopened.androidTaskId)
                val newAppScale = if (original.hostedScale < 1.15f) 1.20f else 1.00f
                instrumentation.runOnMainSync {
                    com.lateral.DisplayPreferences.save(beast, profileKey,
                        original.copy(uiScale = newUiScale, hostedScale = newAppScale))
                }
                waitUntil("hosted app scaling changes only its render scale") {
                    kotlin.math.abs(surface().renderScale - sourceScale) > .01f
                }
                assertEquals(sourceDpi, surface().targetDensityDpi)
                assertEquals(oldTaskId, reopened.androidTaskId)
            } finally {
                instrumentation.runOnMainSync { com.lateral.DisplayPreferences.save(beast, profileKey, original) }
            }
        } finally {
            prefs.edit().apply { if (old == null) remove(key) else putString(key, old) }.apply()
        }
    }

    private fun checkWindowMotion(phone: MainActivity, beast: BeastActivity, first: BeastTask, second: BeastTask) {
        val lane = field(beast, "taskStrip")
        val seen = BeastActivity::class.java.getDeclaredField("cards").apply { isAccessible = true }
        fun card(task: BeastTask) = checkNotNull((seen.get(beast) as Map<*, *>)[task.id] as? BeastTaskCard)
        waitUntil("two laid-out regular windows") {
            card(first).width > 0 && card(second).width > 0 && card(first).left < card(second).left
        }
        val phoneId = phone.taskId
        val ids = listOf(first.androidTaskId, second.androidTaskId)
        fun exercise(label: String, moving: () -> Boolean, settled: () -> Boolean, action: () -> Unit) {
            val observed = java.util.concurrent.CountDownLatch(1)
            instrumentation.runOnMainSync {
                val deadline = android.os.SystemClock.uptimeMillis() + 1500L
                val monitor = object : Runnable {
                    override fun run() {
                        if (moving()) observed.countDown()
                        else if (android.os.SystemClock.uptimeMillis() < deadline) lane.postOnAnimation(this)
                    }
                }
                action()
                lane.postOnAnimation(monitor)
            }
            assertTrue("$label shows an intermediate visual state", observed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            waitUntil("$label settles", predicate = settled)
            assertEquals("retains existing Android tasks", ids, listOf(first.androidTaskId, second.androidTaskId))
            assertEquals(phoneId, phone.taskId)
            assertEquals(Display.DEFAULT_DISPLAY, phone.display?.displayId)
        }
        assertTrue("The test requires Android animations on", android.animation.ValueAnimator.areAnimatorsEnabled())
        exercise("Minimize", { card(second).translationX > 0f },
            { card(first).parent == null && card(second).translationX == 0f }) {
            fun findMinimize(view: View): View? {
                if (view.contentDescription == "Minimize window") return view
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) {
                    findMinimize(view.getChildAt(i))?.let { return it }
                }
                return null
            }
            assertTrue(checkNotNull(findMinimize(card(first))).performClick())
        }
        exercise("Restore", { card(first).translationY > 0f && card(first).alpha < 1f },
            { card(first).parent === lane && card(first).translationY == 0f && card(first).alpha == 1f }) {
            WorkspaceState.focus(first.id)
        }
        exercise("Reorder", { card(first).translationX < 0f && card(second).translationX > 0f },
            { card(second).left < card(first).left && card(first).translationX == 0f && card(second).translationX == 0f }) {
            WorkspaceState.move(first.id, 1)
        }
    }

    private fun checkWindowStrip(phone: MainActivity, beast: BeastActivity, first: BeastTask, second: BeastTask) {
        val strip = field(beast, "workspaceSurface") as android.widget.HorizontalScrollView
        val lane = field(beast, "taskStrip")
        val seen = BeastActivity::class.java.getDeclaredField("cards").apply { isAccessible = true }
        fun card(task: BeastTask) = checkNotNull((seen.get(beast) as Map<*, *>)[task.id] as? BeastTaskCard)
        fun find(root: View, matches: (View) -> Boolean): View? {
            if (root.isShown && matches(root)) return root
            if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) find(root.getChildAt(i), matches)?.let { return it }
            }
            return null
        }
        fun activate(view: () -> View) {
            instrumentation.runOnMainSync {
                val control = view()
                assertTrue("User-facing control is visible", control.isShown)
                assertTrue("Accessibility action activates the control",
                    control.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            }
        }
        val taskIds = listOf(first.androidTaskId, second.androidTaskId)
        val phoneTask = phone.taskId
        instrumentation.runOnMainSync {
            WorkspaceState.setMode(first.id, PresentationMode.TABLET)
            WorkspaceState.setMode(second.id, PresentationMode.TABLET)
        }
        waitUntil("both decorated cards ordered in an overflowing strip") {
            lane.width > strip.width && card(first).left < card(second).left
        }
        val menuField = BeastActivity::class.java.getDeclaredField("workspaceMenu").apply { isAccessible = true }
        for (target in listOf(second, first, second)) {
            Thread.sleep(BeastControlDebouncer.DEBOUNCE_MS + 50L)
            activate { checkNotNull(find(beast.window.decorView) { it.contentDescription?.startsWith("Open windows") == true }) }
            waitUntil("window picker opens for task ${target.id}") { (menuField.get(beast) as? android.app.Dialog)?.isShowing == true }
            activate {
                val menu = menuField.get(beast) as android.app.Dialog
                val candidates = mutableListOf<View>()
                fun gather(node: View) {
                    if (node.isShown && node.contentDescription?.startsWith("${target.label}. Workspace") == true) candidates += node
                    if (node is android.view.ViewGroup) for (i in 0 until node.childCount) gather(node.getChildAt(i))
                }
                gather(menu.window!!.decorView)
                val duplicateIndex = WorkspaceState.tasks.filter { it.label == target.label }.indexOfFirst { it.id == target.id }
                checkNotNull(candidates.getOrNull(duplicateIndex))
            }
            waitUntil("selected card revealed on external display, phone remains separate") {
                val bounds = android.graphics.Rect()
                val pos = card(target)
                WorkspaceState.focusedTaskId == target.id &&
                    pos.getGlobalVisibleRect(bounds) && bounds.width() >= minOf(pos.width, strip.width) - 48 &&
                    phone.display?.displayId == Display.DEFAULT_DISPLAY && phone.taskId == phoneTask
            }
            assertEquals("Existing Android tasks were reused", taskIds, listOf(first.androidTaskId, second.androidTaskId))
        }
    }
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    private fun waitUntil(label: String, onMain: Boolean = true, predicate: () -> Boolean) {
        val end = android.os.SystemClock.uptimeMillis() + 20000
        while (android.os.SystemClock.uptimeMillis() < end) {
            var ready = false
            if (onMain) instrumentation.runOnMainSync { ready = predicate() } else ready = predicate()
            if (ready) return
            Thread.sleep(100)
        }
        fail("Timed out: $label; tasks=${WorkspaceState.tasks.map { "${it.label}:${it.placement}:${it.androidTaskId}" }}")
    }
    private fun field(activity: android.app.Activity, name: String): View =
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity) as View
}
