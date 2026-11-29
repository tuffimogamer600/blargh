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

import android.util.Log
import android.view.Surface
import com.buzbuz.smartautoclicker.core.shizuku.IShizukuUserService
import kotlin.system.exitProcess

/**
 * Service running in its own process, as the shell user, started by Shizuku. Only used for the screen capture.
 *
 * Shizuku instantiates this class by name, it needs a public constructor without parameters.
 */
class ShizukuUserService : IShizukuUserService.Stub() {

    private val mirrorDisplay = MirrorDisplay()

    init {
        Log.i(TAG, "ShizukuUserService created, pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid())
    }

    override fun destroy() {
        Log.i(TAG, "destroy")
        mirrorDisplay.release()
        exitProcess(0)
    }

    override fun createMirror(width: Int, height: Int, surface: Surface?): String =
        if (surface == null) "ERROR: no surface" else mirrorDisplay.create(width, height, surface)

    override fun resizeMirror(width: Int, height: Int, surface: Surface?) {
        if (surface != null) mirrorDisplay.resize(width, height, surface)
    }

    override fun releaseMirror() {
        mirrorDisplay.release()
    }

    override fun getStatus(): String = "mirror display service"
}

private const val TAG = "ShizukuUserService"
