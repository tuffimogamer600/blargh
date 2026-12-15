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
package com.buzbuz.smartautoclicker.core.shizuku.proxy

import android.os.IBinder
import android.os.SystemClock
import android.view.InputEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Entry point of the touch proxy. It runs in its own process, as the shell user, started by the app with app_process
 * (through a Shizuku shell command).
 *
 * The proxy takes over the touchscreen: Android doesn't get the touches of the user anymore. They are read here and sent
 * back to Android as input events, together with the touches of the auto clicker, as if one device was doing all of it.
 * Android never sees two devices touching at the same time, nor a finger missing from an event.
 *
 * The touchscreen must never stay taken over by a proxy that doesn't work: see [TouchProxy] for the safeguards.
 *
 * Arguments (key=value): device, raw (minX,maxX,minY,maxY), slots, screen (width,height,rotation).
 * Lines written to the standard output: OK ..., ERR ..., END ... (the app reads them).
 */
object TouchProxyMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val proxy = try {
            TouchProxy(ProxyConfig.parse(args))
        } catch (ex: Throwable) {
            report("ERR bad arguments: $ex")
            Runtime.getRuntime().halt(2)
            return
        }

        proxy.run()
    }
}

internal fun report(line: String) {
    System.out.println(line)
    System.out.flush()
}

internal class ProxyConfig(
    val devicePath: String,
    val minX: Int, val maxX: Int, val minY: Int, val maxY: Int,
    val maxSlot: Int,
    val width: Int, val height: Int, val rotation: Int,
) {
    companion object {
        fun parse(args: Array<String>): ProxyConfig {
            val values = args.associate { arg -> arg.substringBefore('=') to arg.substringAfter('=') }
            val raw = values.getValue("raw").split(',').map { it.toInt() }
            val screen = values.getValue("screen").split(',').map { it.toInt() }
            return ProxyConfig(
                devicePath = values.getValue("device"),
                minX = raw[0], maxX = raw[1], minY = raw[2], maxY = raw[3],
                maxSlot = values.getValue("slots").toInt().coerceIn(0, 31),
                width = screen[0], height = screen[1], rotation = screen[2],
            )
        }
    }
}

internal class TouchProxy(private val config: ProxyConfig) {

    private class Slot {
        var tracking = -1
        var x = 0
        var y = 0
    }

    private class Pointer(val id: Int, var x: Float, var y: Float)

    private enum class Kind { DOWN, MOVE, UP }

    private val lock = ReentrantLock()
    private var finished = false

    private val eventSize = if (android.os.Process.is64Bit()) 24 else 16
    private val slots = Array(config.maxSlot + 1) { Slot() }
    private var currentSlot = 0

    /** The fingers of the user, by multitouch slot. */
    private val userPointers = arrayOfNulls<Pointer>(config.maxSlot + 1)
    /** The fingers of the auto clicker, by the key the app gave. */
    private val macroPointers = LinkedHashMap<Int, Pointer>()
    private var gestureDownTime = 0L

    private var width = config.width
    private var height = config.height
    private var rotation = config.rotation

    @Volatile private var lastBeatMs = SystemClock.uptimeMillis()
    @Volatile private var injectStartedMs = 0L
    /** Set while a batch of events of the touchscreen is handled: if it never ends, the screen is dead. */
    @Volatile private var handlingStartedMs = 0L
    private var failures = 0

    private lateinit var injectEvent: (InputEvent) -> Unit
    private var input: FileInputStream? = null

    fun run() {
        try {
            // Everything that can fail is done before the touchscreen is taken over.
            injectEvent = createInjector()
            startMonitor()

            val stream = FileInputStream(config.devicePath)
            input = stream
            grab(stream.fd)
        } catch (ex: Throwable) {
            report("ERR can't take over the touchscreen: " + describe(ex))
            Runtime.getRuntime().halt(3)
            return
        }

        report("OK taken over ${config.devicePath}")
        startCommandsThread()

        try {
            readTouchscreen(input!!)
            finish("the touchscreen stopped answering")
        } catch (ex: Throwable) {
            finish("error while reading the touchscreen: " + describe(ex))
        }
    }

    // ---- Safeguards: the touchscreen is given back as soon as something looks wrong ----

