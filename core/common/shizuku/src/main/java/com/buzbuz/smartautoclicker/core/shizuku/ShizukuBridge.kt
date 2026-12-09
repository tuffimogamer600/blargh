/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.buzbuz.smartautoclicker.core.shizuku

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.buzbuz.smartautoclicker.core.shizuku.capture.ScreenFrame
import com.buzbuz.smartautoclicker.core.shizuku.capture.ScreencapStream
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol
import com.buzbuz.smartautoclicker.core.shizuku.touch.EvdevTouchInjector
import com.buzbuz.smartautoclicker.core.shizuku.touch.SystemInputTouchInjector
import com.buzbuz.smartautoclicker.core.shizuku.touch.TouchInjector
import com.buzbuz.smartautoclicker.core.shizuku.touch.VolumeDownWatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/** What the user asked Shizuku to be used for. */
data class ShizukuSettings(
    val touchEnabled: Boolean = false,
    val useSystemInput: Boolean = false,
    /** Experimental: follow the fingers of the user and send them along with the touches of the auto clicker. */
    val mergeTouches: Boolean = false,
    /** Experimental: read the volume down key from the input devices to stop the scenario. */
    val keyBackupEnabled: Boolean = false,
    val captureEnabled: Boolean = false,
    val watchdogEnabled: Boolean = false,
)

/** What is currently possible with Shizuku. */
data class ShizukuState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    /** Description of the touch backend in use, null if touches can't be injected. */
    val touchInfo: String? = null,
    /** True if the accessibility watchdog has been started. */
    val watchdogActive: Boolean = false,
    /** True while the screen is captured through Shizuku. */
    val captureActive: Boolean = false,
    val lastError: String? = null,
)

/**
 * App side of the Shizuku integration.
 *
 * Everything only needs the Shizuku permission: commands are run as the shell user through the Shizuku server (touches
 * are written to the touchscreen, the screen is captured with screencap, the accessibility service is enabled with the
 * settings command). It doesn't depend on the user services of Shizuku, which some devices fail to start.
 *
 * It is a process wide object: it has to be reachable from code that isn't created by dependency injection.
 */
object ShizukuBridge {

    /**
     * Result code given to the code expecting a MediaProjection result when the screen is captured with Shizuku
     * instead. There is no permission dialog, and no data.
     */
    const val CAPTURE_RESULT_CODE: Int = 0x5A4B

    const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"

    /** True when the scenario being started captures the screen with Shizuku, instead of MediaProjection. */
    @Volatile
    var isShizukuCaptureSession: Boolean = false

    private val _settings = MutableStateFlow(ShizukuSettings())
    val settings: StateFlow<ShizukuSettings> = _settings.asStateFlow()

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null

