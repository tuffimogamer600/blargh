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
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuShell
import com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Injects touches as Android input events, and takes over the touchscreen while it does.
 *
 * Up to Android 13, the system can't have the touch of the user and ours at the same time: it drops one of them, or
 * the events missing a finger. So a proxy process (see [com.buzbuz.smartautoclicker.core.shizuku.proxy.TouchProxyMain])
 * takes over the touchscreen and sends all the touches, the ones of the user and ours, to Android as a single device.
 *
 * The proxy only runs while gestures are played: it starts with the first one (until it is ready, they are injected like
 * [SystemInputTouchInjector] does) and stops when they stop. The touchscreen is given back by the proxy itself as soon
 * as this app stops sending it a heartbeat.
 */
internal class ProxyTouchInjector private constructor(
    private val plain: SystemInputTouchInjector,
    private val apkPath: String,
    private val touchscreen: EvdevTouchInjector.TouchDevice,
    val description: String,
) : TouchInjector {

    private class Helper(val process: Process) {
        @Volatile var ready = false
        @Volatile var alive = true
        @Volatile var stopRequestedAtMs = 0L

        fun send(line: String) {
            synchronized(this) {
                val output = process.outputStream
                output.write((line + "\n").toByteArray())
                output.flush()
            }
        }
    }

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "klickr-proxy").apply { isDaemon = true }
    }

    @Volatile private var helper: Helper? = null
    @Volatile private var starting = false
    @Volatile private var closed = false
    @Volatile private var problem: String? = null
    @Volatile private var lastUseMs = 0L
    @Volatile private var retryAfterMs = 0L
    @Volatile private var screenInfo: IntArray? = null
    private var tickerStarted = false

    /** Keys of the pointers that went down through the proxy, or through the plain injector. */
    private val helperKeys = HashSet<Int>()
    private val plainKeys = HashSet<Int>()

    override val lastProblem: String?
        get() = problem

    override val isHealthy: Boolean
        get() = plain.isHealthy

    @Synchronized
    override fun setScreen(width: Int, height: Int, rotation: Int) {
        screenInfo = intArrayOf(width, height, rotation)
        plain.setScreen(width, height, rotation)
        sendToHelper("S $width $height $rotation")
    }

    @Synchronized
    override fun apply(events: IntArray) {
        lastUseMs = SystemClock.uptimeMillis()

        val current = helper?.takeIf { it.ready && it.alive }
        if (current == null) requestStart()
        // Gestures are played again: a previous request to stop doesn't count anymore.
        current?.stopRequestedAtMs = 0L

        val toHelper = StringBuilder()
        val toPlain = ArrayList<Int>()

        var i = 0
        while (i + TouchProtocol.EVENT_SIZE <= events.size) {
            val key = events[i]
            val action = events[i + 1]
            val x = events[i + 2]
            val y = events[i + 3]
            i += TouchProtocol.EVENT_SIZE

            // A pointer stays with whoever it went down with: the other one doesn't know it.
            val useHelper = when {
                key in plainKeys -> false
                key in helperKeys -> current != null
                else -> current != null && action == TouchProtocol.ACTION_DOWN
            }

            if (useHelper) {
                if (action == TouchProtocol.ACTION_DOWN) helperKeys += key
                if (action == TouchProtocol.ACTION_UP) helperKeys -= key
                toHelper.append(' ').append(key).append(' ').append(action).append(' ').append(x).append(' ').append(y)
            } else {
                if (action == TouchProtocol.ACTION_DOWN) plainKeys += key
                if (action == TouchProtocol.ACTION_UP) plainKeys -= key
                toPlain.add(key)
                toPlain.add(action)
                toPlain.add(x)
                toPlain.add(y)
            }
        }

        if (toHelper.isNotEmpty() && current != null) {
            try {
                current.send("T$toHelper")
            } catch (ex: IOException) {
                Log.w(TAG, "The touch proxy doesn't answer", ex)
                markDead(current)
            }
        }
        if (toPlain.isNotEmpty()) plain.apply(toPlain.toIntArray())
    }

    @Synchronized
    override fun releaseAll() {
        plain.releaseAll()
        plainKeys.clear()
        sendToHelper("R")
        helperKeys.clear()
    }

    /** The scenario stops: give the touchscreen back. */
    override fun setActive(active: Boolean) {
        if (!active) requestStop()
    }

    override fun close() {
        closed = true
        try { releaseAll() } catch (ex: Exception) { Log.w(TAG, "Can't release pointers on close", ex) }

        val current = helper
        helper = null
        if (current != null) {
            try { current.send("Q") } catch (ignored: IOException) { /* Already gone */ }
            current.process.destroy()
        }
        plain.close()
    }

    // ---- The proxy process ----

    private fun requestStart() {
        if (closed || helper != null || starting) return
        if (SystemClock.uptimeMillis() < retryAfterMs || screenInfo == null) return

        starting = true
        worker.execute { startHelper() }
    }

    private fun startHelper() {
        try {
            val screen = screenInfo ?: return
            val command = "CLASSPATH='$apkPath' exec app_process /system/bin --nice-name=klickr_touch_proxy " +
                    "com.buzbuz.smartautoclicker.core.shizuku.proxy.TouchProxyMain " +
                    "device=${touchscreen.path} " +
                    "raw=${touchscreen.minX},${touchscreen.maxX},${touchscreen.minY},${touchscreen.maxY} " +
                    "slots=${touchscreen.maxSlot} screen=${screen[0]},${screen[1]},${screen[2]}"

            val created = Helper(ShizukuShell.spawn("sh", "-c", command))
            val answered = CountDownLatch(1)

            // From now on, the proxy needs a heartbeat: the ticker sends it.
            helper = created
            startTicker()

            Thread({ readStatus(created, answered) }, "klickr-proxy-status").apply { isDaemon = true }.start()
            Thread({ drainErrors(created) }, "klickr-proxy-errors").apply { isDaemon = true }.start()

            if (!answered.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS) || !created.ready) {
                if (problem == null) problem = "the touch proxy didn't start in time"
                retryAfterMs = SystemClock.uptimeMillis() + RETRY_DELAY_MS
                stopHelper(created)
            } else {
                problem = null
            }
        } catch (ex: Exception) {
            Log.w(TAG, "Can't start the touch proxy", ex)
            problem = "can't start the touch proxy: " + ex.javaClass.simpleName + (ex.message?.let { ": $it" } ?: "")
            retryAfterMs = SystemClock.uptimeMillis() + RETRY_DELAY_MS
        } finally {
            starting = false
        }
    }

    /** What the proxy tells: OK when it has taken over the touchscreen, ERR when it can't, END when it leaves. */
    private fun readStatus(created: Helper, answered: CountDownLatch) {
        try {
            created.process.inputStream.bufferedReader().forEachLine { line ->
                Log.i(TAG, "proxy: $line")
                if (line.startsWith("OK")) {
                    created.ready = true
                    answered.countDown()
                } else if (line.startsWith("ERR")) {
                    problem = line.removePrefix("ERR").trim()
                    answered.countDown()
                }
            }
        } catch (ignored: IOException) {
            // The process is gone
        } finally {
            markDead(created)
            answered.countDown()
        }
    }

    private fun drainErrors(created: Helper) {
        try {
            created.process.errorStream.bufferedReader().forEachLine { Log.w(TAG, "proxy error output: $it") }
        } catch (ignored: IOException) {
            // The process is gone
        }
    }

    @Synchronized
    private fun markDead(dead: Helper) {
        dead.alive = false
        if (helper === dead) helper = null
        // Whatever the proxy was holding went up with it.
        helperKeys.clear()
    }

    private fun sendToHelper(line: String) {
        val current = helper?.takeIf { it.ready && it.alive } ?: return
        try {
            current.send(line)
        } catch (ex: IOException) {
            markDead(current)
        }
    }

    private fun requestStop() {
        helper?.let { if (it.stopRequestedAtMs == 0L) it.stopRequestedAtMs = SystemClock.uptimeMillis() }
    }

    private fun stopHelper(target: Helper) {
        try { target.send("Q") } catch (ignored: IOException) { /* Already gone */ }
        worker.execute {
            val deadline = SystemClock.uptimeMillis() + STOP_WAIT_MS
            while (target.alive && SystemClock.uptimeMillis() < deadline) {
                try { Thread.sleep(50) } catch (ignored: InterruptedException) { break }
            }
            if (target.alive) target.process.destroy()
        }
        markDead(target)
    }

    /** Sends the heartbeat, and stops the proxy when it isn't used. */
    private fun startTicker() {
        synchronized(this) {
            if (tickerStarted) return
            tickerStarted = true
        }

        Thread({
            while (!closed) {
                try { Thread.sleep(HEARTBEAT_MS) } catch (ignored: InterruptedException) { return@Thread }

                val current = helper ?: continue
                try {
                    val now = SystemClock.uptimeMillis()
                    val stopAsked = current.stopRequestedAtMs != 0L
                    val idle = current.ready && now - lastUseMs > IDLE_STOP_MS

                    if (stopAsked && now - current.stopRequestedAtMs > FORCE_STOP_MS) {
                        stopHelper(current)
                    } else if (stopAsked || idle) {
                        // It leaves when the user has no finger on the screen, not before.
                        current.send("I")
                    } else {
                        current.send("H")
                    }
                } catch (ex: IOException) {
                    markDead(current)
                }
            }
        }, "klickr-proxy-ticker").apply { isDaemon = true }.start()
    }

    companion object {

        fun create(apkPath: String): Result<ProxyTouchInjector> = runCatching {
            val plain = SystemInputTouchInjector.create().getOrThrow()
            val touchscreen = EvdevTouchInjector.findTouchscreen()

            ProxyTouchInjector(
                plain, apkPath, touchscreen,
                "system input events, taking over the touchscreen while gestures play (${touchscreen.path})",
            )
        }
    }
}

private const val HEARTBEAT_MS = 300L
private const val START_TIMEOUT_MS = 5000L
private const val RETRY_DELAY_MS = 10_000L
private const val STOP_WAIT_MS = 700L
private const val FORCE_STOP_MS = 3000L
/** The proxy stops when no gesture has been played for that long. */
private const val IDLE_STOP_MS = 10_000L
private const val TAG = "ProxyTouchInjector"