    private fun startMonitor() {
        Thread({
            while (true) {
                try { Thread.sleep(MONITOR_INTERVAL_MS) } catch (ignored: InterruptedException) { return@Thread }
                val now = SystemClock.uptimeMillis()

                // Android takes too long to accept our events: the user can't touch anything. Leave right away.
                val injecting = injectStartedMs
                if (injecting != 0L && now - injecting > INJECT_TIMEOUT_MS) {
                    report("END injecting the events takes too long")
                    Runtime.getRuntime().halt(4)
                }

                // Whatever the reason, we are stuck while the touchscreen is taken over.
                val handling = handlingStartedMs
                if (handling != 0L && now - handling > INJECT_TIMEOUT_MS * 2) {
                    report("END handling the touchscreen takes too long")
                    Runtime.getRuntime().halt(6)
                }

                // The app is gone or frozen: nobody is going to use the touches we hold.
                if (now - lastBeatMs > HEARTBEAT_TIMEOUT_MS) finish("the app doesn't answer anymore")
            }
        }, "proxy-monitor").apply { isDaemon = true }.start()
    }

    /** Lift everything, give the touchscreen back (closing the file does it) and exit. Never blocks for long. */
    private fun finish(reason: String) {
        // Whatever happens, the process is gone in a few seconds: a taken over touchscreen would be a dead screen.
        Thread({
            try { Thread.sleep(FINISH_TIMEOUT_MS) } catch (ignored: InterruptedException) { /* Exit anyway */ }
            Runtime.getRuntime().halt(5)
        }, "proxy-halt").apply { isDaemon = true }.start()

        val locked = try { lock.tryLock(500, TimeUnit.MILLISECONDS) } catch (ignored: InterruptedException) { false }
        if (locked) {
            try {
                if (finished) return
                finished = true
                liftEverything()
            } finally {
                lock.unlock()
            }
        }

        report("END $reason")
        try { input?.close() } catch (ignored: Throwable) { /* Closing it gives the touchscreen back */ }
        Runtime.getRuntime().halt(0)
    }

    // ---- Commands from the app ----

    private fun startCommandsThread() {
        lastBeatMs = SystemClock.uptimeMillis()
        Thread({
            try {
                val reader = BufferedReader(InputStreamReader(System.`in`))
                while (true) {
                    val line = reader.readLine() ?: break
                    handleCommand(line)
                }
                finish("the app closed the connection")
            } catch (ex: Throwable) {
                finish("error while reading the commands: " + describe(ex))
            }
        }, "proxy-commands").apply { isDaemon = true }.start()
    }

    private fun handleCommand(line: String) {
        lastBeatMs = SystemClock.uptimeMillis()
        if (line.isEmpty()) return

        val parts = line.split(' ')
        when (parts[0]) {
            "H" -> Unit
            "Q" -> finish("the app asked to stop")
            // Stop, but not while the user has a finger on the screen: it would cut his touch.
            "I" -> {
                var idle = false
                locked { idle = userPointers.all { it == null } }
                if (idle) finish("not used anymore")
            }
            "R" -> locked { liftMacroPointers() }
            "S" -> if (parts.size >= 4) locked {
                width = parts[1].toInt()
                height = parts[2].toInt()
                rotation = parts[3].toInt()
            }
            "T" -> locked { handleMacroEvents(parts) }
        }
    }

    private inline fun locked(block: () -> Unit) {
        lock.lock()
        try {
            if (!finished) block()
        } finally {
            lock.unlock()
        }
    }

    /** Touches of the auto clicker: groups of 4 numbers (key, action 0 down / 1 move / 2 up, x, y). */
    private fun handleMacroEvents(parts: List<String>) {
        var moved = false

        var i = 1
        while (i + 3 < parts.size) {
            val key = parts[i].toInt()
            val action = parts[i + 1].toInt()
            val x = parts[i + 2].toFloat()
            val y = parts[i + 3].toFloat()
            i += 4

            val existing = macroPointers[key]
            when (action) {
                ACTION_DOWN -> {
                    if (existing != null) {
                        existing.x = x
                        existing.y = y
                        moved = true
                    } else {
                        val id = allocateId(fromTop = true) ?: continue
                        if (moved) { emit(Kind.MOVE, null); moved = false }

                        val pointer = Pointer(id, x, y)
                        macroPointers[key] = pointer
                        emit(Kind.DOWN, pointer)
                    }
                }

                ACTION_MOVE -> if (existing != null && (existing.x != x || existing.y != y)) {
                    existing.x = x
                    existing.y = y
                    moved = true
                }

                ACTION_UP -> if (existing != null) {
                    if (moved) { emit(Kind.MOVE, null); moved = false }
                    emit(Kind.UP, existing)
                    macroPointers.remove(key)
                }
            }
        }

        if (moved) emit(Kind.MOVE, null)
    }

    private fun liftMacroPointers() {
        for (key in macroPointers.keys.toList()) {
            val pointer = macroPointers[key] ?: continue
            emit(Kind.UP, pointer)
            macroPointers.remove(key)
        }
    }

