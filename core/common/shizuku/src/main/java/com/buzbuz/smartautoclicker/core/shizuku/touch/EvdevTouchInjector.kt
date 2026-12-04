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
import android.util.Log
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuShell
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Injects touches by writing multitouch (protocol B) events straight into the touchscreen input node, the same thing
 * the `sendevent` command does. The events are written by a `cat` process running as the shell user, which is the
 * only one allowed to open the node.
 *
 * For Android, those events come from the real touchscreen: they are merged with the touches of the user into one
 * consistent stream, instead of being a second virtual device competing with the user.
 *
 * The injected fingers use the highest multitouch slots, the user fingers use the lowest ones.
 */
internal class EvdevTouchInjector private constructor(
    private val device: TouchDevice,
    private val output: OutputStream,
    private val writer: Process,
) : TouchInjector {

    /** What we know about the touchscreen input node. */
    internal data class TouchDevice(
        val path: String,
        val name: String,
        val minX: Int, val maxX: Int,
        val minY: Int, val maxY: Int,
        val maxSlot: Int,
        val maxTrackingId: Int,
        val maxPressure: Int,
        val maxTouchMajor: Int,
        val hasBtnTouch: Boolean,
    )

    private class Pointer(val slot: Int, var x: Int, var y: Int)

    private val is64Bit: Boolean = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
    private val eventSize: Int = if (is64Bit) EVENT_SIZE_64 else EVENT_SIZE_32

    private val pointers = LinkedHashMap<Int, Pointer>()
    private var nextTrackingId: Int = 0

    private var screenWidth: Int = 0
    private var screenHeight: Int = 0
    private var rotation: Int = 0

    private var buffer: ByteBuffer = ByteBuffer.allocate(eventSize * 64).order(ByteOrder.LITTLE_ENDIAN)

    val description: String
        get() = "raw touchscreen ${device.path} (${device.name}, x ${device.minX}..${device.maxX}, " +
                "y ${device.minY}..${device.maxY}, slots ${device.maxSlot + 1})"

    @Synchronized
    override fun setScreen(width: Int, height: Int, rotation: Int) {
        screenWidth = width
        screenHeight = height
        this.rotation = rotation
    }

    @Synchronized
    override fun apply(events: IntArray) {
        if (screenWidth <= 0 || screenHeight <= 0) return

        buffer.clear()

        var i = 0
        while (i + TouchProtocol.EVENT_SIZE <= events.size) {
            val key = events[i]
            val action = events[i + 1]
            val x = events[i + 2]
            val y = events[i + 3]
            i += TouchProtocol.EVENT_SIZE

            when (action) {
                TouchProtocol.ACTION_DOWN -> pointerDown(key, x, y)
                TouchProtocol.ACTION_MOVE -> pointerMove(key, x, y)
                TouchProtocol.ACTION_UP -> pointerUp(key)
            }
        }

        // Android treats every pointer as hovering while BTN_TOUCH is 0. It must be 1 as long as one of our pointers is
        // down (the kernel ignores the write if the touchscreen already set it), but we must NEVER write a 0 ourselves:
        // it would turn the finger of the user, if it is down, into a hovering one and cancel his drag.
        if (pointers.isNotEmpty() && device.hasBtnTouch) put(EV_KEY, BTN_TOUCH, 1)

        put(EV_SYN, SYN_REPORT, 0)
        flush()
    }

    @Synchronized
    override fun releaseAll() {
        if (pointers.isEmpty()) return

        buffer.clear()
        pointers.values.forEach { pointer ->
            put(EV_ABS, ABS_MT_SLOT, pointer.slot)
            put(EV_ABS, ABS_MT_TRACKING_ID, -1)
        }
        pointers.clear()
        put(EV_SYN, SYN_REPORT, 0)
        flush()
    }

    @Synchronized
    override fun close() {
        try { releaseAll() } catch (ex: Exception) { Log.w(TAG, "Can't release pointers on close", ex) }
        try { output.close() } catch (ignored: Exception) { /* Nothing to do */ }
    }

    private fun pointerDown(key: Int, x: Int, y: Int) {
        pointers[key]?.let {
            // Already down, a down for a known pointer is a move.
            pointerMove(key, x, y)
            return
        }

        val slot = allocateSlot() ?: run {
            Log.w(TAG, "No free multitouch slot for pointer $key")
            return
        }

        val wasEmpty = pointers.isEmpty()
        pointers[key] = Pointer(slot, x, y)

        if (wasEmpty && device.hasBtnTouch) put(EV_KEY, BTN_TOUCH, 1)
        put(EV_ABS, ABS_MT_SLOT, slot)
        put(EV_ABS, ABS_MT_TRACKING_ID, newTrackingId())
        putPosition(x, y)
        if (device.maxPressure > 0) put(EV_ABS, ABS_MT_PRESSURE, (device.maxPressure / 2).coerceAtLeast(1))
        if (device.maxTouchMajor > 0) put(EV_ABS, ABS_MT_TOUCH_MAJOR, (device.maxTouchMajor / 8).coerceAtLeast(1))
    }

    private fun pointerMove(key: Int, x: Int, y: Int) {
        val pointer = pointers[key] ?: return
        if (pointer.x == x && pointer.y == y) return

        pointer.x = x
        pointer.y = y
        put(EV_ABS, ABS_MT_SLOT, pointer.slot)
        putPosition(x, y)
    }

    private fun pointerUp(key: Int) {
        val pointer = pointers.remove(key) ?: return

        put(EV_ABS, ABS_MT_SLOT, pointer.slot)
        put(EV_ABS, ABS_MT_TRACKING_ID, -1)
    }

    private fun allocateSlot(): Int? {
        val used = pointers.values.map { it.slot }.toSet()
        for (slot in device.maxSlot downTo lowestInjectedSlot()) {
            if (slot !in used) return slot
        }
        return null
    }

    /** The injected fingers only use the top slots of the device, the lowest ones are left to the user. */
    private fun lowestInjectedSlot(): Int = (device.maxSlot - MAX_INJECTED_SLOTS + 1).coerceAtLeast(0)

    /** Lift anything a previous (killed) service might have left down on our slots. */
    private fun cleanupSlots() {
        buffer.clear()
        for (slot in device.maxSlot downTo lowestInjectedSlot()) {
            put(EV_ABS, ABS_MT_SLOT, slot)
            put(EV_ABS, ABS_MT_TRACKING_ID, -1)
        }
        put(EV_SYN, SYN_REPORT, 0)
        flush()
    }

    private fun newTrackingId(): Int {
        // Stay away from the ids of the driver, it counts from 0.
        val base = device.maxTrackingId / 2
        val id = base + nextTrackingId
        nextTrackingId = (nextTrackingId + 1) % (device.maxTrackingId - base).coerceAtLeast(1)
        return id
    }

    /** Convert a screen position (in the current rotation) to the raw coordinates of the panel, like InputReader. */
    private fun putPosition(x: Int, y: Int) {
        val rangeX = (device.maxX - device.minX).toDouble()
        val rangeY = (device.maxY - device.minY).toDouble()
        val nx = (x.toDouble() / screenWidth).coerceIn(0.0, 1.0)
        val ny = (y.toDouble() / screenHeight).coerceIn(0.0, 1.0)

        val rawX: Double
        val rawY: Double
        when (rotation) {
            ROTATION_90 -> { rawX = device.maxX - ny * rangeX; rawY = device.minY + nx * rangeY }
            ROTATION_180 -> { rawX = device.maxX - nx * rangeX; rawY = device.maxY - ny * rangeY }
            ROTATION_270 -> { rawX = device.minX + ny * rangeX; rawY = device.maxY - nx * rangeY }
            else -> { rawX = device.minX + nx * rangeX; rawY = device.minY + ny * rangeY }
        }

        put(EV_ABS, ABS_MT_POSITION_X, rawX.toInt().coerceIn(device.minX, device.maxX))
        put(EV_ABS, ABS_MT_POSITION_Y, rawY.toInt().coerceIn(device.minY, device.maxY))
    }

    private fun put(type: Int, code: Int, value: Int) {
        if (buffer.remaining() < eventSize) {
            buffer = ByteBuffer.allocate(buffer.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                buffer.flip()
                put(buffer)
            }
        }

        // struct input_event: timeval (ignored by the kernel), u16 type, u16 code, s32 value.
        if (is64Bit) { buffer.putLong(0L); buffer.putLong(0L) } else { buffer.putInt(0); buffer.putInt(0) }
        buffer.putShort(type.toShort())
        buffer.putShort(code.toShort())
        buffer.putInt(value)
    }

    /** One write for the whole frame, so the events of a frame stay contiguous. */
    private fun flush() {
        buffer.flip()
        output.write(buffer.array(), 0, buffer.limit())
        output.flush()
    }

    companion object {

        /**
         * Find the touchscreen and open it.
         * @return the injector, or a description of why it can't be used.
         */
        /** Find the multitouch touchscreen. Reading its node is allowed to the shell, writing to it might not be. */
        fun findTouchscreen(): TouchDevice {
            val devices = parseDevices(ShizukuShell.exec("getevent -lp"))
            val parsed = devices.firstOrNull { it.isDirect } ?: devices.firstOrNull()
                ?: error("no multitouch (protocol B) touchscreen found")
            return parsed.toTouchDevice()
        }

        fun create(): Result<EvdevTouchInjector> = runCatching {
            val device = findTouchscreen()

            // cat copies what we write to its input into the node, like sendevent does. The node can be opened in
            // several ways (sendevent opens it for reading and writing, without creating it): some devices only
            // allow some of them.
            val attempts = listOf(
                "exec cat > ${device.path}",
                "exec 3<>${device.path}; exec cat >&3",
            )

            val errors = mutableListOf<String>()
            for (command in attempts) {
                val writer = ShizukuShell.spawn("sh", "-c", command)
                Thread.sleep(WRITER_START_CHECK_MS)

                if (writer.isRunning()) {
                    return@runCatching EvdevTouchInjector(device, writer.outputStream, writer).also { it.cleanupSlots() }
                }

                val reason = writer.errorStream.bufferedReader().use { it.readText() }.trim()
                errors += "[$command] $reason"
            }

            if (errors.all { it.contains("Permission denied") }) {
                error(
                    "the phone doesn't let the shell write to ${device.path} (SELinux policy, Permission denied): " +
                            "it needs root"
                )
            }
            error("can't write to ${device.path}: ${errors.joinToString(" ")}")
        }

        /** Shizuku's remote process throws an IllegalStateException (not the usual exception) while it is running. */
        private fun Process.isRunning(): Boolean =
            try { exitValue(); false } catch (ignored: RuntimeException) { true }

        private data class ParsedDevice(
            var path: String = "",
            var name: String = "",
            var isDirect: Boolean = false,
            val axes: MutableMap<Int, IntArray> = mutableMapOf(), // code -> [min, max]
            var hasBtnTouch: Boolean = false,
        ) {
            fun toTouchDevice(): TouchDevice {
                val x = axes.getValue(ABS_MT_POSITION_X)
                val y = axes.getValue(ABS_MT_POSITION_Y)
                val slot = axes.getValue(ABS_MT_SLOT)
                return TouchDevice(
                    path = path, name = name,
                    minX = x[0], maxX = x[1], minY = y[0], maxY = y[1],
                    maxSlot = slot[1],
                    maxTrackingId = axes[ABS_MT_TRACKING_ID]?.get(1) ?: 65535,
                    maxPressure = axes[ABS_MT_PRESSURE]?.get(1) ?: 0,
                    maxTouchMajor = axes[ABS_MT_TOUCH_MAJOR]?.get(1) ?: 0,
                    hasBtnTouch = hasBtnTouch,
                )
            }

            val isMultitouch: Boolean
                get() = ABS_MT_POSITION_X in axes && ABS_MT_POSITION_Y in axes && ABS_MT_SLOT in axes
        }

        private val DEVICE_REGEX = Regex("""add device \d+:\s*(\S+)""")
        private val NAME_REGEX = Regex("""name:\s*"(.*)"""")
        private val AXIS_REGEX = Regex("""(ABS_MT_[A-Z_]+|00[0-9a-fA-F]{2})\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""")

        private val AXIS_BY_LABEL = mapOf(
            "ABS_MT_SLOT" to ABS_MT_SLOT,
            "ABS_MT_TOUCH_MAJOR" to ABS_MT_TOUCH_MAJOR,
            "ABS_MT_POSITION_X" to ABS_MT_POSITION_X,
            "ABS_MT_POSITION_Y" to ABS_MT_POSITION_Y,
            "ABS_MT_TRACKING_ID" to ABS_MT_TRACKING_ID,
            "ABS_MT_PRESSURE" to ABS_MT_PRESSURE,
        )

        private fun parseDevices(output: String): List<ParsedDevice> {
            val result = mutableListOf<ParsedDevice>()
            var current: ParsedDevice? = null

            fun commit() {
                current?.takeIf { it.isMultitouch }?.let(result::add)
                current = null
            }

            output.lineSequence().forEach { line ->
                DEVICE_REGEX.find(line)?.let { match ->
                    commit()
                    current = ParsedDevice(path = match.groupValues[1])
                    return@forEach
                }

                val device = current ?: return@forEach
                NAME_REGEX.find(line)?.let { device.name = it.groupValues[1] }
                if (line.contains("INPUT_PROP_DIRECT")) device.isDirect = true
                if (line.contains("BTN_TOUCH") || Regex("""\b014a\b""").containsMatchIn(line)) device.hasBtnTouch = true

                AXIS_REGEX.find(line)?.let { match ->
                    val label = match.groupValues[1]
                    val code = AXIS_BY_LABEL[label] ?: label.toIntOrNull(16)
                    if (code != null) device.axes[code] = intArrayOf(match.groupValues[2].toInt(), match.groupValues[3].toInt())
                }
            }
            commit()

            return result
        }
    }
}

private const val WRITER_START_CHECK_MS = 250L
private const val MAX_INJECTED_SLOTS = 6
private const val EVENT_SIZE_64 = 24
private const val EVENT_SIZE_32 = 16

private const val EV_SYN = 0x00
private const val EV_KEY = 0x01
private const val EV_ABS = 0x03
private const val SYN_REPORT = 0
private const val BTN_TOUCH = 0x14a
private const val ABS_MT_SLOT = 0x2f
private const val ABS_MT_TOUCH_MAJOR = 0x30
private const val ABS_MT_POSITION_X = 0x35
private const val ABS_MT_POSITION_Y = 0x36
private const val ABS_MT_TRACKING_ID = 0x39
private const val ABS_MT_PRESSURE = 0x3a

private const val ROTATION_90 = 1
private const val ROTATION_180 = 2
private const val ROTATION_270 = 3

private const val TAG = "EvdevTouchInjector"
