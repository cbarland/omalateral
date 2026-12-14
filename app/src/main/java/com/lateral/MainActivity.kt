package com.lateral

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import com.lateral.privileged.PairingNotifier
import com.lateral.privileged.PrivilegedService
import com.lateral.beast.BeastActivity
import com.lateral.beast.BeastDisplayModeController
import com.lateral.beast.BeastWorkspaceController
import com.lateral.beast.LauncherSearchSession
import com.lateral.beast.DesktopTextInputSession
import com.lateral.beast.HostedTextInputSession
import com.lateral.beast.WorkspaceState
import com.lateral.beast.AndroidTaskSynchronizer
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import dev.patrickgold.florisboard.embedded.EmbeddedFlorisKeyboardView
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), DisplayManager.DisplayListener {
    companion object {
        val ACTION_BEAST_LAUNCHER_SEARCH = BuildConfig.APPLICATION_ID + ".action.BEAST_LAUNCHER_SEARCH"
        val ACTION_PHONE_FOCUS_REPAIR = BuildConfig.APPLICATION_ID + ".action.PHONE_FOCUS_REPAIR"
        val ACTION_INPUT_SETTINGS = BuildConfig.APPLICATION_ID + ".action.INPUT_SETTINGS"
        val ACTION_DISPLAY_SETTINGS = BuildConfig.APPLICATION_ID + ".action.DISPLAY_SETTINGS"
        private const val WORKSPACE_GUARD_INTERVAL_MS = 350L
        private const val WORKSPACE_RELAUNCH_GUARD_MS = 1200L
        private const val PHONE_GESTURE_GUARD_DP = 24
        private const val PHONE_DISPLAY_SETTLE_MS = 220L
        private const val PHONE_DISPLAY_REPAIR_DELAY_MS = 250L
        private const val MAX_PHONE_DISPLAY_REPAIR_ATTEMPTS = 12
        private const val TASK_TRANSACTION_FOCUS_LEASE_MS = 2_800L
        private const val WIRELESS_DEBUGGING_SETTINGS_ACTION =
            "android.settings.WIRELESS_DEBUGGING_SETTINGS"
        private const val SETTINGS_SHOW_FRAGMENT_EXTRA = ":settings:show_fragment"
        private const val WIRELESS_DEBUGGING_FRAGMENT =
            "com.android.settings.development.WirelessDebuggingFragment"
        private val ACCENT get() = InputSettings.accentColor
        @Volatile private var livePhoneTaskId = -1

        /** Stable Android identity used by helper-side focus-preserving task transactions. */
        fun currentPhoneTaskId(): Int = if (PhoneView.active) BeastActivity.phoneViewTaskId else livePhoneTaskId

        /** REDMAGIC task moves are globally focus-changing; restore PhoneUI once per batch. */
        fun restorePhoneUiAfterExternalTaskBatch() {
            val taskId = currentPhoneTaskId()
            if (taskId >= 0 && PrivilegedService.state == PrivilegedService.State.READY) {
                PrivilegedService.restorePhoneTaskIfStillHome(taskId)
            }
        }

    }

    private lateinit var inputController: InputController
    private lateinit var displayManager: DisplayManager
    private lateinit var beastSearchField: PhoneProxyEditText
    private lateinit var phoneProxyContainer: LinearLayout
    private lateinit var phoneProxyClose: TextView
    private lateinit var hostedKeyboardController: HostedKeyboardSessionController
    private var keyboardTarget: HostedTextInputSession.Target? = null
    private lateinit var embeddedKeyboardView: EmbeddedFlorisKeyboardView
    private lateinit var embeddedKeyboardContainer: LinearLayout
    private lateinit var embeddedKeyboardStatus: TextView
    private lateinit var phoneRoot: LinearLayout
    private lateinit var phonePowerSavingLayout: PhonePowerSavingLayout
    private lateinit var powerSavingCommand: TextView
    private var phonePowerSavingEnabled = false
    private var phoneBlackedOut = false
    private var systemImeVisible = false
    private var brightnessBeforeBlackout = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var visibleSystemBarsBeforeBlackout = 0
    private var systemBarsBehaviorBeforeBlackout = 0
    private lateinit var connectionText: TextView
    private lateinit var currentAppText: TextView
    private lateinit var inputDebugText: TextView
    private lateinit var trackpad: TrackpadView
    private lateinit var gyroModeCommand: TextView
    private lateinit var trackpadModeCommand: TextView
    private lateinit var gyroRecenterCommand: TextView
    private lateinit var gyroTapPad: TextView
    private var gyroSelected = false
    private var gyroFinger = MotionEvent.INVALID_POINTER_ID
    private val gyroPointer by lazy {
        GyroPointer(this, { display?.rotation ?: 0 }, inputController::aimLaser, ::updatePhonePowerSaving)
    }
    private lateinit var workspaceNavigator: WorkspaceNavigatorView
    private lateinit var phoneTaskbarContainer: LinearLayout
    private val accentCommandViews = mutableListOf<TextView>()
    private lateinit var beastDisplayModeController: BeastDisplayModeController
    private var externalDisplay: Display? = null
    private var launchedBeastDisplayId: Int? = null
    private var clearedExternalDisplayId: Int? = null
    private var restoredBeastTimingDisplayId: Int? = null
    private var beastTimingRestoreInFlight = false
    private var lastWorkspaceLaunchAt = 0L
    private var phoneDisplayRepairAttempts = 0
    private var activityResumed = false
    private var phoneFocusRepairGeneration = 0L
    private var pendingPhoneFocusRepair: Runnable? = null
    private var nextPhoneFocusLeaseToken = 1L
    private val phoneFocusLeaseTokens = linkedSetOf<Long>()
    private var beastSearchFocusLease: PhoneWindowFocusLease? = null
    private var taskTransactionFocusLease: PhoneWindowFocusLease? = null
    private val releaseTaskTransactionFocus = Runnable {
        taskTransactionFocusLease?.release()
        taskTransactionFocusLease = null
    }
    private var adbBridgeDialog: android.app.AlertDialog? = null
    private var controllerSettingsDialog: android.app.AlertDialog? = null
    private var lastPromptedBridgeState: PrivilegedService.State? = null
    private val beastSearchListener: () -> Unit = {
        runOnUiThread {
            if (::beastSearchField.isInitialized) syncBeastSearchField()
            updateKeyboardTarget()
        }
    }
    private val launcherBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeDesktopKeyboardOrSearch()
    }
    private fun closeDesktopKeyboardOrSearch() {
        DesktopTextInputSession.close()
        LauncherSearchSession.close()
    }
    private val desktopTextListener: () -> Unit = {
        runOnUiThread {
            if (::beastSearchField.isInitialized) {
                syncBeastSearchField()
                updateKeyboardTarget()
                if (DesktopTextInputSession.active) {
                    desktopInputProxy.requestFocus()
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(desktopInputProxy)
                    // A dialog on the external display owns global focus. Front the
                    // phone's existing task before asking its IME to serve this editor.
                    startActivity(Intent(this, MainActivity::class.java).apply {
                        action = ACTION_BEAST_LAUNCHER_SEARCH
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }, ActivityOptions.makeBasic().apply {
                        launchDisplayId = Display.DEFAULT_DISPLAY
                    }.toBundle())
                    showBeastLauncherSearchOnPhone()
                }
            }
        }
    }
    private var launcherDismissKey: Int? = null
    private lateinit var desktopInputProxy: DesktopInputProxyView
    private val hostedTextInputListener: () -> Unit = {
        runOnUiThread { updateKeyboardTarget() }
    }

    private fun updateKeyboardTarget() {
        if (!::hostedKeyboardController.isInitialized || !activityResumed) return
        val hosted = HostedTextInputSession.target
        // The launcher query is a real PhoneUI editor. Let Android use the user's
        // selected keyboard; only external app editors need the hosted IME lease.
        val next = hosted?.takeUnless { PhoneView.active && PhoneView.externalKeyboardPresent }
        if (next == keyboardTarget) return
        keyboardTarget = next
        if (next != null) {
            if (hosted != null) releaseTaskTransactionWindowFocus()
            hostedKeyboardController.begin(next)
        } else hostedKeyboardController.end("editor no longer active")
    }
    private val workspaceGuard = object : Runnable {
        override fun run() {
            if (!activityResumed || isFinishing || isDestroyed) return
            updateExternalDisplay()
            if (externalDisplay != null && !BeastActivity.isWorkspaceVisible() &&
                SystemClock.uptimeMillis() - lastWorkspaceLaunchAt >= WORKSPACE_RELAUNCH_GUARD_MS
            ) {
                ensureExternalWorkspace(preservePhoneUi = false)
            }
            window.decorView.postDelayed(this, WORKSPACE_GUARD_INTERVAL_MS)
        }
    }
    private val phoneDisplayRepair = Runnable { keepPhoneUiOnDefaultDisplay() }
    private val beastSearchFocus = Runnable { focusBeastSearchField() }
    private val sensitivityListener: (Float) -> Unit = { value -> inputController.sensitivity = value }
    private val appearanceListener: () -> Unit = {
        runOnUiThread {
            accentCommandViews.forEach { command ->
                command.setTextColor(InputSettings.accentColor)
                command.background = outlinedBackground(InputSettings.accentOutlineColor())
            }
            applyPhoneThemeColors()
            if (::embeddedKeyboardView.isInitialized) {
                embeddedKeyboardView.keyboardTheme = lateralKeyboardTheme()
            }
            if (::workspaceNavigator.isInitialized) workspaceNavigator.invalidate()
            if (::phoneTaskbarContainer.isInitialized) {
                phoneTaskbarContainer.visibility = if (InputSettings.showPhoneTaskbar) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            }
        }
    }
    private var recoveredKeyboardHelperGeneration = -1L
    private val privilegedStateListener: () -> Unit = {
        runOnUiThread {
            updateInputHint()
            if (PrivilegedService.state == PrivilegedService.State.READY) {
                if (::hostedKeyboardController.isInitialized && recoveredKeyboardHelperGeneration != PrivilegedService.helperGeneration) {
                    recoveredKeyboardHelperGeneration = PrivilegedService.helperGeneration
                    hostedKeyboardController.recoverStaleSession {
                        keyboardTarget = null
                        updateKeyboardTarget()
                    }
                }
                BeastWorkspaceController.cleanupHistoricalTasks(this)
            } else if (::hostedKeyboardController.isInitialized) {
                HostedTextInputSession.close()
                keyboardTarget = null
                hostedKeyboardController.onHelperUnavailable()
            }
            privilegePanelStatus?.text = privilegeStatusSummary()
            privilegePanelAction?.text = privilegePanelActionLabel()
            syncPairingNotification()
            updatePhonePowerSaving()
            maybeShowAdbBridgeDialog()
        }
    }
    private val workspaceStateListener: () -> Unit = {
        runOnUiThread {
            HostedTextInputSession.target?.let { target ->
                val task = WorkspaceState.tasks.firstOrNull { it.id == target.taskId }
                if (task == null || task.minimized) HostedTextInputSession.close(target.displayId)
            }
            updatePhoneDisplayLabel()
            if (::workspaceNavigator.isInitialized) {
                workspaceNavigator.submitWorkspace(
                    WorkspaceState.tasks,
                    WorkspaceState.focusedTaskId,
                )
            }
        }
    }
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                beginPairingSetup()
            } else {
                Toast.makeText(
                    this,
                    "Notification permission is required for shade-based code entry.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    private var accessoryController: com.lateral.usb.AccessoryController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, launcherBackCallback)
        accessoryController = com.lateral.usb.AccessoryController(this).also { it.start(intent) }
        livePhoneTaskId = taskId
        BeastWorkspaceController.cleanupLegacyTasks(this)
        // LATERAL is the active phone-side controller while Beast is running. Keep the
        // phone display awake for the duration of this visible activity.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        InputSettings.load(this)
        syncPhoneHostedAppConfiguration()
        beastDisplayModeController = BeastDisplayModeController(applicationContext)

        inputController = InputController { status ->
            runOnUiThread {
                if (::inputDebugText.isInitialized) {
                    updateInputHint(if (status.startsWith("Pair")) status else null)
                }
            }
        }
        inputController.sensitivity = InputSettings.cursorSensitivity
        InputSettings.addSensitivityListener(sensitivityListener)
        InputSettings.addAppearanceListener(appearanceListener)

        PrivilegedService.mouseDeltaHandler = inputController::handleMouseDelta
        PrivilegedService.mouseButtonHandler = inputController::handleMouseButton
        PrivilegedService.addListener(privilegedStateListener)
        WorkspaceState.addListener(workspaceStateListener)
        PrivilegedService.setHotkeyMonitoringEnabled(!PhoneView.active)
        PrivilegedService.ensureRunning()

        displayManager = getSystemService(DisplayManager::class.java)

        buildUi()
        hostedKeyboardController = HostedKeyboardSessionController(
            context = this,
            onStateChanged = ::onHostedKeyboardStateChanged,
        )
        applyPhoneWindowFocusMode()
        LauncherSearchSession.addListener(beastSearchListener)
        DesktopTextInputSession.addListener(desktopTextListener)
        HostedTextInputSession.addListener(hostedTextInputListener)
        hostedKeyboardController.recoverStaleSession {
            updateKeyboardTarget()
        }
        syncBeastSearchField()
        updateExternalDisplay()
        // A Beast that was already plugged in before the PhoneUI launched will not
        // generate onDisplayAdded(), so explicitly enter its selector here as well.
        if (externalDisplay != null && intent?.action !in listOf(ACTION_BEAST_LAUNCHER_SEARCH, ACTION_INPUT_SETTINGS,
                ACTION_DISPLAY_SETTINGS, com.lateral.beast.ExternalDesktopConsent.ACTION)) {
            ensureExternalWorkspace(
                workspaceAction = BeastActivity.ACTION_ENSURE_WORKSPACE,
            )
        }
        if (PrivilegedService.state == PrivilegedService.State.READY) {
            BeastWorkspaceController.cleanupHistoricalTasks(this)
        }
        window.decorView.post(workspaceGuard)
        window.decorView.post(::syncPhoneHostedAppConfiguration)
        if (intent?.action == ACTION_BEAST_LAUNCHER_SEARCH) {
            window.decorView.post(::showBeastLauncherSearchOnPhone)
        }
        if (intent?.action == ACTION_INPUT_SETTINGS) window.decorView.post(::showInputSettings)
        if (intent?.action == ACTION_DISPLAY_SETTINGS) window.decorView.post(::showExternalDisplaySettings)
        if (intent?.action == com.lateral.beast.ExternalDesktopConsent.ACTION) {
            window.decorView.post { com.lateral.beast.ExternalDesktopConsent.show(this) }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        com.lateral.beast.ExternalDesktopConsent.finish(this, requestCode, resultCode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (accessoryController?.handleIntent(intent) == true) return
        window.decorView.post {
            if (intent.action == com.lateral.beast.ExternalDesktopConsent.ACTION) {
                com.lateral.beast.ExternalDesktopConsent.show(this)
            } else if (intent.action == ACTION_PHONE_FOCUS_REPAIR) {
                // Re-fronting PhoneUI is the end of a Beast task transaction. Do not
                // ensure Beast again here or the two displays can steal focus in a loop.
                leasePhoneWindowFocusForTaskTransaction()
            } else if (intent.action == ACTION_BEAST_LAUNCHER_SEARCH) {
                // Beast already owns the open launcher. Re-ensuring it here creates a
                // second cross-display focus transition and can hide either UI.
                showBeastLauncherSearchOnPhone()
            } else if (intent.action == ACTION_INPUT_SETTINGS) {
                showInputSettings()
            } else if (intent.action == ACTION_DISPLAY_SETTINGS) {
                showExternalDisplaySettings()
            } else {
                updateExternalDisplay()
                externalDisplay?.let { display ->
                    BeastWorkspaceController.ensure(this, display)
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (com.lateral.beast.OmarchyShortcuts.dispatch(event)) return true
        val dismissal = event.keyCode == KeyEvent.KEYCODE_ESCAPE || event.keyCode == KeyEvent.KEYCODE_BACK
        if (dismissal && (LauncherSearchSession.active || DesktopTextInputSession.active || launcherDismissKey == event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN) launcherDismissKey = event.keyCode
            if (event.action == KeyEvent.ACTION_UP) {
                launcherDismissKey = null
                closeDesktopKeyboardOrSearch()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        phonePowerSavingEnabled = false
        updatePhonePowerSaving()
        if (::phonePowerSavingLayout.isInitialized) phonePowerSavingLayout.cancelActiveGesture()
        if (::trackpad.isInitialized) trackpad.cancelActiveGesture()
        if (::inputController.isInitialized) inputController.cancelActiveButtons()
        if (::hostedKeyboardController.isInitialized) hostedKeyboardController.destroy()
        resetPhoneWindowFocusLeases()
        LauncherSearchSession.removeListener(beastSearchListener)
        DesktopTextInputSession.removeListener(desktopTextListener)
        HostedTextInputSession.removeListener(hostedTextInputListener)
        if (::connectionText.isInitialized) window.decorView.removeCallbacks(workspaceGuard)
        if (::connectionText.isInitialized) {
            window.decorView.removeCallbacks(phoneDisplayRepair)
            window.decorView.removeCallbacks(beastSearchFocus)
        }
        cancelPhoneFocusRepair()
        privilegeBackendDialog?.dismiss()
        PrivilegedService.removeListener(privilegedStateListener)
        InputSettings.removeSensitivityListener(sensitivityListener)
        InputSettings.removeAppearanceListener(appearanceListener)
        WorkspaceState.removeListener(workspaceStateListener)
        PrivilegedService.mouseDeltaHandler = null
        PrivilegedService.mouseButtonHandler = null
        accessoryController?.close()
        accessoryController = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        PhoneView.onPhoneUiFocused(this)
        window.decorView.removeCallbacks(phoneDisplayRepair)
        livePhoneTaskId = taskId
        applyPhoneWindowFocusMode()
        if (::beastSearchField.isInitialized) syncBeastSearchField()
        updateKeyboardTarget()
        syncPhoneHostedAppConfiguration()
        displayManager.registerDisplayListener(this, null)
        updateExternalDisplay()
        window.decorView.post(::syncPhoneHostedAppConfiguration)
        window.decorView.post(phoneDisplayRepair)
        window.decorView.post(workspaceGuard)
        window.decorView.post(::maybeShowAdbBridgeDialog)
        AndroidTaskSynchronizer.requestImmediate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::beastSearchField.isInitialized &&
            (LauncherSearchSession.active || DesktopTextInputSession.active)) {
            // Cross-display focus changes can finish after the initial showSoftInput call.
            window.decorView.removeCallbacks(beastSearchFocus)
            window.decorView.post(beastSearchFocus)
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        PrivilegedService.allowPhoneFocusRecovery(currentPhoneTaskId())
    }

    override fun onPause() {
        activityResumed = false
        updatePhonePowerSaving()
        if (::phonePowerSavingLayout.isInitialized) phonePowerSavingLayout.cancelActiveGesture()
        if (::connectionText.isInitialized) {
            window.decorView.removeCallbacks(workspaceGuard)
            window.decorView.removeCallbacks(phoneDisplayRepair)
            window.decorView.removeCallbacks(beastSearchFocus)
        }
        cancelPhoneFocusRepair()
        if (::trackpad.isInitialized) trackpad.cancelActiveGesture()
        if (::inputController.isInitialized) inputController.cancelActiveButtons()
        if (controllerSettingsDialog?.isShowing == true) {
            // Re-fronting our phone task may pause/resume it during the modal launch.
            // Keep the modal lease until dismissal; it does not front a background task.
            releaseTaskTransactionWindowFocus()
        } else resetPhoneWindowFocusLeases()
        if (::hostedKeyboardController.isInitialized) {
            keyboardTarget = null
            if (HostedTextInputSession.target != null) {
                HostedTextInputSession.close()
            } else {
                hostedKeyboardController.end("PhoneUI paused")
            }
        }
        displayManager.unregisterDisplayListener(this)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (gyroSelected) {
            endGyroContact(restoreAim = false)
            gyroPointer.invalidateCenter()
            WorkspaceCursor.hide()
            updatePhonePowerSaving()
        }
        syncPhoneHostedAppConfiguration()
    }

    private fun syncPhoneHostedAppConfiguration() {
        val configuration = resources.configuration
        InputSettings.updatePhoneAppConfiguration(
            configuration.densityDpi,
            configuration.fontScale,
            window.decorView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels,
        )
    }

    // ---------------------------------------------------------
    // DISPLAY HANDLING
    // ---------------------------------------------------------

    private fun updateExternalDisplay() {

        if (!::connectionText.isInitialized || !::trackpad.isInitialized) return

        // LATERAL's task surfaces and screenshot helpers are virtual displays too.
        // Never pick one of those as the external target just because it appears before
        // the physical display in DisplayManager's enumeration.
        val previousDisplayId = externalDisplay?.displayId
        externalDisplay = BeastActivity.findExternalDisplay(this)
        if (previousDisplayId != externalDisplay?.displayId) {
            gyroSelected = false
            // Release both surfaces before InputController swaps its target display.
            trackpad.cancelActiveGesture()
            phonePowerSavingLayout.cancelActiveGesture()
            HostedTextInputSession.close()
        }

        val display = externalDisplay
        // A disconnected or disabled workspace must leave a usable phone.
        if (display == null || !DesktopShellSettings.autoStart(this)) phonePowerSavingEnabled = false
        updatePhonePowerSaving()

        if (!DesktopShellSettings.autoStart(this)) {
            updatePhoneDisplayLabel()
            trackpad.cancelActiveGesture()
            trackpad.isEnabled = false
            inputController.setDisplay(null)
            return
        }

        if (display == null) {
            updatePhoneDisplayLabel()
            trackpad.isEnabled = false
            inputController.setDisplay(null)
            launchedBeastDisplayId = null
            clearedExternalDisplayId = null
            restoredBeastTimingDisplayId = null
            beastTimingRestoreInFlight = false
        } else {
            inputController.setDisplay(display)

            val mode = display.mode
            val hardwareUltrawide = mode.physicalWidth >= 3000
            // The glasses' hardware switch can change modes without passing through
            // our settings UI. Treat the observed timing as authoritative so the
            // persisted toggle and the next settings panel always reflect reality.
            if (InputSettings.ultrawideEnabled != hardwareUltrawide) {
                InputSettings.setUltrawideEnabled(applicationContext, hardwareUltrawide)
            }

            // Some firmware carries a forced 1919x1200 viewport into Ultrawide.
            // Clear it once per connection; native pixel geometry then controls sizing.
            if (clearedExternalDisplayId != display.displayId) {
                clearedExternalDisplayId = display.displayId
                PrivilegedService.clearDisplayOverrideSize(display.displayId)
            }

            updatePhoneDisplayLabel()

            trackpad.isEnabled = true
            restorePreferredBeastTiming(display)
        }
    }

    private fun restorePreferredBeastTiming(display: Display) {
        if (!BuildConfig.VITURE_SDK_ENABLED ||
            !beastDisplayModeController.isBeastConnected() ||
            restoredBeastTimingDisplayId == display.displayId || beastTimingRestoreInFlight
        ) return
        val timing = InputSettings.preferredBeastTiming ?: return
        val mode = display.mode
        if (mode.physicalWidth == timing.width && mode.physicalHeight == timing.height &&
            mode.refreshRate.roundToInt() == timing.refreshRate
        ) {
            restoredBeastTimingDisplayId = display.displayId
            return
        }

        beastTimingRestoreInFlight = true
        WorkspaceState.beginDisplayModeSwitch(timing.isUltrawide)
        beastDisplayModeController.setNativeTiming(
            timing.width,
            timing.height,
            timing.refreshRate,
        ) { result ->
            beastTimingRestoreInFlight = false
            result.onSuccess {
                restoredBeastTimingDisplayId = display.displayId
                InputSettings.setPreferredBeastTiming(applicationContext, timing)
            }.onFailure {
                WorkspaceState.cancelDisplayModeSwitch()
            }
        }
    }

    override fun onDisplayAdded(displayId: Int) {
        updateExternalDisplay()

        if (externalDisplay?.displayId == displayId) {
            ensureExternalWorkspace()
        }
    }

    override fun onDisplayRemoved(displayId: Int) {
        updateExternalDisplay()
    }

    override fun onDisplayChanged(displayId: Int) {
        if (externalDisplay?.displayId == displayId) HostedTextInputSession.close()
        updateExternalDisplay()
        // Some USB-C docks keep a Beast display object around while it is OFF, then
        // simply change its state to ON on the next plug-in. Treat that as a connect.
        if (externalDisplay?.displayId == displayId && launchedBeastDisplayId != displayId) {
            ensureExternalWorkspace()
        }
    }

    // ---------------------------------------------------------
    // UI
    // ---------------------------------------------------------

    private fun buildUi() {
        accentCommandViews.clear()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(InputSettings.theme.background)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        phoneRoot = root

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->

            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars()
            )

            val ime = insets.getInsets(
                WindowInsetsCompat.Type.ime()
            )

            view.setPadding(
                dp(16) + systemBars.left,
                dp(12) + systemBars.top,
                dp(16) + systemBars.right,
                dp(12) + maxOf(systemBars.bottom, ime.bottom) + dp(PHONE_GESTURE_GUARD_DP)
            )

            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (systemImeVisible != imeVisible) {
                systemImeVisible = imeVisible
                updatePhonePowerSaving()
            }
            insets
        }

        connectionText = TextView(this).apply {
            text = "No display connected"
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            typeface = Typeface.MONOSPACE
            setTextColor(InputSettings.theme.foreground)
            setPadding(dp(8), 0, 0, 0)
            setOnClickListener { showControllerSettings() }
        }

        // Holds operational feedback from launcher and display actions without competing
        // with the intentionally quiet controller surface.
        currentAppText = TextView(this).apply { visibility = View.GONE }

        trackpad = TrackpadView(this).apply {
            onMouseEvent = { event ->
                inputController.handleEvent(event)
            }
        }

        val status = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        status.addView(phoneLabel(), LinearLayout.LayoutParams(0, dp(38), 1f))
        status.addView(connectionText, LinearLayout.LayoutParams(0, dp(38), 1f))
        powerSavingCommand = addCommand(status, "Dim") {
            if (externalDisplay == null || PhoneView.active || !DesktopShellSettings.autoStart(this)) {
                Toast.makeText(this, "Start an external workspace to use the black touchpad", Toast.LENGTH_SHORT).show()
            } else {
                gyroSelected = false
                phonePowerSavingEnabled = !phonePowerSavingEnabled
                if (phonePowerSavingEnabled) {
                    Toast.makeText(this, "Black touchpad: touch with three fingers to exit. Typing lights the screen.", Toast.LENGTH_LONG).show()
                }
                updatePhonePowerSaving()
            }
        }.apply {
            contentDescription = "Toggle phone power-saving touchpad"
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(42)).apply { marginStart = dp(6) }
        }

        workspaceNavigator = WorkspaceNavigatorView(this).apply {
            onTaskSelected = { taskId -> WorkspaceState.focusForKeyboard(taskId) }
            submitWorkspace(
                WorkspaceState.tasks, WorkspaceState.focusedTaskId,
            )
        }

        phoneTaskbarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (InputSettings.showPhoneTaskbar) View.VISIBLE else View.GONE
            addView(
                workspaceNavigator,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)),
            )
        }

        inputDebugText = TextView(this).apply {
            text = ""
            visibility = View.GONE
            setTextColor(InputSettings.theme.foreground)
            setOnClickListener { showControllerSettings() }
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        // Open the same Omalauncher panes shown on the external workspace.
        addCommand(controls, "Apps") { ensureExternalWorkspace(workspaceAction = BeastActivity.ACTION_SHOW_APPS) }
        addCommand(controls, "Widgets") { ensureExternalWorkspace(workspaceAction = BeastActivity.ACTION_SHOW_WIDGETS) }
        addCommand(controls, "Display") { showExternalDisplaySettings() }
        addCommand(controls, "Settings") { showInputSettings() }

        beastSearchField = PhoneProxyEditText(this).apply {
            hint = "Search apps on display"
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            textSize = 15f
            setTextColor(InputSettings.theme.brightForeground)
            setHintTextColor(InputSettings.theme.muted)
            visibility = View.GONE
            addTextChangedListener(SimpleTextWatcher {
                if (!DesktopTextInputSession.active) LauncherSearchSession.updateQuery(it)
            })
            setOnEditorActionListener { _, _, event ->
                val enter = event == null ||
                    (event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (enter) LauncherSearchSession.submit()
                enter
            }
        }
        phoneProxyClose = TextView(this).apply {
            text = "done"
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setTextColor(ACCENT)
            background = outlinedBackground(InputSettings.accentOutlineColor())
            visibility = View.GONE
            setOnClickListener { closeDesktopKeyboardOrSearch() }
        }
        desktopInputProxy = DesktopInputProxyView(this).apply { visibility = View.GONE }
        phoneProxyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(beastSearchField, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(desktopInputProxy, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(phoneProxyClose, LinearLayout.LayoutParams(dp(72), dp(48)).apply {
                marginStart = dp(6)
            })
        }
        embeddedKeyboardStatus = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(InputSettings.theme.darkForeground)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val embeddedKeyboardClose = TextView(this).apply {
            text = "close"
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setTextColor(ACCENT)
            background = outlinedBackground(InputSettings.accentOutlineColor())
            setOnClickListener { HostedTextInputSession.close() }
        }
        val embeddedKeyboardHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(embeddedKeyboardStatus, LinearLayout.LayoutParams(0, dp(38), 1f))
            addView(embeddedKeyboardClose, LinearLayout.LayoutParams(dp(72), dp(36)))
        }
        embeddedKeyboardView = EmbeddedFlorisKeyboardView(this).apply {
            keyboardTheme = lateralKeyboardTheme()
            visibility = View.GONE
        }
        embeddedKeyboardContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(embeddedKeyboardHeader)
            addView(
                embeddedKeyboardView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        root.addView(status)
        root.addView(rule())
        // Per-app actions stay within easy reach at the top of PhoneUI.
        root.addView(controls)
        root.addView(rule())
        // The optional task tabs live directly above the touchpad.
        root.addView(phoneTaskbarContainer)

        root.addView(
            trackpad,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        root.addView(inputDebugText)
        root.addView(currentAppText)
        root.addView(
            embeddedKeyboardContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        // Keep the phone-owned search field at the bottom of the resized PhoneUI, directly
        // above the IME when it is visible, without covering the touchpad or task navigator.
        root.addView(phoneProxyContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(48),
        ))

        phonePowerSavingLayout = PhonePowerSavingLayout(
            this, root, inputController::handleEvent,
            onExit = {
                phonePowerSavingEnabled = false
                updatePhonePowerSaving()
            },
        )
        setContentView(phonePowerSavingLayout)
        // The keyboard remains GONE until an exact hosted editor is verified, but keeping
        // its Compose tree prepared avoids a visible cold-composition pause on first use.
        root.post { embeddedKeyboardView.precompose() }
    }

    private fun updateInputHint(message: String? = null) {
        if (!::inputDebugText.isInitialized) return
        val disconnected = externalDisplay != null && DesktopShellSettings.autoStart(this) && !PrivilegedService.isBridgeReady()
        val hint = message ?: if (disconnected) "Input disconnected · Tap to connect" else null
        inputDebugText.text = hint.orEmpty()
        inputDebugText.visibility = if (hint == null) View.GONE else View.VISIBLE
    }

    private fun onHostedKeyboardStateChanged(
        state: HostedKeyboardSessionController.State,
        detail: String?,
    ) {
        if (!::embeddedKeyboardContainer.isInitialized) return
        val visible = state != HostedKeyboardSessionController.State.IDLE
        embeddedKeyboardContainer.visibility = if (visible) View.VISIBLE else View.GONE
        embeddedKeyboardView.visibility = if (
            state == HostedKeyboardSessionController.State.ACTIVE
        ) View.VISIBLE else View.GONE
        embeddedKeyboardStatus.text = when (state) {
            HostedKeyboardSessionController.State.IDLE -> ""
            HostedKeyboardSessionController.State.ACTIVATING -> detail ?: "Connecting keyboard…"
            HostedKeyboardSessionController.State.ACTIVE ->
                "typing in ${keyboardTarget?.label.orEmpty()}"
            HostedKeyboardSessionController.State.RESTORING -> "Closing keyboard…"
            HostedKeyboardSessionController.State.UNAVAILABLE ->
                detail ?: "Keyboard unavailable"
        }
        updatePhonePowerSaving()
    }

    /** App-local dimming only: KEEP_SCREEN_ON and external display state stay unchanged. */
    private fun updatePhonePowerSaving() {
        if (!::phonePowerSavingLayout.isInitialized) return
        updateInputHint()
        powerSavingCommand.text = if (phonePowerSavingEnabled) "Wake" else "Dim"
        val typing = systemImeVisible || LauncherSearchSession.active || DesktopTextInputSession.active ||
            (::embeddedKeyboardContainer.isInitialized && embeddedKeyboardContainer.visibility == View.VISIBLE)
        val blackout = phonePowerSavingEnabled && activityResumed && externalDisplay != null &&
            DesktopShellSettings.autoStart(this) && !PhoneView.active && !typing && phoneFocusLeaseTokens.isEmpty()
        syncGyroControls(typing)
        if (phoneBlackedOut == blackout) return
        trackpad.cancelActiveGesture()
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (blackout) {
            brightnessBeforeBlackout = window.attributes.screenBrightness
            val insets = ViewCompat.getRootWindowInsets(window.decorView)
            visibleSystemBarsBeforeBlackout = 0
            if (insets?.isVisible(WindowInsetsCompat.Type.statusBars()) != false) {
                visibleSystemBarsBeforeBlackout = visibleSystemBarsBeforeBlackout or WindowInsetsCompat.Type.statusBars()
            }
            if (insets?.isVisible(WindowInsetsCompat.Type.navigationBars()) != false) {
                visibleSystemBarsBeforeBlackout = visibleSystemBarsBeforeBlackout or WindowInsetsCompat.Type.navigationBars()
            }
            systemBarsBehaviorBeforeBlackout = bars.systemBarsBehavior
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.systemBarsBehavior = systemBarsBehaviorBeforeBlackout
            if (visibleSystemBarsBeforeBlackout != 0) bars.show(visibleSystemBarsBeforeBlackout)
        }
        phoneBlackedOut = blackout
        phonePowerSavingLayout.setBlackedOut(blackout)
        window.attributes = window.attributes.apply {
            // Per-window brightness preserves the system setting and touch digitizer.
            // OLED benefits from black pixels; LCD savings come from the backlight.
            screenBrightness = if (blackout) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF else brightnessBeforeBlackout
        }
    }

    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal fun attachGyroControlsForTest() {
        check(BuildConfig.DEBUG && !::gyroTapPad.isInitialized)
        val gyroActions = LinearLayout(this).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        trackpadModeCommand = addCommand(gyroActions, "Trackpad") { selectGyroMode(false) }.apply {
            contentDescription = "Use trackpad"
            layoutParams.height = dp(48)
        }
        gyroModeCommand = addCommand(gyroActions, "Laser pointer") { selectGyroMode(true) }.apply {
            contentDescription = "Use laser pointer"
            layoutParams.height = dp(48)
        }
        gyroRecenterCommand = addCommand(gyroActions, "Recenter") {
            endGyroContact(restoreAim = false)
            WorkspaceCursor.hide()
            gyroPointer.recenter()
            updatePhonePowerSaving()
        }.apply {
            contentDescription = "Recenter laser pointer"
            layoutParams.height = dp(48)
        }
        gyroTapPad = TextView(this).apply {
            text = "LASER POINTER\nAim the top of the phone, then tap here."
            gravity = Gravity.CENTER
            setTextColor(InputSettings.theme.brightForeground)
            setBackgroundColor(InputSettings.theme.darkBackground)
            contentDescription = "Tap to touch at the laser pointer"
            isFocusable = true
            setOnClickListener { if (gyroPointer.active) inputController.tapLaser() }
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (gyroPointer.active && inputController.startLaserTouch(event.x, event.y, view.width)) {
                            gyroFinger = event.getPointerId(0)
                        }
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                        val index = event.findPointerIndex(gyroFinger)
                        if (index >= 0) inputController.updateLaserTouch(event.getX(index), event.getY(index), event.actionMasked)
                        if (event.actionMasked == MotionEvent.ACTION_UP) gyroFinger = MotionEvent.INVALID_POINTER_ID
                    }
                    // This checkpoint uses a native one-finger stream; do not turn a
                    // second finger into another click or retarget an existing touch.
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> endGyroContact()
                }
                true
            }
            visibility = View.GONE
        }
        val insertAt = phoneRoot.indexOfChild(trackpad) + 1
        phoneRoot.addView(gyroTapPad, insertAt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        phoneRoot.addView(gyroActions, insertAt + 1)
        gyroRecenterCommand.visibility = View.GONE
    }

    private fun syncGyroControls(typing: Boolean) {
        if (!::gyroTapPad.isInitialized) return
        val enabled = gyroSelected && activityResumed && externalDisplay != null &&
            DesktopShellSettings.autoStart(this) && !PhoneView.active && !typing && !phonePowerSavingEnabled
        val previous = gyroPointer.active
        val active = gyroPointer.setActive(enabled)
        if (active != previous) {
            if (!active) endGyroContact(restoreAim = false)
            WorkspaceCursor.setLaser(active)
        }
        if (gyroSelected && enabled && !active) gyroSelected = false
        trackpadModeCommand.isSelected = !gyroSelected
        gyroModeCommand.isSelected = gyroSelected
        styleInputModes()
        gyroRecenterCommand.visibility = if (gyroSelected) View.VISIBLE else View.INVISIBLE
        gyroRecenterCommand.isEnabled = active
        gyroTapPad.visibility = if (gyroSelected) View.VISIBLE else View.GONE
        val bridgeReady = PrivilegedService.isBridgeReady()
        gyroTapPad.isEnabled = active && gyroPointer.ready && bridgeReady
        gyroTapPad.text = when {
            !active -> "LASER PAUSED\nFinish typing or return to PhoneUI."
            !bridgeReady -> "LASER POINTER\nOpen the display status to connect input."
            gyroPointer.needsCenter -> "LASER POINTER\nAim at the center and tap Recenter."
            !gyroPointer.ready -> "LASER POINTER\nAim the top edge toward the display."
            else -> "LASER POINTER\nAim the top edge, then tap or drag here."
        }
        trackpad.visibility = if (gyroSelected) View.GONE else View.VISIBLE
    }

    private fun selectGyroMode(enable: Boolean) {
        if (enable == gyroSelected) return
        if (enable && !gyroPointer.available) {
            Toast.makeText(this, "No rotation sensor available", Toast.LENGTH_SHORT).show()
            return
        }
        if (enable && (externalDisplay == null || !DesktopShellSettings.autoStart(this) || PhoneView.active)) {
            Toast.makeText(this, "Connect an external desktop to use the laser pointer", Toast.LENGTH_SHORT).show()
            return
        }
        trackpad.cancelActiveGesture()
        inputController.cancelActiveButtons()
        gyroSelected = enable
        if (enable) phonePowerSavingEnabled = false
        updatePhonePowerSaving()
        if (gyroSelected) {
            gyroPointer.recenter()
            updatePhonePowerSaving()
        }
    }

    private fun styleInputModes() {
        if (!::trackpadModeCommand.isInitialized) return
        trackpadModeCommand.text = if (trackpadModeCommand.isSelected) "✓ Trackpad" else "Trackpad"
        gyroModeCommand.text = if (gyroModeCommand.isSelected) "✓ Laser pointer" else "Laser pointer"
        for (control in listOf(trackpadModeCommand, gyroModeCommand)) {
            val color = if (control.isSelected) InputSettings.accentColor else InputSettings.theme.foreground
            control.setTextColor(color)
            control.background = outlinedBackground(if (control.isSelected) InputSettings.accentOutlineColor() else InputSettings.theme.muted)
        }
    }

    private fun updatePhoneDisplayLabel() {
        if (!::connectionText.isInitialized) return
        val display = externalDisplay
        connectionText.text = when {
            display == null -> "No display connected"
            !DesktopShellSettings.autoStart(this) -> "External desktop off"
            else -> {
                val target = if (display.name.contains("VITURE", true)) "Glasses" else "External display"
                "$target\nWorkspace ${WorkspaceState.activeWorkspace}"
            }
        }
    }

    private fun endGyroContact(restoreAim: Boolean = true) {
        gyroFinger = MotionEvent.INVALID_POINTER_ID
        inputController.cancelLaserTouch(restoreAim)
    }

    private fun phoneLabel() = TextView(this).apply {
        text = "omalateral"
        textSize = 17f
        gravity = Gravity.CENTER_VERTICAL
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        letterSpacing = .08f
        setTextColor(InputSettings.theme.brightForeground)
    }

    private fun applyPhoneThemeColors() {
        if (!::phoneRoot.isInitialized) return
        val palette = InputSettings.theme
        phoneRoot.setBackgroundColor(palette.background)
        phoneRoot.post(::styleInputModes)
        if (::gyroTapPad.isInitialized) {
            gyroTapPad.setTextColor(palette.brightForeground)
            gyroTapPad.setBackgroundColor(palette.darkBackground)
        }
        if (::connectionText.isInitialized) connectionText.setTextColor(palette.foreground)
        if (::inputDebugText.isInitialized) inputDebugText.setTextColor(palette.foreground)
        if (::embeddedKeyboardStatus.isInitialized) embeddedKeyboardStatus.setTextColor(palette.darkForeground)
        if (::beastSearchField.isInitialized) {
            beastSearchField.setTextColor(palette.brightForeground)
            beastSearchField.setHintTextColor(palette.muted)
        }
        if (::phoneProxyClose.isInitialized) {
            phoneProxyClose.setTextColor(palette.accent)
            phoneProxyClose.background = outlinedBackground(palette.selection)
        }
        if (::workspaceNavigator.isInitialized) {
            workspaceNavigator.setBackgroundColor(palette.darkBackground)
            workspaceNavigator.invalidate()
        }
        if (::trackpad.isInitialized) {
            trackpad.setBackgroundColor(palette.darkBackground)
            trackpad.invalidate()
        }
    }

    private fun rule() = View(this).apply {
        setBackgroundColor(InputSettings.theme.muted)
    }.also { it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)) }

    private fun addCommand(parent: LinearLayout, label: String, action: () -> Unit): TextView {
        val command = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(ACCENT)
            background = outlinedBackground(InputSettings.accentOutlineColor())
            isClickable = true
            setOnClickListener { action() }
        }
        accentCommandViews += command
        parent.addView(command, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        })
        return command
    }

    private fun outlinedBackground(stroke: Int) = GradientDrawable().apply {
        setColor(InputSettings.theme.darkerBackground)
        setStroke(dp(1), stroke)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun showControllerSettings() {
        if (controllerSettingsDialog?.isShowing == true) return
        HostedTextInputSession.close()
        val focusLease = acquirePhoneWindowFocus()
        val entries = arrayOf(
            "Open Android settings on phone",
            "Privileged helper",
            "Advanced window controls",
        )
        try {
            // A touch starts while the controller is unfocusable. Clearing its flag after
            // DOWN does not switch Android's globally focused display; this explicit user
            // action must front the phone task before opening a keyboard/modal window.
            startActivity(Intent(this, MainActivity::class.java).apply {
                action = ACTION_PHONE_FOCUS_REPAIR
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }, android.app.ActivityOptions.makeBasic().apply {
                launchDisplayId = Display.DEFAULT_DISPLAY
            }.toBundle())
            android.app.AlertDialog.Builder(this)
                .setTitle("LATERAL_ / config")
                .setItems(entries) { _, which ->
                    when (which) {
                        0 -> launchSettings()
                        1 -> showPrivilegeBackendPanel()
                        2 -> {
                            val windowLease = acquirePhoneWindowFocus()
                            PhoneWindowsPanel.show(this) { windowLease.release() }
                        }
                    }
                }
                .create()
                .also { dialog ->
                    controllerSettingsDialog = dialog
                    dialog.setOnDismissListener {
                        if (controllerSettingsDialog === dialog) controllerSettingsDialog = null
                        focusLease.release()
                    }
                    dialog.show()
                    dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                }
        } catch (error: RuntimeException) {
            focusLease.release()
            Toast.makeText(this, error.message ?: "Could not open config", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showInputSettings() {
        HostedTextInputSession.close()
        val focusLease = acquirePhoneWindowFocus()
        InputSettingsPanel.show(
            context = this,
            onModalVisibilityChanged = { visible -> if (!visible) focusLease.release() },
        )
    }

    private fun showExternalDisplaySettings() {
        HostedTextInputSession.close()
        val focusLease = acquirePhoneWindowFocus()
        ExternalDisplayPanel.show(
            context = this,
            displayProvider = { externalDisplay },
            requestUltrawide = { enabled, complete ->
                WorkspaceState.beginDisplayModeSwitch(enabled)
                val refreshRate = InputSettings.preferredBeastTiming?.refreshRate
                    ?: externalDisplay?.mode?.refreshRate?.roundToInt()?.takeIf { it > 0 }
                    ?: 60
                val height = if (enabled) 1200 else {
                    externalDisplay?.mode?.physicalHeight?.takeIf { it == 1080 || it == 1200 }
                        ?: 1200
                }
                val timing = InputSettings.BeastTiming(
                    if (enabled) 3840 else 1920,
                    height,
                    refreshRate,
                )
                beastDisplayModeController.setNativeTiming(
                    timing.width,
                    timing.height,
                    timing.refreshRate,
                ) { result ->
                    result.onSuccess {
                        InputSettings.setPreferredBeastTiming(applicationContext, timing)
                        // Display callbacks, not a guessed delay, complete the handoff once
                        // the newly enumerated timing reports the requested geometry.
                        updateExternalDisplay()
                    }.onFailure {
                        WorkspaceState.cancelDisplayModeSwitch()
                    }
                    complete(result.map { enabled })
                }
            },
            requestDisplayMode = { display, mode, complete ->
                WorkspaceState.beginDisplayModeSwitch(mode.physicalWidth >= 3000)
                PrivilegedService.setUserPreferredDisplayMode(
                    display.displayId,
                    mode.physicalWidth,
                    mode.physicalHeight,
                    mode.refreshRate,
                ) { applied ->
                    if (applied) {
                        if (beastDisplayModeController.isBeastConnected()) {
                            InputSettings.setPreferredBeastTiming(
                                applicationContext,
                                InputSettings.BeastTiming(
                                    mode.physicalWidth,
                                    mode.physicalHeight,
                                    mode.refreshRate.roundToInt(),
                                ),
                            )
                        }
                        updateExternalDisplay()
                        complete(Result.success(Unit))
                    } else {
                        WorkspaceState.cancelDisplayModeSwitch()
                        complete(Result.failure(IllegalStateException("Display mode was not accepted")))
                    }
                }
            },
            isBeastDisplay = {
                BuildConfig.VITURE_SDK_ENABLED && beastDisplayModeController.isBeastConnected()
            },
            requestBeastNativeTiming = { width, height, refreshRate, complete ->
                WorkspaceState.beginDisplayModeSwitch(width >= 3000)
                beastDisplayModeController.setNativeTiming(width, height, refreshRate) { result ->
                    result.onSuccess {
                        InputSettings.setPreferredBeastTiming(
                            applicationContext,
                            InputSettings.BeastTiming(width, height, refreshRate),
                        )
                        updateExternalDisplay()
                    }.onFailure {
                        WorkspaceState.cancelDisplayModeSwitch()
                    }
                    complete(result)
                }
            },
            vitureSdkEnabled = BuildConfig.VITURE_SDK_ENABLED,
            onModalVisibilityChanged = { visible -> if (!visible) focusLease.release() },
        )
    }

    private var privilegeBackendDialog: android.app.AlertDialog? = null
    private var privilegePanelStatus: TextView? = null
    private var privilegePanelAction: android.widget.Button? = null

    private fun privilegeStatusSummary(): String = when (PrivilegedService.state) {
        PrivilegedService.State.READY -> when (PrivilegedService.bridgeTransport()) {
            PrivilegedService.BridgeTransport.SHIZUKU -> "Shizuku connected."
            PrivilegedService.BridgeTransport.USB -> "USB helper connected."
            else -> "Wireless ADB connected."
        }
        PrivilegedService.State.SHIZUKU_NOT_INSTALLED -> "Install Shizuku, start it in ADB mode, then return here."
        PrivilegedService.State.SHIZUKU_NOT_RUNNING -> "Shizuku is installed but stopped. Start it on the phone."
        PrivilegedService.State.AUTHORIZATION_REQUIRED -> "Shizuku is running. Allow LATERAL to use it."
        PrivilegedService.State.AUTHORIZATION_DENIED -> "Authorization was denied. Enable LATERAL in Shizuku's authorized applications."
        PrivilegedService.State.UNSUPPORTED -> if (PrivilegedService.selectedBackend == com.lateral.privileged.PrivilegeBackendId.SHIZUKU)
            "Use Shizuku 13 or later in ADB (shell) mode. Root mode is not supported."
            else "Wireless ADB requires Android 11 or later."
        PrivilegedService.State.START_TIMEOUT -> "The helper did not connect in time. Check the selected backend, then retry."
        PrivilegedService.State.CONNECTION_LOST -> "Helper connection lost. Your workspace is retained; retry to reconnect."
        PrivilegedService.State.DISCOVERING, PrivilegedService.State.CONNECTING, PrivilegedService.State.STARTING -> "Connecting helper…"
        PrivilegedService.State.STOPPING -> "Stopping the current helper…"
        PrivilegedService.State.STOPPED -> "Helper stopped. Retry to start it."
        PrivilegedService.State.NEEDS_DEVELOPER_OPTIONS -> "Enable Developer options to use Wireless ADB."
        PrivilegedService.State.NEEDS_WIRELESS_DEBUGGING -> "Enable Wireless debugging to use Wireless ADB."
        PrivilegedService.State.NEEDS_PAIRING -> "Pair Wireless ADB using the notification while Android's pairing dialog is open."
    }

    private fun privilegePanelActionLabel(): String = when (PrivilegedService.state) {
        PrivilegedService.State.SHIZUKU_NOT_INSTALLED -> "Install Shizuku"
        PrivilegedService.State.SHIZUKU_NOT_RUNNING -> "Open Shizuku on the phone"
        PrivilegedService.State.AUTHORIZATION_REQUIRED -> "Authorize LATERAL"
        PrivilegedService.State.AUTHORIZATION_DENIED -> "Open Shizuku authorization settings"
        PrivilegedService.State.READY -> "Restart helper"
        else -> if (PrivilegedService.selectedBackend == com.lateral.privileged.PrivilegeBackendId.SHIZUKU) "Retry connection" else "Set up Wireless ADB"
    }

    private fun showPrivilegeBackendPanel() {
        if (privilegeBackendDialog?.isShowing == true) return
        HostedTextInputSession.close()
        val lease = acquirePhoneWindowFocus()
        val completed: (Result<Unit>) -> Unit = { outcome ->
            outcome.exceptionOrNull()?.let { Toast.makeText(this, it.message ?: "Helper could not stop", Toast.LENGTH_LONG).show() }
        }
        try {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
            }
            val status = TextView(this).apply { text = privilegeStatusSummary(); setPadding(0, 0, 0, dp(12)) }
            privilegePanelStatus = status
            content.addView(status)
            fun action(label: String, clicked: () -> Unit): android.widget.Button {
                val button = android.widget.Button(this).apply {
                    text = label
                    setOnClickListener { privilegeBackendDialog?.dismiss(); clicked() }
                }
                content.addView(button)
                return button
            }
            privilegePanelAction = action(privilegePanelActionLabel()) {
                when (PrivilegedService.state) {
                    PrivilegedService.State.SHIZUKU_NOT_INSTALLED -> startActivity(Intent(Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://shizuku.rikka.app/download/")))
                    PrivilegedService.State.SHIZUKU_NOT_RUNNING, PrivilegedService.State.AUTHORIZATION_DENIED ->
                        packageManager.getLaunchIntentForPackage(com.lateral.privileged.ShizukuPrivilegeBackend.MANAGER_PACKAGE)?.let(::startActivity)
                    PrivilegedService.State.AUTHORIZATION_REQUIRED -> PrivilegedService.requestShizukuAuthorization()
                    PrivilegedService.State.READY -> PrivilegedService.restartHelper(completed)
                    else -> if (PrivilegedService.selectedBackend == com.lateral.privileged.PrivilegeBackendId.SHIZUKU) {
                        PrivilegedService.retryHelper()
                    } else if (PrivilegedService.state == PrivilegedService.State.NEEDS_PAIRING) {
                        if (android.os.Build.VERSION.SDK_INT >= 33 && !PairingNotifier.canPost(this))
                            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) else beginPairingSetup()
                    } else { PrivilegedService.retryHelper(); openWirelessDebuggingSettings() }
                }
            }
            action("Shizuku (recommended)") { PrivilegedService.selectBackend(com.lateral.privileged.PrivilegeBackendId.SHIZUKU, completed) }
            action("Wireless ADB (self-contained)") { PrivilegedService.selectBackend(com.lateral.privileged.PrivilegeBackendId.WIRELESS_ADB, completed) }
            action("Stop helper") { PrivilegedService.stopHelper(completed) }
            val dialog = android.app.AlertDialog.Builder(this)
                .setTitle("Privileged helper · ${PrivilegedService.selectedBackend.name.replace('_', ' ')}")
                .setView(content).setNegativeButton("Close", null).create()
            privilegeBackendDialog = dialog
            dialog.setOnDismissListener {
                privilegeBackendDialog = null; privilegePanelStatus = null; privilegePanelAction = null; lease.release()
            }
            dialog.show()
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        } catch (error: RuntimeException) {
            lease.release()
            Toast.makeText(this, error.message ?: "Could not open helper settings", Toast.LENGTH_LONG).show()
        }
    }

    private fun beginPairingSetup() {
        if (PrivilegedService.selectedBackend != com.lateral.privileged.PrivilegeBackendId.WIRELESS_ADB) return
        if (!PairingNotifier.showPairingPrompt(this)) return
        Toast.makeText(
            this,
            "Open Wireless debugging, choose Pair device with pairing code, then reply from the notification shade.",
            Toast.LENGTH_LONG,
        ).show()
        startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    }

    /** Prompt once for each stable unavailable state while the PhoneUI is visible. */
    private fun maybeShowAdbBridgeDialog() {
        if (!activityResumed || isFinishing || isDestroyed || !::inputDebugText.isInitialized) return
        if (PrivilegedService.selectedBackend == com.lateral.privileged.PrivilegeBackendId.SHIZUKU) {
            adbBridgeDialog?.dismiss()
            val status = PrivilegedService.state
            if (status == PrivilegedService.State.READY) lastPromptedBridgeState = null
            if (status !in setOf(PrivilegedService.State.READY, PrivilegedService.State.DISCOVERING,
                    PrivilegedService.State.STARTING, PrivilegedService.State.STOPPING,
                    PrivilegedService.State.STOPPED) && lastPromptedBridgeState != status) {
                lastPromptedBridgeState = status
                showPrivilegeBackendPanel()
            }
            return
        }

        val state = PrivilegedService.state
        if (state == PrivilegedService.State.READY) {
            lastPromptedBridgeState = null
            adbBridgeDialog?.dismiss()
            return
        }
        if (state !in setOf(
                PrivilegedService.State.NEEDS_DEVELOPER_OPTIONS,
                PrivilegedService.State.NEEDS_WIRELESS_DEBUGGING,
                PrivilegedService.State.NEEDS_PAIRING,
            ) || lastPromptedBridgeState == state || adbBridgeDialog?.isShowing == true
        ) return

        lastPromptedBridgeState = state
        val focusLease = acquirePhoneWindowFocus()
        val pairingRequired = state == PrivilegedService.State.NEEDS_PAIRING
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.adb_bridge_dialog_title))
            .setMessage(
                when (state) {
                    PrivilegedService.State.NEEDS_DEVELOPER_OPTIONS ->
                        getString(R.string.adb_bridge_developer_options_message)
                    PrivilegedService.State.NEEDS_PAIRING ->
                        getString(R.string.adb_bridge_pairing_message)
                    else ->
                        getString(R.string.adb_bridge_wireless_message)
                },
            )
            .setNegativeButton(R.string.adb_bridge_dialog_later, null)
            .setPositiveButton(
                if (pairingRequired) R.string.adb_bridge_start_pairing
                else R.string.adb_bridge_open_wireless_debugging,
            ) { _, _ ->
                if (pairingRequired) {
                    if (android.os.Build.VERSION.SDK_INT >= 33 && !PairingNotifier.canPost(this)) {
                        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        beginPairingSetup()
                    }
                } else {
                    openWirelessDebuggingSettings()
                }
            }
            .create()
            .also { created ->
                adbBridgeDialog = created
                created.setOnDismissListener {
                    if (adbBridgeDialog === created) adbBridgeDialog = null
                    focusLease.release()
                }
            }
        try {
            dialog.show()
        } catch (error: RuntimeException) {
            adbBridgeDialog = null
            focusLease.release()
            Toast.makeText(this, error.message ?: "Could not open Wireless debugging", Toast.LENGTH_SHORT).show()
        }
    }

    /** Android has no stable public direct action; use it when present, then the tested fallback. */
    private fun openWirelessDebuggingSettings() {
        val direct = Intent(WIRELESS_DEBUGGING_SETTINGS_ACTION)
        if (direct.resolveActivity(packageManager) != null) {
            startActivity(direct)
            return
        }

        val developerOptions = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(SETTINGS_SHOW_FRAGMENT_EXTRA, WIRELESS_DEBUGGING_FRAGMENT)
        }
        try {
            startActivity(developerOptions)
        } catch (error: RuntimeException) {
            Toast.makeText(
                this,
                error.message ?: "Could not open Developer options",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun syncPairingNotification() {
        if (PrivilegedService.selectedBackend == com.lateral.privileged.PrivilegeBackendId.WIRELESS_ADB &&
            PrivilegedService.state == PrivilegedService.State.NEEDS_PAIRING) {
            PairingNotifier.showPairingPrompt(this)
        } else {
            PairingNotifier.cancel(this)
        }
    }

    private fun launchSettings() {

        val intent = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val options = ActivityOptions.makeBasic().apply {
            launchDisplayId = Display.DEFAULT_DISPLAY
        }

        try {
            startActivity(intent, options.toBundle())
            currentAppText.text =
                "Settings → phone"
        } catch (e: Exception) {
            Toast.makeText(
                this,
                e.message,
                Toast.LENGTH_LONG
            ).show()
        }
    }


    /** Phone-owned search field for the Beast launcher; results remain on BeastUI. */
    private fun showBeastLauncherSearchOnPhone() {
        // Give the shell move one traversal before focusing PhoneUI's in-layout field.
        keepPhoneUiOnDefaultDisplay()
        window.decorView.removeCallbacks(beastSearchFocus)
        window.decorView.postDelayed(beastSearchFocus, PHONE_DISPLAY_SETTLE_MS)
    }

    /** MainActivity is phone-only even when a cross-display singleTask launch races OEM policy. */
    private fun keepPhoneUiOnDefaultDisplay() {
        if (!activityResumed || isFinishing || isDestroyed) return
        if (display?.displayId == Display.DEFAULT_DISPLAY) {
            phoneDisplayRepairAttempts = 0
            return
        }
        if (PrivilegedService.state == PrivilegedService.State.READY) {
            PrivilegedService.restorePhoneTaskIfStillHome(taskId)
        }
        if (phoneDisplayRepairAttempts++ < MAX_PHONE_DISPLAY_REPAIR_ATTEMPTS) {
            window.decorView.postDelayed(phoneDisplayRepair, PHONE_DISPLAY_REPAIR_DELAY_MS)
        }
    }

    private fun focusBeastSearchField() {
        if (!activityResumed || isFinishing || isDestroyed || (!LauncherSearchSession.active && !DesktopTextInputSession.active)) return
        syncBeastSearchField()
        val editor = if (DesktopTextInputSession.active) desktopInputProxy else beastSearchField
        editor.requestFocus()
        editor.post {
            if (!editor.isShown || !editor.hasFocus()) return@post
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Keeps Beast's query in PhoneUI without placing a modal window over the touchpad. */
    private fun syncBeastSearchField() {
        updatePhonePowerSaving()
        if (!DesktopTextInputSession.active) {
            desktopInputProxy.stop()
            if (desktopInputProxy.hasFocus()) {
                desktopInputProxy.clearFocus()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(desktopInputProxy.windowToken, 0)
            }
        }
        desktopInputProxy.visibility = if (DesktopTextInputSession.active) View.VISIBLE else View.GONE
        launcherBackCallback.isEnabled = LauncherSearchSession.active || DesktopTextInputSession.active
        if (!LauncherSearchSession.active && !DesktopTextInputSession.active) {
            phoneProxyContainer.visibility = View.GONE
            beastSearchField.visibility = View.GONE
            phoneProxyClose.visibility = View.GONE
            if (beastSearchField.hasFocus()) {
                beastSearchField.clearFocus()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(beastSearchField.windowToken, 0)
            }
            beastSearchFocusLease?.release()
            beastSearchFocusLease = null
            return
        }
        if (beastSearchFocusLease == null) {
            beastSearchFocusLease = acquirePhoneWindowFocus()
        }
        phoneProxyContainer.visibility = View.VISIBLE
        beastSearchField.visibility = if (DesktopTextInputSession.active) View.GONE else View.VISIBLE
        phoneProxyClose.visibility = View.VISIBLE
        if (DesktopTextInputSession.active) return
        val query = LauncherSearchSession.query
        if (beastSearchField.text.toString() != query) {
            beastSearchField.setText(query)
            beastSearchField.setSelection(query.length)
        }
    }

    private fun ensureExternalWorkspace(
        preservePhoneUi: Boolean = true,
        workspaceAction: String = BeastActivity.ACTION_ENSURE_WORKSPACE,
    ) {
        if (!DesktopShellSettings.autoStart(this)) return
        val display = externalDisplay ?: run {
            Toast.makeText(this, "Connect an external display to open apps", Toast.LENGTH_SHORT).show()
            return
        }

        if (BeastWorkspaceController.ensure(this, display, workspaceAction)) {
            launchedBeastDisplayId = display.displayId
            lastWorkspaceLaunchAt = SystemClock.uptimeMillis()
            // Launching or signalling an Activity on REDMAGIC's external display can
            // transiently promote that task globally and expose Home on display 0.
            // A user-originated PhoneUI action must leave the same PhoneUI task in
            // front; watchdog recovery deliberately does not steal the phone back.
            if (preservePhoneUi) schedulePhoneFocusRepair(180L)
        } else {
            Toast.makeText(this, "Could not open Beast workspace", Toast.LENGTH_SHORT).show()
        }
    }

    private fun schedulePhoneFocusRepair(delayMs: Long) {
        cancelPhoneFocusRepair()
        val generation = phoneFocusRepairGeneration
        val repair = Runnable {
            if (generation != phoneFocusRepairGeneration || !activityResumed ||
                isFinishing || isDestroyed || PrivilegedService.state != PrivilegedService.State.READY
            ) return@Runnable
            PrivilegedService.restorePhoneTaskIfStillHome(taskId)
            pendingPhoneFocusRepair = null
        }
        pendingPhoneFocusRepair = repair
        window.decorView.postDelayed(repair, delayMs)
    }

    private fun cancelPhoneFocusRepair() {
        phoneFocusRepairGeneration++
        pendingPhoneFocusRepair?.let(window.decorView::removeCallbacks)
        pendingPhoneFocusRepair = null
    }

    /**
     * PhoneUI is normally a touchable controller that cannot take window focus away
     * from a hosted app. Explicit phone-side text and modal UI temporarily lease focus.
     */
    private fun acquirePhoneWindowFocus(): PhoneWindowFocusLease {
        val token = nextPhoneFocusLeaseToken++
        phoneFocusLeaseTokens += token
        applyPhoneWindowFocusMode()
        return PhoneWindowFocusLease(token)
    }

    private fun applyPhoneWindowFocusMode() {
        if (phoneFocusLeaseTokens.isEmpty()) {
            // PhoneUI remains touchable, but yielding global window focus lets an
            // editor hosted on Beast's private display become Android's IME client.
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        updatePhonePowerSaving()
    }

    private fun leasePhoneWindowFocusForTaskTransaction() {
        window.decorView.removeCallbacks(releaseTaskTransactionFocus)
        if (taskTransactionFocusLease == null) {
            taskTransactionFocusLease = acquirePhoneWindowFocus()
        }
        window.decorView.postDelayed(
            releaseTaskTransactionFocus,
            TASK_TRANSACTION_FOCUS_LEASE_MS,
        )
    }

    private fun releaseTaskTransactionWindowFocus() {
        window.decorView.removeCallbacks(releaseTaskTransactionFocus)
        taskTransactionFocusLease?.release()
        taskTransactionFocusLease = null
    }

    private fun resetPhoneWindowFocusLeases() {
        releaseTaskTransactionWindowFocus()
        phoneFocusLeaseTokens.clear()
        beastSearchFocusLease = null
        applyPhoneWindowFocusMode()
    }

    private inner class PhoneWindowFocusLease(private val token: Long) {
        private var released = false

        fun release() {
            if (released) return
            released = true
            if (phoneFocusLeaseTokens.remove(token)) applyPhoneWindowFocusMode()
        }
    }

}
