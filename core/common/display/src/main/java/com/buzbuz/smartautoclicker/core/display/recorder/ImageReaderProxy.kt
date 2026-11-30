/*
 * Copyright (C) 2024 Kevin Buzeau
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

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.util.Log
import android.view.Surface
import com.buzbuz.smartautoclicker.core.bitmaps.BitmapRepository
import com.buzbuz.smartautoclicker.core.shizuku.ShizukuBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject


internal class ImageReaderProxy @Inject constructor(
    private val bitmapRepository: BitmapRepository,
) {

    /** Allow access to [Image] rendered into the surface view of the [VirtualDisplay] */
    private var imageReader: ImageReader? = null
    /** The last frame received from the active [imageReader]. */
    private var lastFrame: Bitmap? = null

    /**
     * A pixels row in an image.
     * Kept to avoid instantiating a new array at each image. It is reset at each [resize] call.
     */
    private var copyImageRow: IntArray? = null

    /** True if the frames come from the Shizuku screencap stream instead of the [imageReader]. */
    private var screencapMode: Boolean = false
    private var screencapSequence: Long = 0L

    val surface: Surface
        get() = imageReader!!.surface

    fun setScreencapMode(enabled: Boolean) {
        screencapMode = enabled
        screencapSequence = 0L
    }

    fun resize(size: Point) {
        lastFrame = null
        screencapSequence = 0L
        copyImageRow = IntArray(size.x)
        imageReader?.close()
        imageReader = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
    }

    fun close() {
        screencapMode = false
        imageReader?.close()
        imageReader = null
        lastFrame = null
        copyImageRow = null
    }

    fun getLastFrame(): Bitmap? {
        if (screencapMode) return getScreencapFrame()

        val reader = imageReader ?: run {
            Log.e(TAG, "Can't get last frame, ImageReader is null")
            return null
        }

        try {
            return reader.acquireLatestImage()
                ?.use { image -> image.toBitmap().also { lastFrame = it } }
                ?: lastFrame
        } catch (uoEx: UnsupportedOperationException) {
            Log.e(TAG, "Unsupported screen format", uoEx)
            return null
        } catch (rtEx: RuntimeException) {
            Log.e(TAG, "Failed to lock image buffer", rtEx)
            throw ScreenCaptureException(rtEx)
        }
    }

    /** Latest frame of the Shizuku screencap stream, or the last one if there is no new one. */
    private fun getScreencapFrame(): Bitmap? {
        screencapSequence = ShizukuBridge.readScreenFrame(screencapSequence) { frame ->
            val bitmap = bitmapRepository.getDisplayRecorderBitmap(frame.width, frame.height)

            if (frame.rowBytes == frame.width * 4) {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(frame.data, 0, frame.rowBytes * frame.height))
            } else {
                val pixels = ByteBuffer.wrap(frame.data).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                val row = IntArray(frame.width)
                for (y in 0 until frame.height) {
                    pixels.position((y * frame.rowBytes) / 4)
                    pixels.get(row)
                    // ABGR -> ARGB (swap R & B)
                    for (i in row.indices) {
                        row[i] = (row[i] and 0xFF00FF00.toInt()) or
                                ((row[i] and 0x00FF0000) ushr 16) or
                                ((row[i] and 0x000000FF) shl 16)
                    }
                    bitmap.setPixels(row, 0, frame.width, 0, y, frame.width, 1)
                }
            }

            lastFrame = bitmap
        }

        return lastFrame
    }

    private fun Image.toBitmap(): Bitmap {
        val bitmap = bitmapRepository.getDisplayRecorderBitmap(width, height)

        // If the image provided by the device doesn't have padding, use direct pixels copy
        if (!haveRowPadding() && haveSameSize(bitmap)) {
            if (directPixelsCopyTo(bitmap)) return bitmap
        }

        // Copy manually
        pixelsCopyTo(bitmap)

        return bitmap
    }

    private fun Image.haveRowPadding(): Boolean =
        planes[0].rowStride != (width * planes[0].pixelStride)

    private fun Image.haveSameSize(bitmap: Bitmap): Boolean =
        bitmap.width == width && bitmap.height == height

    private fun Image.directPixelsCopyTo(bitmap: Bitmap): Boolean =
        try {
            bitmap.copyPixelsFromBuffer(planes[0].buffer.asReadOnlyBuffer().rewind())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to direct copy pixels from buffer", e)
            false
        }

    private fun Image.pixelsCopyTo(bitmap: Bitmap) {
        val imageRow = copyImageRow ?: return
        val srcByteBuffer = planes[0].buffer.asIntBuffer()

        for (y in 0 until height) {
            srcByteBuffer.position((y * planes[0].rowStride) / 4)
            srcByteBuffer.get(imageRow)

            // ABGR -> ARGB (swap R & B)
            for (i in imageRow.indices) {
                imageRow[i] = (imageRow[i] and 0xFF00FF00.toInt()) or
                        ((imageRow[i] and 0x00FF0000) ushr 16) or
                        ((imageRow[i] and 0x000000FF) shl 16)
            }
            bitmap.setPixels(imageRow, 0, width, 0, y, width, 1)
        }
    }
}

/** Thrown when the device's gralloc driver can't lock the screen capture buffer for CPU access. */
class ScreenCaptureException(cause: Throwable) : Exception(cause)

private const val TAG = "ImageReaderProxy"