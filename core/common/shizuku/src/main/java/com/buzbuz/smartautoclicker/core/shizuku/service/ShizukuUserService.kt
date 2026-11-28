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
package com.buzbuz.smartautoclicker.core.shizuku.service

import android.util.Log
import android.view.Surface
import com.buzbuz.smartautoclicker.core.shizuku.IShizukuUserService
import kotlin.system.exitProcess

/**
 * Service running in its own process, as the shell user, started by Shizuku.
 *
 * It is started as a daemon: it keeps running when the app process is killed, which is what allows the accessibility
 * watchdog to bring the app back.
 *
 * Shizuku instantiates this class by name, it needs a public constructor without parameters.
 */
class ShizukuUserService : IShizukuUserService.Stub() {

    private var touchInjector: TouchInjector? = null
    private var touchDescription: String = "not initialized"
    private var screenWidth = 0
    private var screenHeight = 0
    private var screenRotation = 0

    private val mirrorDisplay = MirrorDisplay()
    private val watchdog = AccessibilityWatchdog()

    init {
        Log.i(TAG, "ShizukuUserService created, pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid())
    }

    override fun destroy() {
        Log.i(TAG, "destroy")
        watchdog.stop()
        mirrorDisplay.release()
        touchInjector?.close()
        touchInjector = null
        exitProcess(0)
    }

    // ---- Touch injection ----

    @Synchronized
    override fun initTouch(backend: Int): String {
        touchInjector?.close()
        touchInjector = null

        var injector: TouchInjector? = null
        var description = ""
        val problems = mutableListOf<String>()

        if (backend == TouchProtocol.BACKEND_RAW_TOUCHSCREEN) {
            EvdevTouchInjector.create()
                .onSuccess { injector = it; description = it.description }
                .onFailure { problems += "raw touchscreen unavailable (${it.message})" }
        }

        if (injector == null) {
            SystemInputTouchInjector.create()
                .onSuccess { injector = it; description = "system input events" }
                .onFailure { problems += "system input unavailable (${it.javaClass.simpleName}: ${it.message})" }
        }

        val result = injector ?: return "ERROR: " + problems.joinToString("; ")

        result.setScreen(screenWidth, screenHeight, screenRotation)
        touchInjector = result
        touchDescription = description
        return if (problems.isEmpty()) description else "$description [fallback: ${problems.joinToString("; ")}]"
    }

    @Synchronized
    override fun setScreen(width: Int, height: Int, rotation: Int) {
        screenWidth = width
        screenHeight = height
        screenRotation = rotation
        touchInjector?.setScreen(width, height, rotation)
    }

    override fun touch(events: IntArray?) {
        val injector = touchInjector ?: return
        if (events == null) return

        try {
            injector.apply(events)
        } catch (ex: Exception) {
            Log.w(TAG, "Can't inject touch events", ex)
        }
    }

    override fun releaseAllTouches() {
        try {
            touchInjector?.releaseAll()
        } catch (ex: Exception) {
            Log.w(TAG, "Can't release touches", ex)
        }
    }

    // ---- Screen capture ----

    override fun createMirror(width: Int, height: Int, surface: Surface?): String =
        if (surface == null) "ERROR: no surface" else mirrorDisplay.create(width, height, surface)

    override fun resizeMirror(width: Int, height: Int, surface: Surface?) {
        if (surface != null) mirrorDisplay.resize(width, height, surface)
    }

    override fun releaseMirror() {
        mirrorDisplay.release()
    }

    // ---- Accessibility service ----

    override fun enableAccessibilityService(flattenedComponent: String?): Boolean {
        flattenedComponent ?: return false
        return try {
            watchdog.ensureEnabled(flattenedComponent)
        } catch (ex: Exception) {
            Log.w(TAG, "Can't enable the accessibility service", ex)
            false
        }
    }

    override fun startAccessibilityWatchdog(flattenedComponent: String?, intervalMs: Long) {
        flattenedComponent ?: return
        watchdog.start(flattenedComponent, intervalMs)
    }

    override fun stopAccessibilityWatchdog() {
        watchdog.stop()
    }

    override fun getStatus(): String = "touch=$touchDescription"
}

private const val TAG = "ShizukuUserService"
