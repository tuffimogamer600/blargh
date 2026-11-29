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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import com.buzbuz.smartautoclicker.core.shizuku.service.ShizukuUserService
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol
import com.buzbuz.smartautoclicker.core.shizuku.touch.EvdevTouchInjector
import com.buzbuz.smartautoclicker.core.shizuku.touch.SystemInputTouchInjector
import com.buzbuz.smartautoclicker.core.shizuku.touch.TouchInjector
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/** What the user asked Shizuku to be used for. */
data class ShizukuSettings(
    val touchEnabled: Boolean = false,
    val useSystemInput: Boolean = false,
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
    /** True if the helper service used for the screen capture is connected. */
    val captureHelperConnected: Boolean = false,
    /** True while waiting for Shizuku to start the screen capture helper service. */
    val captureHelperStarting: Boolean = false,
    val lastError: String? = null,
)

/**
 * App side of the Shizuku integration.
 *
 * Touches and the accessibility watchdog only need the Shizuku permission: commands are run as the shell user through
 * the Shizuku server. The screen capture needs a helper service started by Shizuku ([ShizukuUserService]), as a Surface
 * has to be handed to a process of the shell user.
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
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Shell commands can block (spawning processes), never do them on the main thread. */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "klickr-shizuku").apply { isDaemon = true }
    }

    // Touch
    @Volatile
    private var touchInjector: TouchInjector? = null
    private var touchUsesSystemInput = false
    private var lastScreenInfo: IntArray? = null

    // Screen capture helper
    @Volatile
    private var service: IShizukuUserService? = null
    private var isBinding = false
    private var bindStartedAtMs = 0L
    private var serviceLostListener: (() -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        refreshState()
        onShizukuReady()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Shizuku binder dead")
        executor.execute { closeTouch() }
        onServiceLost()
        _state.value = _state.value.copy(watchdogActive = false)
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshState()
        onShizukuReady()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            if (binder == null || !binder.pingBinder()) {
                _state.value = _state.value.copy(
                    captureHelperStarting = false,
                    lastError = "Shizuku gave a dead screen capture helper connection",
                )
                return
            }

            Log.i(TAG, "Shizuku capture helper connected")
            service = IShizukuUserService.Stub.asInterface(binder)
            _state.value = _state.value.copy(captureHelperConnected = true, captureHelperStarting = false)
        }

        override fun onNullBinding(name: ComponentName?) {
            Log.w(TAG, "Shizuku capture helper returned no binder")
            isBinding = false
            _state.value = _state.value.copy(
                captureHelperStarting = false,
                lastError = "The screen capture helper returned no connection",
            )
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "Shizuku capture helper binding died")
            isBinding = false
            _state.value = _state.value.copy(
                captureHelperStarting = false,
                lastError = "The screen capture helper died while starting",
            )
            onServiceLost()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "Shizuku capture helper disconnected")
            isBinding = false
            onServiceLost()
        }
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
            ?.putBoolean(KEY_CAPTURE, updated.captureEnabled)
            ?.putBoolean(KEY_WATCHDOG, updated.watchdogEnabled)
            ?.apply()

        refreshState()
        val current = _state.value
        if (isAnyFeatureEnabled() && current.binderAlive && !current.permissionGranted) {
            requestPermission()
            return
        }

        executor.execute {
            if (previous.touchEnabled != updated.touchEnabled || previous.useSystemInput != updated.useSystemInput) {
                applyTouch()
            }
            if (previous.watchdogEnabled != updated.watchdogEnabled) applyWatchdog()
        }
        if (updated.captureEnabled) bindIfNeeded()
    }

    private fun loadSettings(): ShizukuSettings {
        val preferences = prefs ?: return ShizukuSettings()
        return ShizukuSettings(
            touchEnabled = preferences.getBoolean(KEY_TOUCH, false),
            useSystemInput = preferences.getBoolean(KEY_SYSTEM_INPUT, false),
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

        _state.value = _state.value.copy(binderAlive = alive, permissionGranted = granted)
    }

    /** Shizuku is available and the app has its permission: start what the settings ask for. */
    private fun onShizukuReady() {
        if (!_state.value.permissionGranted) return

        executor.execute {
            applyTouch()
            applyWatchdog()
        }
        if (_settings.value.captureEnabled) bindIfNeeded()
    }

    /** Start again everything that is enabled, even if a previous attempt failed. */
    fun retry() {
        refreshState()
        if (!_state.value.permissionGranted) return

        _state.value = _state.value.copy(lastError = null)
        executor.execute {
            closeTouch()
            applyTouch()
            applyWatchdog()
        }
        if (_settings.value.captureEnabled) bind(force = true)
    }

    // ---- Touch ----

    /** Create the touch injector the settings ask for. Called on the executor. */
    private fun applyTouch() {
        val current = _settings.value
        if (!current.touchEnabled || !_state.value.permissionGranted) {
            closeTouch()
            return
        }
        if (touchInjector != null && touchUsesSystemInput == current.useSystemInput) return
        closeTouch()

        val problems = mutableListOf<String>()
        var injector: TouchInjector? = null
        var description = ""

        if (!current.useSystemInput) {
            val result = EvdevTouchInjector.create()
            result.getOrNull()?.let { injector = it; description = it.description }
            result.exceptionOrNull()?.let { problems += "raw touchscreen: ${describe(it)}" }
        }
        if (injector == null) {
            val result = SystemInputTouchInjector.create()
            result.getOrNull()?.let { injector = it; description = "system input events" }
            result.exceptionOrNull()?.let { problems += "system input: ${describe(it)}" }
        }

        val created = injector
        if (created == null) {
            Log.w(TAG, "Touch injection unavailable: $problems")
            _state.value = _state.value.copy(touchInfo = null, lastError = problems.joinToString("; "))
            return
        }

        created.setScreen(0, 0, 0)
        lastScreenInfo = null
        touchUsesSystemInput = created is SystemInputTouchInjector
        touchInjector = created

        val info = if (problems.isEmpty()) description else "$description (${problems.joinToString("; ")})"
        Log.i(TAG, "Touch backend: $info")
        _state.value = _state.value.copy(touchInfo = info, lastError = null)
    }

    private fun closeTouch() {
        val injector = touchInjector ?: return
        touchInjector = null
        lastScreenInfo = null
        try { injector.close() } catch (ex: Exception) { Log.w(TAG, "Can't close the touch injector", ex) }
        _state.value = _state.value.copy(touchInfo = null)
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
        } catch (ex: Exception) {
            Log.w(TAG, "Touch injection failed", ex)
            executor.execute {
                closeTouch()
                _state.value = _state.value.copy(lastError = "Touch injection stopped: ${describe(ex)}")
            }
        }
    }

    fun releaseAllTouches() {
        try {
            touchInjector?.releaseAll()
        } catch (ex: Exception) {
            Log.w(TAG, "Can't release the touches", ex)
        }
    }

    // ---- Accessibility service ----

    /** Start or stop the accessibility watchdog, depending on the settings. Called on the executor. */
    private fun applyWatchdog() {
        if (!_state.value.permissionGranted) return
        val component = prefs?.getString(KEY_A11Y_COMPONENT, null)

        try {
            if (_settings.value.watchdogEnabled && component != null) {
                AccessibilityWatchdogScript.start(component)
                _state.value = _state.value.copy(watchdogActive = true)
            } else {
                AccessibilityWatchdogScript.stop()
                _state.value = _state.value.copy(watchdogActive = false)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "Can't update the accessibility watchdog", ex)
            _state.value = _state.value.copy(watchdogActive = false, lastError = "Watchdog: ${describe(ex)}")
        }
    }

    // ---- Screen capture helper ----

    /** True if the screen can be captured with Shizuku, now or once the helper is connected. */
    fun isCaptureAvailable(): Boolean {
        refreshState()
        return _settings.value.captureEnabled && _state.value.permissionGranted
    }

    /** Bind the screen capture helper if Shizuku is ready and the capture is enabled. */
    fun bindIfNeeded() = bind(force = false)

    private fun createServiceArgs(context: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("klickr")
            .debuggable(false)
            .version(getServiceVersion(context))

    private fun bind(force: Boolean) {
        val context = appContext ?: return
        refreshState()

        val current = _state.value
        if (!current.permissionGranted || service != null || !_settings.value.captureEnabled) return

        if (isBinding) {
            val waitedMs = SystemClock.uptimeMillis() - bindStartedAtMs
            if (!force && waitedMs < BIND_TIMEOUT_MS) return

            // The previous attempt never answered: remove it before trying again.
            Log.w(TAG, "Previous bind attempt got no answer after $waitedMs ms, trying again")
            try {
                Shizuku.unbindUserService(createServiceArgs(context), serviceConnection, true)
            } catch (ex: Throwable) {
                Log.w(TAG, "Can't unbind the stuck helper", ex)
            }
            isBinding = false
        }

        isBinding = true
        bindStartedAtMs = SystemClock.uptimeMillis()
        _state.value = _state.value.copy(captureHelperStarting = true)

        try {
            Shizuku.bindUserService(createServiceArgs(context), serviceConnection)
        } catch (ex: Throwable) {
            isBinding = false
            Log.e(TAG, "Can't bind the Shizuku capture helper", ex)
            _state.value = _state.value.copy(captureHelperStarting = false, lastError = describe(ex))
            return
        }

        mainHandler.postDelayed({
            if (isBinding && service == null) {
                Log.w(TAG, "Shizuku didn't start the capture helper in time")
                isBinding = false
                _state.value = _state.value.copy(
                    captureHelperStarting = false,
                    lastError = "Shizuku didn't start the screen capture helper (no answer after ${BIND_TIMEOUT_MS / 1000}s)",
                )
            }
        }, BIND_TIMEOUT_MS)
    }

    private fun getServiceVersion(context: Context): Int =
        try {
            (context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime / 1000L).toInt()
        } catch (ignored: Exception) { 1 }

    private fun onServiceLost() {
        service = null
        _state.value = _state.value.copy(captureHelperConnected = false, captureHelperStarting = false)

        serviceLostListener?.invoke()
    }

    /** Called when the connection to the capture helper is lost, to stop whatever depends on it. */
    fun setServiceLostListener(listener: (() -> Unit)?) {
        serviceLostListener = listener
    }

    /** Wait for the capture helper to be connected. */
    suspend fun awaitService(timeoutMs: Long): Boolean {
        bindIfNeeded()

        var waitedMs = 0L
        while (service == null && waitedMs < timeoutMs) {
            delay(SERVICE_WAIT_STEP_MS)
            waitedMs += SERVICE_WAIT_STEP_MS
        }
        return service != null
    }

    /** @return null if the mirror display is started, the error otherwise. */
    fun createMirror(width: Int, height: Int, surface: Surface): String? {
        val connected = service ?: return "Shizuku capture helper not connected"

        val result = safeCall { connected.createMirror(width, height, surface) } ?: return "Shizuku capture helper not responding"
        return if (result.isEmpty()) null else result.also {
            Log.e(TAG, "Can't mirror the display: $it")
            _state.value = _state.value.copy(lastError = it)
        }
    }

    fun resizeMirror(width: Int, height: Int, surface: Surface) {
        safeCall { service?.resizeMirror(width, height, surface) }
    }

    fun releaseMirror() {
        safeCall { service?.releaseMirror() }
    }

    private fun <T> safeCall(block: () -> T): T? =
        try {
            block()
        } catch (ex: DeadObjectException) {
            Log.w(TAG, "Shizuku capture helper died", ex)
            onServiceLost()
            null
        } catch (ex: Exception) {
            Log.w(TAG, "Shizuku call failed", ex)
            null
        }
}

private const val PREFS_NAME = "klickr_shizuku"
private const val KEY_TOUCH = "touch_enabled"
private const val KEY_SYSTEM_INPUT = "use_system_input"
private const val KEY_CAPTURE = "capture_enabled"
private const val KEY_WATCHDOG = "watchdog_enabled"
private const val KEY_A11Y_COMPONENT = "a11y_component"

private const val REQUEST_CODE_PERMISSION = 4242
private const val SERVICE_WAIT_STEP_MS = 50L
private const val BIND_TIMEOUT_MS = 10_000L
private const val TAG = "ShizukuBridge"