    // ---- The touchscreen ----

    private fun readTouchscreen(stream: FileInputStream) {
        val buffer = ByteArray(eventSize * 128)
        val bytes = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        var filled = 0

        while (true) {
            val count = stream.read(buffer, filled, buffer.size - filled)
            if (count < 0) return
            filled += count

            handlingStartedMs = SystemClock.uptimeMillis()
            var offset = 0
            while (filled - offset >= eventSize) {
                // struct input_event: timeval, then u16 type, u16 code, s32 value.
                val base = offset + eventSize - 8
                handleRaw(
                    bytes.getShort(base).toInt() and 0xFFFF,
                    bytes.getShort(base + 2).toInt() and 0xFFFF,
                    bytes.getInt(base + 4),
                )
                offset += eventSize
            }

            handlingStartedMs = 0L

            if (offset > 0) {
                System.arraycopy(buffer, offset, buffer, 0, filled - offset)
                filled -= offset
            }
        }
    }

    private fun handleRaw(type: Int, code: Int, value: Int) {
        if (type == EV_ABS) {
            when (code) {
                ABS_MT_SLOT -> currentSlot = value
                ABS_MT_TRACKING_ID -> slots.getOrNull(currentSlot)?.tracking = value
                ABS_MT_POSITION_X -> slots.getOrNull(currentSlot)?.x = value
                ABS_MT_POSITION_Y -> slots.getOrNull(currentSlot)?.y = value
            }
        } else if (type == EV_SYN) {
            if (code == SYN_REPORT) {
                locked { onFrame() }
            } else if (code == SYN_DROPPED) {
                // We lost events: we can't know what the fingers do anymore. Lift them, they will have to touch again.
                locked {
                    slots.forEach { it.tracking = -1 }
                    onFrame()
                }
            }
        }
    }

    /** A whole state of the touchscreen has been read: send what changed. */
    private fun onFrame() {
        val added = ArrayList<Int>()
        val lifted = ArrayList<Int>()
        var moved = false

        for (index in slots.indices) {
            val slot = slots[index]
            val pointer = userPointers[index]
            val inUse = slot.tracking >= 0

            if (inUse && pointer == null) {
                added += index
            } else if (!inUse && pointer != null) {
                lifted += index
            } else if (inUse && pointer != null) {
                val x = toScreenX(slot.x, slot.y)
                val y = toScreenY(slot.x, slot.y)
                if (pointer.x != x || pointer.y != y) {
                    pointer.x = x
                    pointer.y = y
                    moved = true
                }
            }
        }

        for (index in added) {
            val id = allocateId(fromTop = false) ?: continue
            val slot = slots[index]
            val pointer = Pointer(id, toScreenX(slot.x, slot.y), toScreenY(slot.x, slot.y))
            userPointers[index] = pointer
            emit(Kind.DOWN, pointer)
        }

        if (moved) emit(Kind.MOVE, null)

        for (index in lifted) {
            val pointer = userPointers[index] ?: continue
            emit(Kind.UP, pointer)
            userPointers[index] = null
        }
    }

    // Raw coordinates of the panel to pixels of the screen in its current rotation, like Android does.
    private fun toScreenX(rawX: Int, rawY: Int): Float {
        val w = (config.maxX - config.minX + 1).toFloat()
        val h = (config.maxY - config.minY + 1).toFloat()
        return when (rotation) {
            1 -> (rawY - config.minY) * width / h
            2 -> (config.maxX - rawX) * width / w
            3 -> (config.maxY - rawY) * width / h
            else -> (rawX - config.minX) * width / w
        }
    }

    private fun toScreenY(rawX: Int, rawY: Int): Float {
        val w = (config.maxX - config.minX + 1).toFloat()
        val h = (config.maxY - config.minY + 1).toFloat()
        return when (rotation) {
            1 -> (config.maxX - rawX) * height / w
            2 -> (config.maxY - rawY) * height / h
            3 -> (rawX - config.minX) * height / w
            else -> (rawY - config.minY) * height / h
        }
    }

    // ---- Sending the touches ----

    /** The fingers of the user take the low ids like they do on Android, the ones of the auto clicker the high ids. */
    private fun allocateId(fromTop: Boolean): Int? {
        val used = userPointers.filterNotNull().map { it.id }.toSet() + macroPointers.values.map { it.id }
        val candidates = if (fromTop) (MAX_ID downTo 0) else (0..MAX_ID)
        return candidates.firstOrNull { it !in used }
    }

