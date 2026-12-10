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

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.view.InputDevice
import android.view.InputEvent
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Access to the Android input service as the shell user: the calls are made from the app, but executed by the system
 * through the Shizuku binder wrapper.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object SystemInput {

    /** @return a function injecting the events (InputManager.injectInputEvent, what the `input` command does). */
    fun createSender(): (InputEvent) -> Unit {
        // IInputManager is not part of the SDK: let the reflection access it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("L")

        val binder = SystemServiceHelper.getSystemService("input") ?: error("input service not found")
        val wrapped = ShizukuBinderWrapper(binder)

        val interfaceClass = Class.forName("android.hardware.input.IInputManager")
        val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
        val manager = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
            ?: error("can't wrap the input service")
        val inject = interfaceClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)

        return { event -> inject.invoke(manager, event, INJECT_MODE_ASYNC) }
    }

    /** The id Android gave to the input device with this name. */
    fun findInputDeviceId(name: String): Int? {
        val devices = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }

        return (devices.firstOrNull { it.name == name }
            ?: devices.firstOrNull { it.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) })?.id
    }
}

private const val INJECT_MODE_ASYNC = 0
