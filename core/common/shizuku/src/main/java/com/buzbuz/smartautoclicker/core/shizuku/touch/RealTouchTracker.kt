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

import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuShell

/**
 * Follows the fingers of the user on the touchscreen, by reading the events of its input node (reading is allowed to
 * the shell, even when writing isn't).
 *
 * The pointer ids are assigned the way Android does it (lowest free id), so they are the ones the system gave to the
 * fingers: the touches we inject can then include the fingers of the user, and Android sees one consistent touch.
 */
internal class RealTouchTracker private constructor(
    private val device: EvdevTouchInjector.TouchDevice,
    private val process: Process,
) {

    class Pointer(val id: Int, val x: Float, val y: Float)

    class Snapshot(val pointers: List<Pointer>, val downTimeMs: Long)

    private class Slot {
        var inUse = false
        var trackingId = -1
        var x = 0
        var y = 0
    }

    private val eventSize: Int = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) 24 else 16
    private val timeSize: Int = eventSize - 8

    private val slots = Array(device.maxSlot + 1) { Slot() }
    private var currentSlot = 0
    private var idBits = 0
    private val idTracking = IntArray(MAX_POINTER_IDS) { -1 }

    @Volatile private var screenWidth = 0
    @Volatile private var screenHeight = 0
    @Volatile private var rotation = 0
    @Volatile private var running = true

    @Volatile var snapshot: Snapshot = Snapshot(emptyList(), 0L)
        private set

    val isRunning: Boolean
        get() = running

    /** The fingers of the user, empty if the tracking stopped. */
    fun currentPointers(): List<Pointer> = if (running) snapshot.pointers else emptyList()

    fun currentDownTimeMs(): Long = snapshot.downTimeMs

    fun setScreen(width: Int, height: Int, rotation: Int) {
        screenWidth = width
        screenHeight = height
        this.rotation = rotation
    }

    fun close() {
        running = false
        try { process.destroy() } catch (ex: Exception) { Log.w(TAG, "Can't stop the reader", ex) }
    }

    private fun start() {
        Thread({ readLoop() }, "klickr-touch-tracker").apply { isDaemon = true }.start()
    }

    private fun readLoop() {
        val input = process.inputStream
        val buffer = ByteArray(eventSize * 256)
        var filled = 0
        var received = 0L
        Log.i(TAG, "Following the touches on ${device.path} (${eventSize} bytes per event)")

        try {
            while (running) {
                val count = input.read(buffer, filled, buffer.size - filled)
                if (count < 0) break
                filled += count

                var offset = 0
                while (filled - offset >= eventSize) {
                    handleEvent(buffer, offset)
                    offset += eventSize
                    if (received++ == 0L) Log.i(TAG, "First event of the touchscreen received")
                }
                if (offset > 0) {
                    System.arraycopy(buffer, offset, buffer, 0, filled - offset)
                    filled -= offset
                }
            }
        } catch (ex: Exception) {
            if (running) Log.w(TAG, "The touch tracking stopped", ex)
        } finally {
            running = false
            Log.i(TAG, "Stopped following the touches, $received events were received")
        }
    }

    private fun handleEvent(b: ByteArray, offset: Int) {
        val base = offset + timeSize
        val type = (b[base].toInt() and 0xFF) or ((b[base + 1].toInt() and 0xFF) shl 8)
        val code = (b[base + 2].toInt() and 0xFF) or ((b[base + 3].toInt() and 0xFF) shl 8)
        val value = (b[base + 4].toInt() and 0xFF) or ((b[base + 5].toInt() and 0xFF) shl 8) or
                ((b[base + 6].toInt() and 0xFF) shl 16) or ((b[base + 7].toInt() and 0xFF) shl 24)

        when (type) {
            EV_ABS -> handleAbs(code, value)
            EV_SYN -> when (code) {
                SYN_REPORT -> commit()
                SYN_DROPPED -> reset()
            }
        }
    }

    private fun handleAbs(code: Int, value: Int) {
        when (code) {
            ABS_MT_SLOT -> currentSlot = value.coerceIn(0, slots.size - 1)

            ABS_MT_TRACKING_ID -> slots[currentSlot].apply {
                inUse = value >= 0
                trackingId = value
            }

            ABS_MT_POSITION_X -> slots[currentSlot].apply { x = value; markSeen(currentSlot) }
            ABS_MT_POSITION_Y -> slots[currentSlot].apply { y = value; markSeen(currentSlot) }
        }
    }

    /** A finger that was already down when the tracking started only sends its new positions. */
    private fun Slot.markSeen(slotIndex: Int) {
        if (!inUse && trackingId == -1) {
            inUse = true
            trackingId = UNKNOWN_TRACKING_ID_BASE + slotIndex
        }
    }

    private fun reset() {
        slots.forEach { it.inUse = false; it.trackingId = -1 }
        idBits = 0
        commit()
    }

    /** What Android does at the end of each frame of events: give an id to each finger, then publish them. */
    private fun commit() {
        val pointers = ArrayList<Pointer>(slots.size)
        var newBits = 0

        for (slot in slots) {
            if (!slot.inUse) continue

            var id = -1
            var bits = idBits
            while (bits != 0) {
                val candidate = Integer.numberOfTrailingZeros(bits)
                bits = bits and (bits - 1)
                if (idTracking[candidate] == slot.trackingId) id = candidate
            }
            if (id < 0 && idBits != -1) {
                id = Integer.numberOfTrailingZeros(idBits.inv())
                idBits = idBits or (1 shl id)
                idTracking[id] = slot.trackingId
            }
            if (id < 0) continue

            newBits = newBits or (1 shl id)
            pointers += toScreen(id, slot.x, slot.y)
        }
        idBits = newBits

        val previous = snapshot
        val downTime = if (previous.pointers.isEmpty() && pointers.isNotEmpty()) SystemClock.uptimeMillis()
        else previous.downTimeMs
        snapshot = Snapshot(pointers, downTime)

        // Only log when fingers come or go, not for every move.
        if (previous.pointers.map { it.id } != pointers.map { it.id }) {
            Log.i(TAG, "Fingers of the user: " + pointers.joinToString { "id${it.id}@${it.x.toInt()},${it.y.toInt()}" })
        }
    }

    /** Convert raw touchscreen coordinates to screen pixels, like Android does for the rotation of the display. */
    private fun toScreen(id: Int, rawX: Int, rawY: Int): Pointer {
        val fx = ((rawX - device.minX).toFloat() / (device.maxX - device.minX).coerceAtLeast(1)).coerceIn(0f, 1f)
        val fy = ((rawY - device.minY).toFloat() / (device.maxY - device.minY).coerceAtLeast(1)).coerceIn(0f, 1f)

        val nx: Float
        val ny: Float
        when (rotation) {
            1 -> { nx = fy; ny = 1f - fx }
            2 -> { nx = 1f - fx; ny = 1f - fy }
            3 -> { nx = 1f - fy; ny = fx }
            else -> { nx = fx; ny = fy }
        }

        return Pointer(id, nx * screenWidth, ny * screenHeight)
    }

    companion object {

        /** Start following the touchscreen. */
        fun create(device: EvdevTouchInjector.TouchDevice): RealTouchTracker {
            val process = ShizukuShell.spawn("sh", "-c", "exec cat ${device.path}")

            try {
                Thread.sleep(START_CHECK_MS)

                // Shizuku's remote process throws an IllegalStateException (not the usual exception) while it is running.
                val exited = try { process.exitValue(); true } catch (ignored: RuntimeException) { false }
                if (exited) {
                    val reason = process.errorStream.bufferedReader().use { it.readText() }.trim()
                    error("can't read ${device.path}: $reason")
                }
            } catch (ex: Exception) {
                try { process.destroy() } catch (ignored: Exception) { /* Nothing to do */ }
                throw ex
            }

            return RealTouchTracker(device, process).also { it.start() }
        }
    }
}

private const val EV_SYN = 0x00
private const val EV_ABS = 0x03
private const val SYN_REPORT = 0
private const val SYN_DROPPED = 3
private const val ABS_MT_SLOT = 0x2f
private const val ABS_MT_POSITION_X = 0x35
private const val ABS_MT_POSITION_Y = 0x36
private const val ABS_MT_TRACKING_ID = 0x39

private const val MAX_POINTER_IDS = 32
private const val UNKNOWN_TRACKING_ID_BASE = 0x10000
private const val START_CHECK_MS = 250L
private const val TAG = "RealTouchTracker"
