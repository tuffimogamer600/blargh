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
package com.buzbuz.smartautoclicker.core.common.actions.gesture

import android.graphics.Point
import android.os.SystemClock
import android.util.Log

import com.buzbuz.smartautoclicker.core.common.actions.model.BuiltGesture
import com.buzbuz.smartautoclicker.core.common.actions.model.ResolvedFinger
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuBridge
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors


/**
 * Plays the fingers of a gesture through Shizuku, as touches on the screen.
 *
 * Unlike the accessibility service gestures, those touches are not intercepted nor cancelled when the user touches the
 * screen at the same time: a joystick can be used while the autoclicker clicks.
 *
 * The fingers are sampled on their timeline and sent to the shell service frame by frame. A finger holding its pointer
 * after the gesture is simply left down, the next gestures carry it along.
 */
internal class ShizukuGesturePlayer {

    private class HeldTouch(val key: Int, var position: Point)

    private val dispatcher = Executors
        .newSingleThreadExecutor { runnable -> Thread(runnable, "klickr-shizuku-touch").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    /** Pointer keys must never be reused while a pointer is down, the service maps them to multitouch slots. */
    private var nextKey: Int = 0
    @Volatile
    private var held: HeldTouch? = null

    val hasPointers: Boolean
        get() = held != null

    /**
     * Play the gesture, returns once its last finger is up (or held).
     * @return true if the gesture has been played, false if it can't be played.
     */
    suspend fun play(gesture: BuiltGesture): Boolean {
        val fingers = gesture.fingers
        if (fingers.isEmpty()) return false

        return withContext(dispatcher) {
            ShizukuBridge.syncScreen()
            playFingers(fingers, gesture.heldPointer != null)
        }
    }

    private suspend fun playFingers(fingers: List<ResolvedFinger>, keepsHold: Boolean): Boolean {
        val tookOver = fingers.any { finger -> finger.heldAfterRelease }
        if (tookOver) releaseHeld()

        val keys = IntArray(fingers.size) { nextKey++ }
        val states = Array(fingers.size) { FingerState.WAITING }
        val lastPositions = arrayOfNulls<Point>(fingers.size)
        val gestureEndMs = fingers.maxOf { finger -> finger.upMs }

        var completed = false
        try {
            val startMs = SystemClock.uptimeMillis()

            while (true) {
                val elapsedMs = SystemClock.uptimeMillis() - startMs
                val events = IntArray(fingers.size * TouchProtocol.EVENT_SIZE)
                var count = 0

                fun add(finger: Int, action: Int, position: Point) {
                    events[count++] = keys[finger]
                    events[count++] = action
                    events[count++] = position.x
                    events[count++] = position.y
                    lastPositions[finger] = position
                }

                for ((index, finger) in fingers.withIndex()) {
                    when (states[index]) {
                        FingerState.WAITING -> if (elapsedMs >= finger.downMs) {
                            add(index, TouchProtocol.ACTION_DOWN, finger.positionAt(elapsedMs))
                            states[index] = FingerState.DOWN
                        }

                        FingerState.DOWN -> if (elapsedMs >= finger.upMs) {
                            val endPosition = finger.segments.last().to
                            if (finger.heldAfterRelease) {
                                if (lastPositions[index] != endPosition) add(index, TouchProtocol.ACTION_MOVE, endPosition)
                                states[index] = FingerState.HELD
                            } else {
                                add(index, TouchProtocol.ACTION_UP, endPosition)
                                states[index] = FingerState.DONE
                            }
                        } else {
                            val position = finger.positionAt(elapsedMs)
                            if (position != lastPositions[index]) add(index, TouchProtocol.ACTION_MOVE, position)
                        }

                        FingerState.HELD, FingerState.DONE -> Unit
                    }
                }

                if (count > 0) ShizukuBridge.touch(events.copyOf(count))

                if (elapsedMs >= gestureEndMs && states.none { it == FingerState.WAITING || it == FingerState.DOWN }) break

                // Sleep until the next thing to do: a finger going down or up, or the next position of a moving
                // finger. A tap is not stretched to a whole frame, it lasts as long as its configured duration.
                var nextMs = gestureEndMs
                for ((index, finger) in fingers.withIndex()) {
                    when (states[index]) {
                        FingerState.WAITING -> nextMs = minOf(nextMs, finger.downMs)
                        FingerState.DOWN -> {
                            nextMs = minOf(nextMs, finger.upMs)
                            val segment = finger.segmentAt(elapsedMs)
                            if (segment != null) {
                                nextMs = if (segment.from != segment.to) minOf(nextMs, elapsedMs + FRAME_INTERVAL_MS)
                                else minOf(nextMs, segment.endMs)
                            }
                        }
                        FingerState.HELD, FingerState.DONE -> Unit
                    }
                }

                val wakeUpMs = maxOf(nextMs, elapsedMs + 1)
                delay((startMs + wakeUpMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            }

            val heldIndex = states.indexOfFirst { it == FingerState.HELD }
            if (heldIndex >= 0) {
                if (keepsHold) held = HeldTouch(keys[heldIndex], lastPositions[heldIndex] ?: Point())
                else sendUp(keys[heldIndex], lastPositions[heldIndex] ?: Point())
            } else if (!keepsHold) {
                releaseHeld()
            }

            completed = true
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: RuntimeException) {
            Log.w(TAG, "Can't play the gesture", ex)
            return false
        } finally {
            if (!completed) {
                held = null
                ShizukuBridge.releaseAllTouches()
            }
        }
    }

    /** Lift the pointer held by a previous gesture, if any. */
    fun releaseHeld() {
        val touch = held ?: return
        held = null
        sendUp(touch.key, touch.position)
    }

    /**
     * Lift everything this player has put down.
     * @return true if there was something down.
     */
    fun releaseAll(): Boolean {
        val hadPointers = held != null
        held = null
        // Called from the main thread: lifting the touches can wait for the system, the main thread can't.
        ShizukuBridge.releaseAllTouchesAsync()
        return hadPointers
    }

    private fun sendUp(key: Int, position: Point) {
        ShizukuBridge.touch(intArrayOf(key, TouchProtocol.ACTION_UP, position.x, position.y))
    }

    private fun ResolvedFinger.positionAt(timeMs: Long): Point {
        val segment = segmentAt(timeMs)
            ?: return if (timeMs < downMs) segments.first().from else segments.last().to
        return segment.positionAt(timeMs)
    }

    private enum class FingerState { WAITING, DOWN, HELD, DONE }
}

/** Time between two positions of a moving finger. */
private const val FRAME_INTERVAL_MS = 8L
private const val TAG = "ShizukuGesturePlayer"
