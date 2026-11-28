/*
 * Copyright (C) 2023 Kevin Buzeau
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
package com.buzbuz.smartautoclicker.core.display.recorder

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuBridge
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

/**
 * Record the screen and provide [Image] from it.
 *
 * Uses the [MediaProjection] API to create a [VirtualDisplay] not shown to the user and containing a copy of the
 * user device screen content. An [ImageReader] is attached to this display in order to monitor every new frame
 * displayed on the screen, received in the form of an [Image]. Then, process those Image with ScenarioProcessor
 * according to the current mode (capture/detection). All Image processing code is executed on a background thread
 * (methods annotated with [WorkerThread]), and all results callbacks are executed on the main thread (the thread that
 * has instantiated this class).
 *
 * To start recording, call [startProjection] (see method documentation for permission management). This must be done
 * before any other action on this object. Once the recording isn't necessary anymore, you must stop it by calling
 * [stopProjection] in order to release all resources associated with this object.
 */
@MainThread
@Singleton
class DisplayRecorder @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val mediaProjectionProxy: MediaProjectionProxy,
    private val imageReaderProxy: ImageReaderProxy,
) {

    /** Synchronization mutex. */
    private val mutex = Mutex()

    /** Virtual display capturing the content of the screen. */
    private var virtualDisplay: VirtualDisplay? = null
    /** Listener to notify upon projection ends. */
    private var stopListener: (() -> Unit)? = null

    /** True if the screen is captured through Shizuku instead of a MediaProjection. */
    private var isShizukuCapture: Boolean = false
    /** True if the Shizuku service is currently mirroring the display into the image reader. */
    private var isShizukuMirrorActive: Boolean = false

    /**
     * Start the media projection.
     *
     * Initialize all values required for screen recording and start the thread managing the processing. This method
     * should be called before anything else in this class. Once you are done with the screen recording, you should
     * call [stopProjection] in order to release all resources.
     *
     * Recording the screen requires the media projection permission code and its data intent, they both can be
     * retrieved using the results of the activity intent provided by [MediaProjectionManager.createScreenCaptureIntent]
     * (this Intent shows the dialog warning about screen recording privacy). Any attempt to call this method without
     * the correct screen capture intent result will leads to a crash.
     *
     * If the screen record was already started, this method will have no effect.
     *
     * @param resultCode the result code provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param data the data intent provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param stoppedListener listener called when the projection have been stopped unexpectedly.
     */
    suspend fun startProjection(resultCode: Int, data: Intent, stoppedListener: () -> Unit) = mutex.withLock {
        if (resultCode == ShizukuBridge.CAPTURE_RESULT_CODE) {
            startShizukuCapture(stoppedListener)
            return@withLock
        }

        isShizukuCapture = false
        if (mediaProjectionProxy.isMediaProjectionStarted()) {
            Log.w(TAG, "Attempting to start media projection while already started.")
            return@withLock
        }

        Log.d(TAG, "Start media projection")

        if (!mediaProjectionProxy.startMediaProjection(context, resultCode, data, stoppedListener)) {
            Log.e(TAG, "Failed to start media projection")
            stoppedListener()
        }
    }

    /**
     * Start the screen record.
     * This method should not be called from the main thread, but the processing thread.
     *
     * @param displaySize the size of the display, in pixels.
     */
    suspend fun startScreenRecord(displaySize: Point): Unit = mutex.withLock {
        if (isShizukuCapture) {
            startShizukuScreenRecord(displaySize)
            return
        }

        if (!mediaProjectionProxy.isMediaProjectionStarted() || virtualDisplay != null) {
            Log.w(TAG, "Attempting to start screen record while already started.")
            return
        }

        Log.i(TAG, "Start screen record with display size $displaySize")

        imageReaderProxy.resize(displaySize)
        virtualDisplay = mediaProjectionProxy.createVirtualDisplay(
            displaySize = displaySize,
            densityDpi = context.resources.configuration.densityDpi,
            surface = imageReaderProxy.surface,
        )
    }

    suspend fun resizeDisplay(displaySize: Point): Unit = mutex.withLock {
        if (isShizukuMirrorActive) {
            Log.i(TAG, "Resizing Shizuku mirror display to $displaySize")

            imageReaderProxy.resize(displaySize)
            ShizukuBridge.resizeMirror(displaySize.x, displaySize.y, imageReaderProxy.surface)
            return
        }

        val vDisplay = virtualDisplay ?: return

        Log.i(TAG, "Resizing virtual display to $displaySize")

        imageReaderProxy.resize(displaySize)
        vDisplay.surface = imageReaderProxy.surface
        vDisplay.resize(
            displaySize.x,
            displaySize.y,
            context.resources.configuration.densityDpi,
        )
    }

    suspend fun validateScreenCapture(): Boolean {
        // The Shizuku service wasn't able to mirror the display, no frame will ever come.
        if (isShizukuCapture && !isShizukuMirrorActive) return false

        val startTimeMs = System.currentTimeMillis()
        while (System.currentTimeMillis() < startTimeMs + SCREEN_CAPTURE_VALIDATION_TIMEOUT_MS) {
            try {
                if (acquireLatestBitmap() != null) return true
                delay(SCREEN_CAPTURE_VALIDATION_RETRY_DELAY_MS.milliseconds)
            } catch (captureEx: ScreenCaptureException) {
                Log.e(TAG, "Screen capture is not supported on this device", captureEx)
                return false
            }
        }

        return true
    }

    /** @return the last image of the screen, or null if they have been processed. */
    suspend fun acquireLatestBitmap(): Bitmap? = mutex.withLock {
        imageReaderProxy.getLastFrame()
    }

    suspend fun takeScreenshot(): Bitmap? {
        var result: Bitmap?
        val startTimeMs: Long = System.currentTimeMillis()

        do {
            result = imageReaderProxy.getLastFrame()
            if (result == null) delay(40.milliseconds)

        } while (result == null && System.currentTimeMillis() < (startTimeMs + SCREEN_CAPTURE_SCREENSHOT_TIMEOUT_MS))

        return result
    }

    /**
     * Stop the screen recording.
     * This method should not be called from the main thread, but the processing thread.
     */
    suspend fun stopScreenRecord() = mutex.withLock {
        Log.d(TAG, "Stop screen record")

        virtualDisplay?.apply {
            release()
            virtualDisplay = null
        }
        if (isShizukuMirrorActive) {
            ShizukuBridge.releaseMirror()
            isShizukuMirrorActive = false
        }
        imageReaderProxy.close()
    }

    /**
     * Stop the media projection previously started with [startProjection].
     *
     * This method will free/close any resources related to screen recording. If a detection was started, it will be
     * stopped. If the screen record wasn't started, this method will have no effect.
     */
    suspend fun stopProjection() {
        Log.d(TAG, "Stop media projection")

        stopScreenRecord()

        mutex.withLock {
            mediaProjectionProxy.stopMediaProjection()
            if (isShizukuCapture) ShizukuBridge.setServiceLostListener(null)
            isShizukuCapture = false
            stopListener = null
        }
    }

    /** Prepare the capture through Shizuku. No permission is needed, the service just has to be connected. */
    private suspend fun startShizukuCapture(stoppedListener: () -> Unit) {
        Log.d(TAG, "Start Shizuku screen capture")

        isShizukuCapture = true
        stopListener = stoppedListener

        if (!ShizukuBridge.awaitService(SHIZUKU_SERVICE_TIMEOUT_MS)) {
            Log.e(TAG, "Shizuku service is not available, can't capture the screen")
            isShizukuCapture = false
            stoppedListener()
            return
        }

        ShizukuBridge.setServiceLostListener {
            Log.w(TAG, "Shizuku service lost")
            stopListener?.invoke()
        }
    }

    private fun startShizukuScreenRecord(displaySize: Point) {
        if (isShizukuMirrorActive) {
            Log.w(TAG, "Attempting to start screen record while already started.")
            return
        }

        Log.i(TAG, "Start Shizuku screen record with display size $displaySize")

        imageReaderProxy.resize(displaySize)
        val error = ShizukuBridge.createMirror(displaySize.x, displaySize.y, imageReaderProxy.surface)
        if (error != null) {
            // No frame will ever come: the capture validation reports the failure to the user.
            Log.e(TAG, "Can't start the Shizuku screen record: $error")
            return
        }

        isShizukuMirrorActive = true
    }
}

/** How long to wait for the Shizuku service to be connected when starting the capture, in milliseconds. */
private const val SHIZUKU_SERVICE_TIMEOUT_MS = 5000L
/** How long to wait for the first valid frame when validating screen capture support, in milliseconds. */
private const val SCREEN_CAPTURE_SCREENSHOT_TIMEOUT_MS = 2000L
/** How long to wait for the first valid frame when validating screen capture support, in milliseconds. */
private const val SCREEN_CAPTURE_VALIDATION_TIMEOUT_MS = 2000L
/** Polling interval between frame acquisition attempts during screen capture validation, in milliseconds. */
private const val SCREEN_CAPTURE_VALIDATION_RETRY_DELAY_MS = 20L

/** Tag for logs. */
private const val TAG = "DisplayRecorder"