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
package com.buzbuz.smartautoclicker.core.shizuku.touch

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Injects touches as Android input events, through InputManager.injectInputEvent (what the `input` command does).
 * The calls are made from the app, but executed by the system as the shell user (Shizuku binder wrapper).
 *
 * Up to Android 13, the system drops the touch of the user when another input device starts a touch. To avoid that,
 * the events are sent as coming from the touchscreen itself, and they include the fingers of the user (followed by a
 * [RealTouchTracker]): for the system, it is the same touch, with an additional finger.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal class SystemInputTouchInjector private constructor(
    private val injectEvent: (InputEvent) -> Unit,
    private val deviceId: Int,
    /** The touchscreen to follow while a scenario runs, null to not follow the fingers of the user. */
    private val mergeDevice: EvdevTouchInjector.TouchDevice?,
    val description: String,
) : TouchInjector {

    private class Pointer(val id: Int, var x: Int, var y: Int)

    /** The pointers we put down. */
    private val ours = LinkedHashMap<Int, Pointer>()
    private var ourDownTime: Long = 0L

    /** Only runs while a scenario runs: there is no need to read the touches of the user the rest of the time. */
    @Volatile private var tracker: RealTouchTracker? = null
    @Volatile private var screenInfo: IntArray? = null
    @Volatile private var slowCalls = 0
    @Volatile private var problem: String? = null

    override val lastProblem: String?
        get() = problem

    override val isHealthy: Boolean
        get() = slowCalls < MAX_SLOW_CALLS && tracker?.isRunning != false

    override fun setActive(active: Boolean) {
        if (mergeDevice == null) return

        if (!active) {
            val old = tracker
            tracker = null
            old?.close()
            return
        }
        if (tracker?.isRunning == true) return

        try {
            val created = RealTouchTracker.create(mergeDevice)
            screenInfo?.let { created.setScreen(it[0], it[1], it[2]) }

            val old = tracker
            tracker = created
            old?.close()
            problem = null
        } catch (ex: Exception) {
            Log.w(TAG, "Can't follow the touches of the user", ex)
            tracker = null
            problem = "can't follow your touches (" + ex.javaClass.simpleName + (ex.message?.let { ": $it" } ?: "") +
                    "): your own touch can be cut while it taps"
        }
    }

    @Synchronized
    override fun setScreen(width: Int, height: Int, rotation: Int) {
        screenInfo = intArrayOf(width, height, rotation)
        tracker?.setScreen(width, height, rotation)
    }

    @Synchronized
    override fun apply(events: IntArray) {
        var moved = false

        var i = 0
        while (i + TouchProtocol.EVENT_SIZE <= events.size) {
            val key = events[i]
            val action = events[i + 1]
            val x = events[i + 2]
            val y = events[i + 3]
            i += TouchProtocol.EVENT_SIZE

            when (action) {
                TouchProtocol.ACTION_DOWN -> {
                    val existing = ours[key]
                    if (existing != null) {
                        existing.x = x
                        existing.y = y
                        moved = true
                    } else {
                        val id = allocateId() ?: continue
                        if (moved) { dispatch(MotionEvent.ACTION_MOVE, null); moved = false }

                        ours[key] = Pointer(id, x, y)
                        if (ours.size == 1) ourDownTime = SystemClock.uptimeMillis()
                        dispatch(MotionEvent.ACTION_POINTER_DOWN, key)
                    }
                }

                TouchProtocol.ACTION_MOVE -> ours[key]?.let { pointer ->
                    if (pointer.x != x || pointer.y != y) {
                        pointer.x = x
                        pointer.y = y
                        moved = true
                    }
                }

                TouchProtocol.ACTION_UP -> {
                    if (!ours.containsKey(key)) continue
                    if (moved) { dispatch(MotionEvent.ACTION_MOVE, null); moved = false }

                    dispatch(MotionEvent.ACTION_POINTER_UP, key)
                    ours.remove(key)
                }
            }
        }

        if (moved && ours.isNotEmpty()) dispatch(MotionEvent.ACTION_MOVE, null)
    }

    @Synchronized
    override fun releaseAll() {
        for (key in ours.keys.toList()) {
            try {
                dispatch(MotionEvent.ACTION_POINTER_UP, key)
            } finally {
                // Whatever happens, we must not think a pointer is still down.
                ours.remove(key)
            }
        }
    }

    override fun close() {
        try { releaseAll() } catch (ex: Exception) { Log.w(TAG, "Can't release pointers on close", ex) }
        setActive(false)
    }

    /** Ids the fingers of the user can't have: Android gives the lowest free id to a new finger. */
    private fun allocateId(): Int? {
        val realIds = tracker?.currentPointers().orEmpty().map { it.id }.toSet()
        return (MAX_POINTER_ID downTo 0).firstOrNull { candidate ->
            candidate !in realIds && ours.values.none { it.id == candidate }
        }
    }

    /**
     * Send the state of every finger: the ones of the user, then ours.
     * @param pointerAction ACTION_MOVE, or ACTION_POINTER_DOWN / ACTION_POINTER_UP for the pointer [changedKey]
     */
    private fun dispatch(pointerAction: Int, changedKey: Int?) {
        val follower = tracker
        val real = follower?.currentPointers().orEmpty()
        val total = real.size + ours.size
        if (total == 0 || total > MAX_POINTERS) return

        val properties = Array(total) { MotionEvent.PointerProperties() }
        val coords = Array(total) { MotionEvent.PointerCoords() }

        fun fill(index: Int, id: Int, x: Float, y: Float) {
            properties[index].id = id
            properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[index].x = x
            coords[index].y = y
            coords[index].pressure = 1f
            coords[index].size = 1f
        }

        real.forEachIndexed { index, pointer -> fill(index, pointer.id, pointer.x, pointer.y) }
        ours.values.forEachIndexed { index, pointer -> fill(real.size + index, pointer.id, pointer.x.toFloat(), pointer.y.toFloat()) }

        val now = SystemClock.uptimeMillis()
        val action = when (pointerAction) {
            MotionEvent.ACTION_MOVE -> MotionEvent.ACTION_MOVE

            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                val isDown = pointerAction == MotionEvent.ACTION_POINTER_DOWN
                if (total == 1) {
                    if (isDown) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP
                } else {
                    val index = real.size + ours.keys.indexOf(changedKey)
                    pointerAction or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                }
            }

            else -> return
        }

        val downTime = if (real.isNotEmpty()) follower?.currentDownTimeMs() ?: now else ourDownTime
        val event = MotionEvent.obtain(
            downTime, now, action, total, properties, coords,
            0, 0, 1f, 1f, deviceId, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )

        try {
            injectEvent(event)
        } finally {
            event.recycle()
        }

        // A system that takes ages to accept our events is a system we should leave alone.
        val tookMs = SystemClock.uptimeMillis() - now
        slowCalls = if (tookMs > SLOW_CALL_MS) slowCalls + 1 else 0
    }

    companion object {

        /** @param merge true to follow the fingers of the user and send them along with ours (experimental). */
        fun create(merge: Boolean): Result<SystemInputTouchInjector> = runCatching {
            // IInputManager is not part of the SDK: let the reflection access it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("L")

            val binder = SystemServiceHelper.getSystemService("input") ?: error("input service not found")
            val wrapped = ShizukuBinderWrapper(binder)

            val interfaceClass = Class.forName("android.hardware.input.IInputManager")
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val manager = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: error("can't wrap the input service")
            val inject = interfaceClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val send: (InputEvent) -> Unit = { event -> inject.invoke(manager, event, INJECT_MODE_ASYNC) }

            // Follow the fingers of the user (while a scenario runs), to send them along with ours.
            var mergeDevice: EvdevTouchInjector.TouchDevice? = null
            var deviceId = 0
            val description: String = if (!merge) {
                "system input events, your own touches are not followed (they can be cut while it taps)"
            } else try {
                val device = EvdevTouchInjector.findTouchscreen()
                deviceId = findInputDeviceId(device.name) ?: error("Android doesn't list the touchscreen ${device.name}")
                mergeDevice = device
                "system input events, merged with your own touches (follows ${device.path} while a scenario runs)"
            } catch (ex: Exception) {
                Log.w(TAG, "Can't follow the touches of the user", ex)
                deviceId = 0
                "system input events, NOT merged with your touches (${ex.message}): your own touch can be cut"
            }

            SystemInputTouchInjector(send, deviceId, mergeDevice, description)
        }

        private fun findInputDeviceId(name: String): Int? {
            val devices = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }

            return (devices.firstOrNull { it.name == name }
                ?: devices.firstOrNull { it.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) })?.id
        }
    }
}

private const val MAX_POINTER_ID = 30
/** The most pointers a MotionEvent can have. */
private const val MAX_POINTERS = 16
private const val SLOW_CALL_MS = 1000L
private const val MAX_SLOW_CALLS = 3
private const val INJECT_MODE_ASYNC = 0
private const val TAG = "SystemInputInjector"
