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

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.Display
import android.view.Surface

/**
 * Mirrors the main display into a Surface owned by the app, from the shell process.
 *
 * The shell user is allowed to create a mirror virtual display without the user approval a MediaProjection needs.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal class MirrorDisplay {

    private var virtualDisplay: VirtualDisplay? = null

    @Synchronized
    fun create(width: Int, height: Int, surface: Surface): String {
        release()

        return try {
            val context = ServiceEnvironment.fakeContext

            val constructor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
            val displayManager = constructor.newInstance(context)

            val method = DisplayManager::class.java.getDeclaredMethod(
                "createVirtualDisplay",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Surface::class.java,
            ).apply { isAccessible = true }

            virtualDisplay = method.invoke(displayManager, DISPLAY_NAME, width, height, Display.DEFAULT_DISPLAY, surface)
                as VirtualDisplay?

            if (virtualDisplay == null) "ERROR: the system refused to create the mirror display" else ""
        } catch (ex: Throwable) {
            Log.e(TAG, "Can't create the mirror display", ex)
            "ERROR: ${ex.cause?.javaClass?.simpleName ?: ex.javaClass.simpleName}: ${ex.cause?.message ?: ex.message}"
        }
    }

    @Synchronized
    fun resize(width: Int, height: Int, surface: Surface) {
        val display = virtualDisplay ?: return

        try {
            display.surface = surface
            display.resize(width, height, 1)
        } catch (ex: Throwable) {
            Log.w(TAG, "Can't resize the mirror display", ex)
        }
    }

    @Synchronized
    fun release() {
        try { virtualDisplay?.release() } catch (ex: Throwable) { Log.w(TAG, "Can't release the mirror display", ex) }
        virtualDisplay = null
    }
}

private const val DISPLAY_NAME = "KlickrShizukuMirror"
private const val TAG = "MirrorDisplay"
