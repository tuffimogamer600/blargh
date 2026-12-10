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

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol

/**
 * Injects touches as Android input events, merged with the fingers of the user.
 *
 * Up to Android 13, the system drops the touch of the user when another input device starts a touch. To avoid that, the
 * events are sent as coming from the touchscreen itself, and they include the fingers of the user (followed by a
 * [RealTouchTracker] while a scenario runs): for the system, it is the same touch, with an additional finger.
 *
 * Experimental. Without the tracker (no scenario running, or it failed) it behaves like [SystemInputTouchInjector].
 */
internal class MergedTouchInjector private constructor(
    private val injectEvent: (InputEvent) -> Unit,
    private val deviceId: Int,
    private val touchscreen: EvdevTouchInjector.TouchDevice,
    val description: String,
) : TouchInjector {

    private class Pointer(val id: Int, var x: Int, var y: Int)

    /** The pointers we put down. */
    private val ours = LinkedHashMap<Int, Pointer>()
    private var ourDownTime: Long = 0L

    @Volatile private var tracker: RealTouchTracker? = null
    @Volatile private var screenInfo: IntArray? = null
    @Volatile private var slowCalls = 0
    @Volatile private var problem: String? = null
    private var lastMoveLogMs = 0L

    override val lastProblem: String?
        get() = problem

    override val isHealthy: Boolean
        get() = slowCalls < MAX_SLOW_CALLS && tracker?.isRunning != false

    override fun setActive(active: Boolean) {
        Log.i(TAG, "Following the fingers of the user: $active")
        if (!active) {
            val old = tracker
            tracker = null
            old?.close()
            return
        }
        if (tracker?.isRunning == true) return

        try {
            val created = RealTouchTracker.create(touchscreen)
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

                    try {
                        dispatch(MotionEvent.ACTION_POINTER_UP, key)
                    } finally {
                        ours.remove(key)
                    }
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

    /** Ids the fingers of the user don't have: Android gives the lowest free id to a new finger. Kept small. */
    private fun allocateId(): Int? {
        val realIds = tracker?.currentPointers().orEmpty().map { it.id }.toSet()
        return (MAX_OUR_ID downTo 0).firstOrNull { candidate ->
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
        ours.values.forEachIndexed { index, pointer ->
            fill(real.size + index, pointer.id, pointer.x.toFloat(), pointer.y.toFloat())
        }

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
        // With the fingers of the user, we are the touchscreen. Without them, we are another device, like the others.
        val event = MotionEvent.obtain(
            downTime, now, action, total, properties, coords,
            0, 0, 1f, 1f, if (follower != null) deviceId else 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )

        try {
            injectEvent(event)
        } finally {
            event.recycle()
        }

        // Moves are very frequent: log some of them only.
        if (pointerAction != MotionEvent.ACTION_MOVE || now - lastMoveLogMs > MOVE_LOG_INTERVAL_MS) {
            if (pointerAction == MotionEvent.ACTION_MOVE) lastMoveLogMs = now
            Log.d(
                TAG,
                "sent " + MotionEvent.actionToString(action) + " device=" + (if (follower != null) deviceId else 0) +
                        " user=[" + real.joinToString { "id${it.id}" } + "]" +
                        " ours=[" + ours.values.joinToString { "id${it.id}@${it.x},${it.y}" } + "]"
            )
        }

        // A system that takes ages to accept our events is a system we should leave alone.
        val tookMs = SystemClock.uptimeMillis() - now
        slowCalls = if (tookMs > SLOW_CALL_MS) slowCalls + 1 else 0
    }

    companion object {

        fun create(): Result<MergedTouchInjector> = runCatching {
            val send = SystemInput.createSender()
            val touchscreen = EvdevTouchInjector.findTouchscreen()
            val deviceId = SystemInput.findInputDeviceId(touchscreen.name)
                ?: error("Android doesn't list the touchscreen ${touchscreen.name}")

            MergedTouchInjector(
                send, deviceId, touchscreen,
                "system input events, merged with your own touches (follows ${touchscreen.path} while a scenario runs)",
            )
        }
    }
}

/** The highest pointer id we use. Small: some phones have touch code that doesn't expect big ids. */
private const val MAX_OUR_ID = 9
/** The most pointers a MotionEvent can have. */
private const val MAX_POINTERS = 16
private const val SLOW_CALL_MS = 1000L
private const val MOVE_LOG_INTERVAL_MS = 300L
private const val MAX_SLOW_CALLS = 3
private const val TAG = "MergedTouchInjector"
