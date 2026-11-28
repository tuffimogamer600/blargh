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

import android.content.ComponentName
import android.util.Log

/**
 * Keeps an accessibility service enabled.
 *
 * Android disables an accessibility service when its app is force stopped or when it crashes. As the shell user is
 * allowed to write the secure settings, the service can simply be added back to the enabled list.
 */
internal class AccessibilityWatchdog {

    @Volatile
    private var thread: Thread? = null

    @Synchronized
    fun start(component: String, intervalMs: Long) {
        stop()

        val interval = intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        thread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    ensureEnabled(component)
                    Thread.sleep(interval)
                } catch (ignored: InterruptedException) {
                    return@Thread
                } catch (ex: Exception) {
                    Log.w(TAG, "Watchdog check failed", ex)
                    try { Thread.sleep(interval) } catch (ignored: InterruptedException) { return@Thread }
                }
            }
        }, "klickr-a11y-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        thread?.interrupt()
        thread = null
    }

    /** @return true if the setting had to be changed. */
    fun ensureEnabled(flattenedComponent: String): Boolean {
        val component = ComponentName.unflattenFromString(flattenedComponent)
            ?: error("Invalid component $flattenedComponent")
        val accepted = setOf(component.flattenToString(), component.flattenToShortString())

        val output = shell(
            "settings get secure enabled_accessibility_services; settings get secure accessibility_enabled"
        ).lines()
        val enabledServices = output.getOrNull(0)?.trim().orEmpty()
        val masterSwitch = output.getOrNull(1)?.trim().orEmpty()

        val currentList = enabledServices.takeIf { it.isNotEmpty() && it != "null" }
            ?.split(':')?.filter { it.isNotBlank() }.orEmpty()
        val isListed = currentList.any { it in accepted }

        if (isListed && masterSwitch == "1") return false

        Log.i(TAG, "Accessibility service is disabled, enabling it again")
        val newList = if (isListed) currentList else currentList + component.flattenToString()
        shell(
            "settings put secure enabled_accessibility_services '${newList.joinToString(":")}'; " +
                    "settings put secure accessibility_enabled 1"
        )
        return true
    }

    private fun shell(script: String): String {
        val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        return text
    }
}

private const val MIN_INTERVAL_MS = 1_000L
private const val MAX_INTERVAL_MS = 60_000L
private const val TAG = "A11yWatchdog"
