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
 * The events come from a virtual device, not from the touchscreen. Depending on the Android version, the system might
 * not accept them while the user has a finger down: [EvdevTouchInjector] should be preferred for that.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal class SystemInputTouchInjector private constructor(
    private val injectEvent: (InputEvent) -> Unit,
) : TouchInjector {

    private class Pointer(val id: Int, var x: Int, var y: Int)

    private val pointers = LinkedHashMap<Int, Pointer>()
    private var downTime: Long = 0L

    @Synchronized
    override fun setScreen(width: Int, height: Int, rotation: Int) {
        // Events are expressed in screen pixels of the current rotation, nothing to convert.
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
                    val existing = pointers[key]
                    if (existing != null) {
                        existing.x = x
                        existing.y = y
                        moved = true
                    } else {
                        val id = (0 until MAX_POINTERS).firstOrNull { candidate -> pointers.values.none { it.id == candidate } }
                            ?: continue
                        val now = SystemClock.uptimeMillis()
                        if (moved) { inject(MotionEvent.ACTION_MOVE, 0, now); moved = false }

                        pointers[key] = Pointer(id, x, y)
                        if (pointers.size == 1) {
                            downTime = now
                            inject(MotionEvent.ACTION_DOWN, 0, now)
                        } else {
                            inject(pointerAction(MotionEvent.ACTION_POINTER_DOWN, pointers.size - 1), 0, now)
                        }
                    }
                }

                TouchProtocol.ACTION_MOVE -> pointers[key]?.let { pointer ->
                    if (pointer.x != x || pointer.y != y) {
                        pointer.x = x
                        pointer.y = y
                        moved = true
                    }
                }

                TouchProtocol.ACTION_UP -> {
                    val index = pointers.keys.indexOf(key)
                    if (index < 0) continue

                    val now = SystemClock.uptimeMillis()
                    if (moved) { inject(MotionEvent.ACTION_MOVE, 0, now); moved = false }

                    if (pointers.size == 1) inject(MotionEvent.ACTION_UP, 0, now)
                    else inject(pointerAction(MotionEvent.ACTION_POINTER_UP, index), 0, now)
                    pointers.remove(key)
                }
            }
        }

        if (moved && pointers.isNotEmpty()) inject(MotionEvent.ACTION_MOVE, 0, SystemClock.uptimeMillis())
    }

    @Synchronized
    override fun releaseAll() {
        while (pointers.isNotEmpty()) {
            val now = SystemClock.uptimeMillis()
            if (pointers.size == 1) {
                inject(MotionEvent.ACTION_UP, 0, now)
                pointers.clear()
            } else {
                inject(pointerAction(MotionEvent.ACTION_POINTER_UP, 0), 0, now)
                pointers.remove(pointers.keys.first())
            }
        }
    }

    override fun close() {
        try { releaseAll() } catch (ex: Exception) { Log.w(TAG, "Can't release pointers on close", ex) }
    }

    private fun pointerAction(action: Int, index: Int): Int =
        action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    private fun inject(action: Int, flags: Int, eventTime: Long) {
        val count = pointers.size
        if (count == 0) return

        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        pointers.values.forEachIndexed { index, pointer ->
            properties[index].id = pointer.id
            properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[index].x = pointer.x.toFloat()
            coords[index].y = pointer.y.toFloat()
            coords[index].pressure = 1f
            coords[index].size = 1f
        }

        val event = MotionEvent.obtain(
            downTime, eventTime, action, count, properties, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags,
        )
        try {
            injectEvent(event)
        } finally {
            event.recycle()
        }
    }

    companion object {

        fun create(): Result<SystemInputTouchInjector> = runCatching {
            // IInputManager is not part of the SDK: let the reflection access it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("L")

            val binder = SystemServiceHelper.getSystemService("input") ?: error("input service not found")
            val wrapped = ShizukuBinderWrapper(binder)

            val interfaceClass = Class.forName("android.hardware.input.IInputManager")
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val manager = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: error("can't wrap the input service")
            val inject = interfaceClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)

            SystemInputTouchInjector { event -> inject.invoke(manager, event, INJECT_MODE_ASYNC) }
        }
    }
}

private const val MAX_POINTERS = 10
private const val INJECT_MODE_ASYNC = 0
private const val TAG = "SystemInputInjector"