    /** Shell commands can block (spawning processes), never do them on the main thread. */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "klickr-shizuku").apply { isDaemon = true }
    }

    /** Lifting the touches must never wait behind a slow shell command, nor block the main thread. */
    private val releaseExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "klickr-shizuku-release").apply { isDaemon = true }
    }

    // Touch
    @Volatile
    private var touchInjector: TouchInjector? = null
    /** True while a scenario is started: the touches of the user are only followed during that time. */
    @Volatile
    private var scenarioActive = false
    private var lastRecoverMs = 0L
    /** The "use system input" setting the current injector has been created for. */
    private var touchCreatedForSystemInput = false
    private var touchCreatedForMerge = false
    private var lastScreenInfo: IntArray? = null

    // Volume down key, a backup way to stop the scenario
    private var keyWatcher: VolumeDownWatcher? = null
    @Volatile
    private var volumeDownListener: (() -> Unit)? = null

    // Screen capture
    private var screencapStream: ScreencapStream? = null
    private var serviceLostListener: (() -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        refreshState()
        onShizukuReady()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Shizuku binder dead")
        executor.execute { closeTouch() }
        stopScreenCapture()
        _state.update { it.copy(watchdogActive = false) }
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshState()
        onShizukuReady()
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return

        val applicationContext = context.applicationContext ?: context
        appContext = applicationContext
        prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _settings.value = loadSettings()

        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (ex: Throwable) {
            Log.w(TAG, "Can't register the Shizuku listeners", ex)
        }
        refreshState()
    }

    // ---- Settings ----

    fun setTouchEnabled(enabled: Boolean) = updateSettings { it.copy(touchEnabled = enabled) }

    fun setUseSystemInput(enabled: Boolean) = updateSettings { it.copy(useSystemInput = enabled) }

    fun setMergeTouches(enabled: Boolean) = updateSettings { it.copy(mergeTouches = enabled) }

    fun setKeyBackupEnabled(enabled: Boolean) = updateSettings { it.copy(keyBackupEnabled = enabled) }

    fun setCaptureEnabled(enabled: Boolean) = updateSettings { it.copy(captureEnabled = enabled) }

    fun setWatchdogEnabled(enabled: Boolean) = updateSettings { it.copy(watchdogEnabled = enabled) }

    /** Remember the accessibility service to keep enabled (flattened ComponentName). */
    fun setAccessibilityComponent(flattenedComponent: String) {
        val preferences = prefs ?: return
        if (preferences.getString(KEY_A11Y_COMPONENT, null) == flattenedComponent) return

        preferences.edit().putString(KEY_A11Y_COMPONENT, flattenedComponent).apply()
        if (_settings.value.watchdogEnabled) executor.execute { applyWatchdog() }
    }

    private fun updateSettings(transform: (ShizukuSettings) -> ShizukuSettings) {
        val previous = _settings.value
        val updated = transform(previous)
        if (updated == previous) return

        _settings.value = updated
        prefs?.edit()
            ?.putBoolean(KEY_TOUCH, updated.touchEnabled)
            ?.putBoolean(KEY_SYSTEM_INPUT, updated.useSystemInput)
            ?.putBoolean(KEY_MERGE, updated.mergeTouches)
            ?.putBoolean(KEY_KEY_BACKUP, updated.keyBackupEnabled)
            ?.putBoolean(KEY_CAPTURE, updated.captureEnabled)
            ?.putBoolean(KEY_WATCHDOG, updated.watchdogEnabled)
            ?.apply()

        // Talking to Shizuku can block: never do it on the main thread.
        executor.execute {
            refreshState()
            val current = _state.value
            if (isAnyFeatureEnabled() && current.binderAlive && !current.permissionGranted) {
                requestPermission()
                return@execute
            }

            if (previous.touchEnabled != updated.touchEnabled || previous.useSystemInput != updated.useSystemInput ||
                previous.mergeTouches != updated.mergeTouches) {
                applyTouch()
            }
            if (previous.keyBackupEnabled != updated.keyBackupEnabled) startKeyWatcher()
            if (previous.watchdogEnabled != updated.watchdogEnabled) applyWatchdog()
        }
    }

    private fun loadSettings(): ShizukuSettings {
        val preferences = prefs ?: return ShizukuSettings()
        return ShizukuSettings(
            touchEnabled = preferences.getBoolean(KEY_TOUCH, false),
            useSystemInput = preferences.getBoolean(KEY_SYSTEM_INPUT, false),
            mergeTouches = preferences.getBoolean(KEY_MERGE, false),
            keyBackupEnabled = preferences.getBoolean(KEY_KEY_BACKUP, false),
            captureEnabled = preferences.getBoolean(KEY_CAPTURE, false),
            watchdogEnabled = preferences.getBoolean(KEY_WATCHDOG, false),
        )
    }

    private fun isAnyFeatureEnabled(): Boolean = _settings.value.let {
        it.touchEnabled || it.captureEnabled || it.watchdogEnabled
    }

    // ---- Shizuku connection ----

    fun requestPermission() {
        try {
            if (!Shizuku.pingBinder()) return
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
        } catch (ex: Throwable) {
            Log.w(TAG, "Can't request the Shizuku permission", ex)
        }
    }

    fun getShizukuManagerIntent(context: Context): Intent? =
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_MANAGER_PACKAGE)

    private fun refreshState() {
        val alive = try { Shizuku.pingBinder() } catch (ignored: Throwable) { false }
        val granted = alive && try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (ignored: Throwable) { false }

        _state.update { it.copy(binderAlive = alive, permissionGranted = granted) }
    }

    /** Shizuku is available and the app has its permission: start what the settings ask for. */
    private fun onShizukuReady() {
        if (!_state.value.permissionGranted) return

        executor.execute {
            applyTouch()
            applyWatchdog()
        }
    }

    /** Start again everything that is enabled, even if a previous attempt failed. */
    fun retry() {
        executor.execute {
            refreshState()
            if (!_state.value.permissionGranted) return@execute

            _state.update { it.copy(lastError = null) }
            closeTouch()
            applyTouch()
            applyWatchdog()
        }
    }

    // ---- Touch ----

    /** Create the touch injector the settings ask for. Called on the executor. */
    private fun applyTouch() {
        val current = _settings.value
        if (!current.touchEnabled || !_state.value.permissionGranted) {
            closeTouch()
            return
        }
        if (touchInjector != null && touchCreatedForSystemInput == current.useSystemInput &&
            touchCreatedForMerge == current.mergeTouches) return
        closeTouch()

        val problems = mutableListOf<String>()
        var injector: TouchInjector? = null
        var description = ""
        var rawProblem: String? = null

        if (!current.useSystemInput) {
            val result = EvdevTouchInjector.create()
            result.getOrNull()?.let { injector = it; description = it.description }
            result.exceptionOrNull()?.let { rawProblem = describe(it); problems += "raw touchscreen: ${describe(it)}" }
        }
        if (injector == null) {
            val result = SystemInputTouchInjector.create(current.mergeTouches)
            result.getOrNull()?.let { injector = it; description = it.description }
            result.exceptionOrNull()?.let { problems += "system input: ${describe(it)}" }
        }

        val created = injector
        if (created == null) {
            Log.w(TAG, "Touch injection unavailable: $problems")
            _state.update { it.copy(touchInfo = null, lastError = problems.joinToString("; ")) }
            return
        }

        lastScreenInfo = null
        touchCreatedForSystemInput = current.useSystemInput
        touchCreatedForMerge = current.mergeTouches
        touchInjector = created
        created.setActive(scenarioActive)
        syncScreen()
        startKeyWatcher()

        val info = when {
            current.useSystemInput -> "$description (chosen in the settings)"
            rawProblem != null -> "$description (raw touchscreen unavailable: $rawProblem)"
            else -> description
        }
        Log.i(TAG, "Touch backend: $info")
        _state.update { it.copy(touchInfo = info, lastError = null) }

        // After the state update: it would erase the problem.
        reportInjectorProblem(created)
    }

    /** Detect the volume down key without the accessibility service, to stop the scenario whatever happens. */
    private fun startKeyWatcher() {
        keyWatcher?.close()
        keyWatcher = null
        if (!_settings.value.keyBackupEnabled || touchInjector == null || !scenarioActive) return

        VolumeDownWatcher.create { volumeDownListener?.invoke() }
            .onSuccess { keyWatcher = it }
            .onFailure { Log.w(TAG, "Can't watch the volume down key: ${describe(it)}") }
    }

    /**
     * A scenario has been started or stopped. What the touch injection only needs while a scenario runs (following the
     * touches of the user, reading the volume key) only runs during that time.
     */
    fun setScenarioActive(active: Boolean) {
        scenarioActive = active

        executor.execute {
            val injector = touchInjector
            injector?.setActive(active)
            startKeyWatcher()
            if (injector != null) reportInjectorProblem(injector)
        }
    }

    private fun reportInjectorProblem(injector: TouchInjector) {
        injector.lastProblem?.let { problem -> _state.update { it.copy(lastError = problem) } }
    }

    /** The injector can't be trusted anymore (its tracking died, the system answers too slowly): create it again. */
    private fun recoverTouch(unhealthy: TouchInjector) {
        val now = SystemClock.uptimeMillis()
        if (now - lastRecoverMs < RECOVER_MIN_INTERVAL_MS) return
        lastRecoverMs = now

        executor.execute {
            if (touchInjector !== unhealthy) return@execute

            Log.w(TAG, "The touch injector isn't healthy, creating it again")
            closeTouch()
            applyTouch()
        }
    }

    /** Called when the volume down key is pressed, while the touch injection is active. */
    fun setVolumeDownListener(listener: (() -> Unit)?) {
        volumeDownListener = listener
    }

    private fun closeTouch() {
        keyWatcher?.close()
        keyWatcher = null

        val injector = touchInjector ?: return
        touchInjector = null
        lastScreenInfo = null
        try { injector.close() } catch (ex: Exception) { Log.w(TAG, "Can't close the touch injector", ex) }
        _state.update { it.copy(touchInfo = null) }
    }

    private fun describe(error: Throwable): String =
        error.javaClass.simpleName + (error.message?.let { ": $it" } ?: "")

    /** True if gestures should be injected through Shizuku right now. */
    fun isTouchReady(): Boolean = _settings.value.touchEnabled && touchInjector != null

    /** Tell the injector the current size and rotation of the display, if it changed. */
    @Suppress("DEPRECATION")
    fun syncScreen() {
        val context = appContext ?: return
        val injector = touchInjector ?: return

        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val size = Point().also { display.getRealSize(it) }
        val info = intArrayOf(size.x, size.y, display.rotation)

        if (lastScreenInfo?.contentEquals(info) == true) return
        injector.setScreen(info[0], info[1], info[2])
        lastScreenInfo = info
    }

    /** Apply a frame of pointer events, see [TouchProtocol]. */
    fun touch(events: IntArray) {
        val injector = touchInjector ?: return

        try {
            injector.apply(events)
            if (!injector.isHealthy) recoverTouch(injector)
        } catch (ex: Exception) {
            Log.w(TAG, "Touch injection failed", ex)
            executor.execute {
                closeTouch()
                _state.update { it.copy(lastError = "Touch injection stopped: ${describe(ex)}") }
            }
        }
    }

    /** Lift the touches now. Not for the main thread: the system might take a while to answer. */
    fun releaseAllTouches() {
        try {
            touchInjector?.releaseAll()
        } catch (ex: Exception) {
            Log.w(TAG, "Can't release the touches", ex)
        }
    }

    /** Lift the touches without waiting for it, for the threads that can't wait. */
    fun releaseAllTouchesAsync() {
        releaseExecutor.execute { releaseAllTouches() }
    }

    // ---- Accessibility service ----

    /** Start or stop the accessibility watchdog, depending on the settings. Called on the executor. */
    private fun applyWatchdog() {
        if (!_state.value.permissionGranted) return
        val component = prefs?.getString(KEY_A11Y_COMPONENT, null)

        try {
            if (_settings.value.watchdogEnabled && component != null) {
                AccessibilityWatchdogScript.start(component)
                _state.update { it.copy(watchdogActive = true) }
            } else {
                AccessibilityWatchdogScript.stop()
                _state.update { it.copy(watchdogActive = false) }
            }
        } catch (ex: Exception) {
            Log.w(TAG, "Can't update the accessibility watchdog", ex)
            _state.update { it.copy(watchdogActive = false, lastError = "Watchdog: ${describe(ex)}") }
        }
    }

    // ---- Screen capture ----

    /** True if the screen can be captured with Shizuku. */
    fun isCaptureAvailable(): Boolean {
        // Called on the main thread: use what the Shizuku listeners told us, don't call Shizuku.
        return _settings.value.captureEnabled && _state.value.permissionGranted
    }

    /** Called when the capture stops unexpectedly, to stop whatever depends on it. */
    fun setServiceLostListener(listener: (() -> Unit)?) {
        serviceLostListener = listener
    }

    /**
     * Start capturing the screen. This method blocks for a moment.
     * @return null if the capture is started, the error otherwise.
     */
    fun startScreenCapture(): String? {
        val stream = ScreencapStream { reason ->
            _state.update { it.copy(captureActive = false, lastError = "Screen capture stopped: $reason") }
            serviceLostListener?.invoke()
        }

        val error = stream.start()
        if (error != null) {
            _state.update { it.copy(captureActive = false, lastError = "Screen capture: $error") }
            return error
        }

        screencapStream = stream
        _state.update { it.copy(captureActive = true, lastError = null) }
        return null
    }

    fun stopScreenCapture() {
        val stream = screencapStream ?: return
        screencapStream = null
        stream.stop()
        _state.update { it.copy(captureActive = false) }
    }

    /**
     * Give the latest captured frame to [consumer], if it is newer than [lastSequence].
     * @return the sequence number of the frame, or [lastSequence] if there is no new frame.
     */
    fun readScreenFrame(lastSequence: Long, consumer: (ScreenFrame) -> Unit): Long =
        screencapStream?.readLatest(lastSequence, consumer) ?: lastSequence
}

private const val PREFS_NAME = "klickr_shizuku"
private const val KEY_TOUCH = "touch_enabled"
private const val KEY_SYSTEM_INPUT = "use_system_input"
private const val KEY_MERGE = "merge_touches"
private const val KEY_KEY_BACKUP = "key_backup"
private const val KEY_CAPTURE = "capture_enabled"
private const val KEY_WATCHDOG = "watchdog_enabled"
private const val KEY_A11Y_COMPONENT = "a11y_component"

private const val REQUEST_CODE_PERMISSION = 4242
private const val TAG = "ShizukuBridge"
private const val RECOVER_MIN_INTERVAL_MS = 5_000L