    private fun allPointers(): List<Pointer> = userPointers.filterNotNull() + macroPointers.values

    private fun liftEverything() {
        liftMacroPointers()
        for (index in userPointers.indices) {
            val pointer = userPointers[index] ?: continue
            emit(Kind.UP, pointer)
            userPointers[index] = null
        }
    }

    private fun emit(kind: Kind, changed: Pointer?) {
        val pointers = allPointers()
        val total = pointers.size
        if (total == 0) return

        val now = SystemClock.uptimeMillis()
        val index = if (changed != null) pointers.indexOf(changed) else 0
        val shiftedIndex = index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT

        val action: Int
        if (kind == Kind.MOVE) {
            action = MotionEvent.ACTION_MOVE
        } else if (kind == Kind.DOWN) {
            if (total == 1) {
                gestureDownTime = now
                action = MotionEvent.ACTION_DOWN
            } else {
                action = MotionEvent.ACTION_POINTER_DOWN or shiftedIndex
            }
        } else {
            action = if (total == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP or shiftedIndex
        }

        val properties = Array(total) { MotionEvent.PointerProperties() }
        val coords = Array(total) { MotionEvent.PointerCoords() }
        pointers.forEachIndexed { i, pointer ->
            properties[i].id = pointer.id
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = pointer.x
            coords[i].y = pointer.y
            coords[i].pressure = 1f
            coords[i].size = 1f
        }

        val event = MotionEvent.obtain(
            gestureDownTime, now, action, total, properties, coords,
            0, 0, 1f, 1f, VIRTUAL_DEVICE_ID, 0, SOURCE_TOUCHSCREEN, 0,
        )

        injectStartedMs = now
        try {
            injectEvent(event)
            failures = 0
        } catch (ex: Throwable) {
            if (++failures >= MAX_FAILURES) {
                // Not from here: the lock is held. Another thread gives the touchscreen back.
                Thread({ finish("Android refuses our events: " + describe(ex)) }, "proxy-failure").start()
            }
        } finally {
            injectStartedMs = 0L
            event.recycle()
        }
    }

    // ---- Android ----

    private fun createInjector(): (InputEvent) -> Unit {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "input") as? IBinder ?: error("the input service is not available")

        val manager = Class.forName("android.hardware.input.IInputManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder) ?: error("can't use the input service")
        val inject = Class.forName("android.hardware.input.IInputManager")
            .getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)

        return { event -> inject.invoke(manager, event, INJECT_MODE_ASYNC) }
    }

    /** EVIOCGRAB: from now on, only this file gets the events of the touchscreen. Closing the file gives it back. */
    private fun grab(fd: FileDescriptor) {
        try {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)
            val osClass = Class.forName("libcore.io.Os")
            val intType = Int::class.javaPrimitiveType

            // The argument is a pointer to an int, which is all the kernel needs to grab. Int32Ref is not part of the SDK.
            val refClass: Class<*>? = try {
                Class.forName("android.system.Int32Ref")
            } catch (ignored: ClassNotFoundException) {
                null
            }
            val withRef = refClass?.let {
                try {
                    osClass.getMethod("ioctlInt", FileDescriptor::class.java, intType, it)
                } catch (ignored: NoSuchMethodException) {
                    null
                }
            }

            if (refClass != null && withRef != null) {
                withRef.invoke(os, fd, EVIOCGRAB, refClass.getConstructor(intType).newInstance(1))
            } else {
                // Recent versions: the system creates the int pointer by itself.
                osClass.getMethod("ioctlInt", FileDescriptor::class.java, intType).invoke(os, fd, EVIOCGRAB)
            }
        } catch (ex: InvocationTargetException) {
            throw ex.targetException ?: ex
        }
    }

    private fun describe(error: Throwable): String {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        return cause.javaClass.simpleName + (cause.message?.let { ": $it" } ?: "")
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

private const val ACTION_DOWN = 0
private const val ACTION_MOVE = 1
private const val ACTION_UP = 2

private const val EVIOCGRAB = 0x40044590
private const val INJECT_MODE_ASYNC = 0
private const val SOURCE_TOUCHSCREEN = 0x00001002
private const val VIRTUAL_DEVICE_ID = -1
/** Small ids: some phones have touch code that doesn't expect big ones. */
private const val MAX_ID = 9
private const val MAX_FAILURES = 3

private const val MONITOR_INTERVAL_MS = 200L
/** The app sends a heartbeat every 300 ms. */
private const val HEARTBEAT_TIMEOUT_MS = 2000L
private const val INJECT_TIMEOUT_MS = 700L
private const val FINISH_TIMEOUT_MS = 1500L
