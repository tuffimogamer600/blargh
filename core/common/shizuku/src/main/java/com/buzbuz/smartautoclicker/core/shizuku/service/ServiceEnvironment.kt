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
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.util.Log

/**
 * Helpers for code running in the shell process started by Shizuku: there is no Application there, and the framework
 * classes we need (DisplayManager, ...) expect a Context owned by the shell package.
 *
 * Based on the technique used by scrcpy.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
internal object ServiceEnvironment {

    const val SHELL_PACKAGE = "com.android.shell"
    private const val SHELL_UID = 2000

    private var prepared = false

    /** A Context faking the shell package. Throws if it can't be created. */
    val fakeContext: Context by lazy {
        prepare()
        FakeShellContext(currentSystemContext())
    }

    @Synchronized
    private fun prepare() {
        if (prepared) return

        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        } catch (ex: Exception) {
            Log.w(TAG, "Main looper already prepared: ${ex.message}")
        }

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val existing = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)

        if (existing == null) {
            val constructor = activityThreadClass.getDeclaredConstructor().apply { isAccessible = true }
            val activityThread = constructor.newInstance()

            activityThreadClass.getDeclaredField("sCurrentActivityThread")
                .apply { isAccessible = true }
                .set(null, activityThread)

            // Some framework code reads the bound application package name.
            try {
                val bindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val bindDataConstructor = bindDataClass.getDeclaredConstructor().apply { isAccessible = true }
                val bindData = bindDataConstructor.newInstance()

                val appInfo = ApplicationInfo().apply { packageName = SHELL_PACKAGE }
                bindDataClass.getDeclaredField("appInfo").apply { isAccessible = true }.set(bindData, appInfo)
                activityThreadClass.getDeclaredField("mBoundApplication")
                    .apply { isAccessible = true }
                    .set(activityThread, bindData)
            } catch (ex: Exception) {
                Log.w(TAG, "Can't fill the bound application info", ex)
            }
        }

        prepared = true
    }

    private fun currentSystemContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)
        return activityThreadClass.getDeclaredMethod("getSystemContext")
            .apply { isAccessible = true }
            .invoke(activityThread) as Context
    }

    private class FakeShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getOpPackageName(): String = SHELL_PACKAGE
        override fun getApplicationContext(): Context = this

        override fun getAttributionSource(): AttributionSource =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PACKAGE).build()
            } else super.getAttributionSource()
    }
}

private const val TAG = "ShizukuEnv"
