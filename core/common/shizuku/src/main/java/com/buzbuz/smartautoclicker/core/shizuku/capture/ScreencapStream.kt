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
package com.buzbuz.smartautoclicker.core.shizuku.capture

import android.os.SystemClock
import android.util.Log
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuShell
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A frame of the screen. [data] is only valid during the call that gives it, the stream reuses its buffers.
 *
 * @param rowBytes number of bytes of a row of pixels in [data]. 4 bytes per pixel, R G B A order.
 */
class ScreenFrame internal constructor(
    val width: Int,
    val height: Int,
    val rowBytes: Int,
    val data: ByteArray,
    val sequence: Long,
)

/**
 * Captures the screen with the `screencap` command, run by the shell user through Shizuku.
 *
 * The frames are requested one at a time, only when the previous one has been used: no capture is made if nobody uses
 * the frames. As the capture is made by the system, there is no screen recording permission to ask.
 */
internal class ScreencapStream(
    private val onStopped: (String) -> Unit,
) {

    private val lock = ReentrantLock()
    private val frameUsed = lock.newCondition()

    @Volatile private var running = false
    private var process: Process? = null

    // Layout of the output of screencap on this device, found by probing it
    private var headerSize = 0
    private var probeWidth = 0
    private var probeRowBytes = 0

    // Frames. Guarded by the lock.
    private var latestData: ByteArray? = null
    private var spareData: ByteArray? = null
    private var latestWidth = 0
    private var latestHeight = 0
    private var latestRowBytes = 0
    private var latestSequence = 0L
    private var consumedSequence = 0L

    /** @return null if the stream is started, the reason why it is not otherwise. This method blocks. */
    fun start(): String? {
        stop()

        try {
            probeLayout()

            // One frame is captured each time a line is written to the standard input of the shell.
            val started = ShizukuShell.spawn("sh", "-c", "while read x; do screencap; done")
            process = started
            lock.withLock {
                latestData = null
                latestSequence = 0L
                consumedSequence = 0L
            }
            running = true
            Thread({ readFrames(started) }, "klickr-screencap").apply { isDaemon = true }.start()
            return null
        } catch (ex: Exception) {
            Log.e(TAG, "Can't start the screen capture", ex)
            return ex.javaClass.simpleName + (ex.message?.let { ": $it" } ?: "")
        }
    }

    fun stop() {
        running = false
        try { process?.destroy() } catch (ex: Exception) { Log.w(TAG, "Can't stop the screencap process", ex) }
        process = null
        lock.withLock { frameUsed.signalAll() }
    }

    /**
     * Give the latest frame to [consumer], if there is a frame newer than [lastSequence].
     * @return the sequence number of the frame given to the consumer, or [lastSequence] if there is no new frame.
     */
    fun readLatest(lastSequence: Long, consumer: (ScreenFrame) -> Unit): Long = lock.withLock {
        val data = latestData ?: return@withLock lastSequence
        if (latestSequence == lastSequence) return@withLock lastSequence

        consumer(ScreenFrame(latestWidth, latestHeight, latestRowBytes, data, latestSequence))
        consumedSequence = latestSequence
        frameUsed.signalAll()
        latestSequence
    }

    /** Capture one frame to learn the format of the output (header size, row size). */
    private fun probeLayout() {
        val process = ShizukuShell.spawn("screencap")

        var captured: ByteArray? = null
        val reader = Thread({
            try {
                captured = process.inputStream.use { it.readBytes() }
            } catch (ignored: Exception) {
                // The process has been killed
            }
        }, "klickr-screencap-probe").apply { isDaemon = true }
        reader.start()

        reader.join(PROBE_TIMEOUT_MS)
        if (reader.isAlive) {
            try { process.destroy() } catch (ignored: Exception) { /* Nothing to do */ }
            throw IllegalStateException("screencap didn't answer in ${PROBE_TIMEOUT_MS / 1000}s")
        }
        try { process.waitFor() } catch (ignored: InterruptedException) { /* Nothing to do */ }

        val bytes = captured ?: throw IllegalStateException("can't read the output of screencap")

        if (bytes.size < 32) {
            throw IllegalStateException("screencap printed ${bytes.size} bytes: " + String(bytes, 0, bytes.size).trim())
        }

        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val width = header.getInt(0)
        val height = header.getInt(4)
        val format = header.getInt(8)
        if (width !in 1..MAX_SIZE || height !in 1..MAX_SIZE) {
            throw IllegalStateException("unexpected screencap output ($width x $height)")
        }
        if (format != FORMAT_RGBA_8888 && format != FORMAT_RGBX_8888) {
            throw IllegalStateException("unsupported screencap pixel format $format")
        }

        // The header is 16 bytes on recent Android versions, 12 on older ones.
        for (candidate in intArrayOf(16, 12)) {
            val remaining = bytes.size - candidate
            if (remaining <= 0 || remaining % height != 0) continue

            val rowBytes = remaining / height
            if (rowBytes >= width * 4 && rowBytes % 4 == 0) {
                headerSize = candidate
                probeWidth = width
                probeRowBytes = rowBytes
                Log.i(TAG, "screencap layout: header=$candidate size=${width}x$height rowBytes=$rowBytes")
                return
            }
        }

        throw IllegalStateException("can't understand the size of the screencap output (${bytes.size} bytes, ${width}x$height)")
    }

    private fun readFrames(process: Process) {
        val input = process.inputStream
        val output = process.outputStream
        val header = ByteArray(headerSize)

        try {
            while (running) {
                val requestedAtMs = SystemClock.uptimeMillis()
                output.write('\n'.code)
                output.flush()

                input.readFully(header, headerSize)
                val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val width = buffer.getInt(0)
                val height = buffer.getInt(4)
                if (width !in 1..MAX_SIZE || height !in 1..MAX_SIZE) error("bad frame header ($width x $height)")

                // After a rotation, the size changes: the capture is restarted, until then assume no padding.
                val rowBytes = if (width == probeWidth) probeRowBytes else width * 4
                val size = rowBytes * height

                val data = lock.withLock { spareData?.takeIf { it.size >= size }.also { spareData = null } }
                    ?: ByteArray(size)
                input.readFully(data, size)

                lock.withLock {
                    spareData = latestData
                    latestData = data
                    latestWidth = width
                    latestHeight = height
                    latestRowBytes = rowBytes
                    latestSequence++

                    // Wait for the frame to be used before asking for a new one, but never for long: the screen
                    // might have changed.
                    if (consumedSequence < latestSequence) frameUsed.await(IDLE_REFRESH_MS, TimeUnit.MILLISECONDS)
                }

                // A capture costs a lot to the phone: never capture non stop.
                val spentMs = SystemClock.uptimeMillis() - requestedAtMs
                if (spentMs < MIN_FRAME_INTERVAL_MS) Thread.sleep(MIN_FRAME_INTERVAL_MS - spentMs)
            }
        } catch (ex: Exception) {
            if (running) {
                Log.w(TAG, "The screen capture stopped", ex)
                running = false
                onStopped(ex.javaClass.simpleName + (ex.message?.let { ": $it" } ?: ""))
            }
        } finally {
            try { process.destroy() } catch (ignored: Exception) { /* Nothing to do */ }
        }
    }

    private fun InputStream.readFully(buffer: ByteArray, length: Int) {
        var read = 0
        while (read < length) {
            val count = read(buffer, read, length - read)
            if (count < 0) throw java.io.EOFException("screencap output ended")
            read += count
        }
    }
}

private const val FORMAT_RGBA_8888 = 1
private const val FORMAT_RGBX_8888 = 2
private const val MAX_SIZE = 16384
private const val IDLE_REFRESH_MS = 400L
private const val MIN_FRAME_INTERVAL_MS = 120L
private const val PROBE_TIMEOUT_MS = 10_000L
private const val TAG = "ScreencapStream"
