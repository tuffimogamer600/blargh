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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Detects the press of the volume down key by reading the input nodes of the devices having this key (reading is
 * allowed to the shell).
 *
 * It doesn't depend on the accessibility service key filtering: it is a backup to stop the scenario.
 */
internal class VolumeDownWatcher private constructor(
    private val onVolumeDown: () -> Unit,
) {

    private val eventSize: Int = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) 24 else 16
    private val timeSize: Int = eventSize - 8

    private val processes = CopyOnWriteArrayList<Process>()
    @Volatile private var running = true
    @Volatile private var lastTriggerMs = 0L

    fun close() {
        running = false
        processes.forEach { process ->
            try { process.destroy() } catch (ex: Exception) { Log.w(TAG, "Can't stop the key reader", ex) }
        }
        processes.clear()
    }

    private fun watch(path: String) {
        val process = ShizukuShell.spawn("sh", "-c", "exec cat $path")
        processes += process
        Thread({ readLoop(process) }, "klickr-volume-key").apply { isDaemon = true }.start()
    }

    private fun readLoop(process: Process) {
        val input = process.inputStream
        val buffer = ByteArray(eventSize * 64)
        var filled = 0

        try {
            while (running) {
                val count = input.read(buffer, filled, buffer.size - filled)
                if (count < 0) break
                filled += count

                var offset = 0
                while (filled - offset >= eventSize) {
                    val base = offset + timeSize
                    val type = (buffer[base].toInt() and 0xFF) or ((buffer[base + 1].toInt() and 0xFF) shl 8)
                    val code = (buffer[base + 2].toInt() and 0xFF) or ((buffer[base + 3].toInt() and 0xFF) shl 8)
                    val value = buffer[base + 4].toInt() and 0xFF

                    if (type == EV_KEY && code == KEY_VOLUMEDOWN && value == KEY_PRESSED) onKeyPressed()
                    offset += eventSize
                }
                if (offset > 0) {
                    System.arraycopy(buffer, offset, buffer, 0, filled - offset)
                    filled -= offset
                }
            }
        } catch (ex: Exception) {
            if (running) Log.w(TAG, "The volume key reader stopped", ex)
        }
    }

    private fun onKeyPressed() {
        val now = SystemClock.uptimeMillis()
        if (now - lastTriggerMs < DEBOUNCE_MS) return

        lastTriggerMs = now
        onVolumeDown()
    }

    companion object {

        fun create(onVolumeDown: () -> Unit): Result<VolumeDownWatcher> = runCatching {
            val paths = findKeyNodes()
            if (paths.isEmpty()) error("no input device has a volume down key")

            VolumeDownWatcher(onVolumeDown).also { watcher -> paths.forEach { watcher.watch(it) } }
        }

        /** The input nodes of the devices that have a volume down key. */
        private fun findKeyNodes(): List<String> {
            val result = mutableListOf<String>()
            var path: String? = null

            ShizukuShell.exec("getevent -lp").lineSequence().forEach { line ->
                DEVICE_REGEX.find(line)?.let {
                    path = it.groupValues[1]
                    return@forEach
                }
                val current = path
                if (current != null && line.contains("KEY_VOLUMEDOWN") && current !in result) result.add(current)
            }

            return result
        }

        private val DEVICE_REGEX = Regex("""add device \d+:\s*(\S+)""")
    }
}

private const val EV_KEY = 0x01
private const val KEY_VOLUMEDOWN = 114
private const val KEY_PRESSED = 1
private const val DEBOUNCE_MS = 400L
private const val TAG = "VolumeDownWatcher"
