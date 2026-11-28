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
    val serviceConnected: Boolean = false,
    /** True while waiting for Shizuku to start the helper process. */
    val isBinding: Boolean = false,
    /** Description of the touch backend in use, once initialized. */
    val touchInfo: String? = null,
    val lastError: String? = null,
)

/**
 * App side of the Shizuku integration.
 *
 * Owns the connection to the [ShizukuUserService] running as the shell user, and the settings of the integration.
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

    @Volatile
    private var service: IShizukuUserService? = null
    private var isBinding = false
    private var bindStartedAtMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var touchReady = false
    private var serviceLostListener: (() -> Unit)? = null

    /** Service calls can block (spawning processes), never do them on the main thread. */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "klickr-shizuku").apply { isDaemon = true }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        refreshState()
        bindIfNeeded()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Shizuku binder dead")
        onServiceLost()
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshState()
        bindIfNeeded()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            _state.value = _state.value.copy(isBinding = false)
            if (binder == null || !binder.pingBinder()) {
                _state.value = _state.value.copy(lastError = "Shizuku gave a dead helper connection")
                return
            }

            Log.i(TAG, "Shizuku user service connected")
            val connected = IShizukuUserService.Stub.asInterface(binder)
            service = connected
            executor.execute { onServiceReady(connected) }
        }

        override fun onNullBinding(name: ComponentName?) {
            Log.w(TAG, "Shizuku user service returned no binder")
            isBinding = false
            _state.value = _state.value.copy(isBinding = false, lastError = "The helper process returned no connection")
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "Shizuku user service binding died")
            isBinding = false
            _state.value = _state.value.copy(isBinding = false, lastError = "The helper process died while starting")
            onServiceLost()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "Shizuku user service disconnected")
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

        if (service != null) {
            executor.execute {
                if (previous.touchEnabled != updated.touchEnabled || previous.useSystemInput != updated.useSystemInput) {
                    applyTouch()
                }
                if (previous.watchdogEnabled != updated.watchdogEnabled) applyWatchdog()
            }
        } else {
            refreshState()
            val current = _state.value
            if (isAnyFeatureEnabled() && current.binderAlive && !current.permissionGranted) requestPermission()
            bindIfNeeded()
        }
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

    // ---- Connection ----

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

        _state.value = _state.value.copy(
            binderAlive = alive,
            permissionGranted = granted,
            serviceConnected = service != null,
        )
    }

    private fun isAnyFeatureEnabled(): Boolean = _settings.value.let {
        it.touchEnabled || it.captureEnabled || it.watchdogEnabled
    }

    /** Bind the user service if Shizuku is ready and a feature needs it. */
    fun bindIfNeeded() = bind(force = false)

    /** Start again the helper process, even if a previous attempt seems to be stuck. */
    fun retryBind() = bind(force = true)

    private fun createServiceArgs(context: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuUserService::class.java.name))
            .daemon(true)
            .processNameSuffix("klickr")
            .debuggable(false)
            .version(getServiceVersion(context))

    private fun bind(force: Boolean) {
        val context = appContext ?: return
        refreshState()

        val current = _state.value
        if (!current.permissionGranted || service != null || !isAnyFeatureEnabled()) return

        if (isBinding) {
            val waitedMs = SystemClock.uptimeMillis() - bindStartedAtMs
            if (!force && waitedMs < BIND_TIMEOUT_MS) return

            // The previous attempt never answered: remove it (and the stuck helper, if any) before trying again.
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
        _state.value = _state.value.copy(isBinding = true, lastError = null)

        try {
            Shizuku.bindUserService(createServiceArgs(context), serviceConnection)
        } catch (ex: Throwable) {
            isBinding = false
            Log.e(TAG, "Can't bind the Shizuku user service", ex)
            _state.value = _state.value.copy(isBinding = false, lastError = ex.toString())
            return
        }

        mainHandler.postDelayed({
            if (isBinding && service == null) {
                Log.w(TAG, "Shizuku didn't start the helper process in time")
                isBinding = false
                _state.value = _state.value.copy(
                    isBinding = false,
                    lastError = "Shizuku didn't start the helper process (no answer after ${BIND_TIMEOUT_MS / 1000}s)",
                )
            }
        }, BIND_TIMEOUT_MS)
    }

    /** The daemon keeps running across app updates, unless this changes. */
    private fun getServiceVersion(context: Context): Int =
        try {
            (context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime / 1000L).toInt()
        } catch (ignored: Exception) { 1 }

    private fun onServiceReady(connected: IShizukuUserService) {
        touchReady = false
        lastScreenInfo = null
        _state.value = _state.value.copy(serviceConnected = true, lastError = null)

        applyTouch()
        applyWatchdog()
        Log.i(TAG, "Shizuku service ready: ${safeCall { connected.status }}")
    }

    private fun onServiceLost() {
        service = null
        touchReady = false
        lastScreenInfo = null
        _state.value = _state.value.copy(serviceConnected = false, touchInfo = null)

        serviceLostListener?.invoke()
    }

    /** Called when the connection to the user service is lost, to stop whatever depends on it. */
    fun setServiceLostListener(listener: (() -> Unit)?) {
        serviceLostListener = listener
    }

    // ---- Touch ----

    private fun applyTouch() {
        val connected = service ?: return
        val current = _settings.value

        if (!current.touchEnabled) {
            safeCall { connected.releaseAllTouches() }
            touchReady = false
            _state.value = _state.value.copy(touchInfo = null)
            return
        }

        val backend =
            if (current.useSystemInput) TouchProtocol.BACKEND_SYSTEM_INPUT else TouchProtocol.BACKEND_RAW_TOUCHSCREEN
        val result = safeCall { connected.initTouch(backend) }

        if (result == null || result.startsWith("ERROR:")) {
            touchReady = false
            _state.value = _state.value.copy(touchInfo = null, lastError = result ?: "Shizuku service not responding")
            Log.w(TAG, "Touch init failed: $result")
        } else {
            touchReady = true
            _state.value = _state.value.copy(touchInfo = result, lastError = null)
            Log.i(TAG, "Touch backend: $result")
        }
    }

    /** True if gestures should be injected through Shizuku right now. */
    fun isTouchReady(): Boolean = _settings.value.touchEnabled && touchReady && service != null

    private var lastScreenInfo: IntArray? = null

    /** Tell the service the current size and rotation of the display, if it changed. */
    @Suppress("DEPRECATION")
    fun syncScreen() {
        val context = appContext ?: return
        val connected = service ?: return

        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val size = Point().also { display.getRealSize(it) }
        val info = intArrayOf(size.x, size.y, display.rotation)

        if (lastScreenInfo?.contentEquals(info) == true) return
        if (safeCall { connected.setScreen(info[0], info[1], info[2]) } != null) lastScreenInfo = info
    }

    /** Apply a frame of pointer events, see [TouchProtocol]. */
    fun touch(events: IntArray) {
        safeCall { service?.touch(events) }
    }

    fun releaseAllTouches() {
        safeCall { service?.releaseAllTouches() }
    }

    // ---- Screen capture ----

    /** True if the screen can be captured with Shizuku, now or once the service is connected. */
    fun isCaptureAvailable(): Boolean {
        refreshState()
        return _settings.value.captureEnabled && _state.value.permissionGranted
    }

    /** Wait for the user service to be connected. */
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
        val connected = service ?: return "Shizuku service not connected"

        val result = safeCall { connected.createMirror(width, height, surface) } ?: return "Shizuku service not responding"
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

    // ---- Accessibility service ----

    private fun applyWatchdog() {
        val connected = service ?: return
        val component = prefs?.getString(KEY_A11Y_COMPONENT, null)

        if (_settings.value.watchdogEnabled && component != null) {
            safeCall { connected.startAccessibilityWatchdog(component, WATCHDOG_INTERVAL_MS) }
        } else {
            safeCall { connected.stopAccessibilityWatchdog() }
        }
    }

    /** Enable the accessibility service right now, if Shizuku is ready. */
    fun enableAccessibilityServiceNow(flattenedComponent: String) {
        executor.execute { safeCall { service?.enableAccessibilityService(flattenedComponent) } }
    }

    private fun <T> safeCall(block: () -> T): T? =
        try {
            block()
        } catch (ex: DeadObjectException) {
            Log.w(TAG, "Shizuku service died", ex)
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
private const val WATCHDOG_INTERVAL_MS = 5_000L
private const val TAG = "ShizukuBridge"
