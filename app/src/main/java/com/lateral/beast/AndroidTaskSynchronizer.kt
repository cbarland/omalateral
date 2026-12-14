package com.lateral.beast

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.lateral.InputSettings
import com.lateral.privileged.PrivilegedService

/** Continuously reconciles Android's task model into the shared workspace registry. */
object AndroidTaskSynchronizer {
    private const val POLL_MS = 500L

    private val main = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private var started = false
    private var requestId = 0L
    private var observedGeneration = -1L
    private var inFlight = false
    private var firstSnapshot = true
    private var homePackages = emptySet<String>()
    private val omaDesktopActivities = HashMap<ComponentName, Boolean>()
    private val omaDesktopTaskClasses = setOf(
        "dev.omalauncher.LinuxWindowActivity", "dev.omalauncher.FilesActivity", "dev.omalauncher.EditorActivity",
    )

    private val privilegedListener: () -> Unit = {
        main.post {
            val generation = PrivilegedService.helperGeneration
            if (generation != observedGeneration || !PrivilegedService.isBridgeReady()) {
                observedGeneration = generation
                requestId++
                inFlight = false
            }
            if (PrivilegedService.isBridgeReady()) requestImmediate()
        }
        Unit
    }
    private val poll = object : Runnable {
        override fun run() {
            reconcileNow()
            main.postDelayed(this, POLL_MS)
        }
    }

    fun init(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        WorkspaceState.init(appContext)
        InputSettings.load(appContext)
        homePackages = appContext.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0,
        ).mapTo(hashSetOf()) { it.activityInfo.packageName }
        WorkspaceState.onImmediateSyncRequested = ::requestImmediate
        PrivilegedService.addListener(privilegedListener)
        main.post(poll)
    }

    fun requestImmediate() {
        if (!started) return
        main.removeCallbacks(poll)
        main.post(poll)
    }

    private fun reconcileNow() {
        if (PrivilegedService.state != PrivilegedService.State.READY || inFlight) return
        inFlight = true
        val expectedRequest = ++requestId
        val expectedGeneration = PrivilegedService.helperGeneration
        PrivilegedService.queryTaskSnapshots { raw ->
            if (expectedRequest != requestId) return@queryTaskSnapshots
            inFlight = false
            if (raw == null || expectedGeneration != PrivilegedService.helperGeneration || !PrivilegedService.isBridgeReady()) return@queryTaskSnapshots
            val snapshots = raw.snapshots.asSequence()
                .filter { isOmalauncherDesktopTask(it) || (it.packageName != appContext.packageName && it.packageName !in homePackages) }
                .filterNot(PrivilegedService.TaskSnapshot::excluded)
                .filter(PrivilegedService.TaskSnapshot::isAvailable)
                .filter { isInstalledAndEnabled(it.packageName) }
                .filter { it.activityType == 0 || it.activityType == 1 }
                // Android Overview membership is the source of truth. Cached and
                // stopped-but-restorable entries are still open tasks even when the OEM
                // reports both isRunning and hasBeenVisible as false.
                .toList()
            WorkspaceState.reconcile(
                snapshots,
                initialImportMinimized = InputSettings.startOpenAppsMinimized,
                initial = firstSnapshot,
                running = raw.running,
            )
            applyLabels(snapshots)
            firstSnapshot = false
        }
    }

    /** Linux windows, Files and Editor are tasks even when their package also owns the home screen. */
    internal fun isOmalauncherDesktopTask(task: PrivilegedService.TaskSnapshot): Boolean {
        if (task.packageName != appContext.packageName && task.packageName !in homePackages) return false
        val component = ComponentName(task.packageName, task.activityName)
        return omaDesktopActivities.getOrPut(component) {
            task.activityName in omaDesktopTaskClasses || runCatching {
                appContext.packageManager.getActivityInfo(component, 0).targetActivity in omaDesktopTaskClasses
            }.getOrDefault(false)
        }
    }

    /** Vendor recents can retain rows for packages unavailable to the current user. */
    private fun isInstalledAndEnabled(packageName: String): Boolean = runCatching {
        appContext.packageManager.getApplicationInfo(packageName, 0).enabled
    }.getOrDefault(false)

    private fun applyLabels(snapshots: List<PrivilegedService.TaskSnapshot>) {
        val packageManager = appContext.packageManager
        snapshots.forEach { snapshot ->
            val label = snapshot.title.takeIf { isOmalauncherDesktopTask(snapshot) && it.isNotBlank() } ?: runCatching {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(snapshot.packageName, 0),
                ).toString()
            }.getOrDefault(snapshot.packageName.substringAfterLast('.'))
            WorkspaceState.updateLabel(snapshot.taskId, label)
        }
    }

    fun closeTask(task: BeastTask, hostedOnly: Boolean = false, callback: (Boolean) -> Unit) {
        val taskId = task.androidTaskId
        if (taskId == null) {
            WorkspaceState.removeClosed(task.id)
            callback(true)
            return
        }
        val complete: (Boolean) -> Unit = { removed ->
            if (removed) {
                WorkspaceState.removeClosed(task.id)
                requestImmediate()
            } else {
                WorkspaceState.markCloseFailed(task.id, "Android did not remove task $taskId")
            }
            callback(removed)
        }
        if (hostedOnly) PrivilegedService.removeHostedTaskAsync(taskId, task.androidDisplayId, complete)
        else PrivilegedService.removeTaskAsync(taskId, complete)
    }
}
