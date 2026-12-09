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
package com.buzbuz.smartautoclicker.core.shizuku

import android.content.ComponentName
import android.util.Log

/**
 * Keeps an accessibility service enabled.
 *
 * Android disables an accessibility service when its app is force stopped or when it crashes. As the shell user is
 * allowed to write the secure settings, the service can simply be added back to the enabled list.
 *
 * The check runs in a detached shell script: it survives the app being killed, which is when it is needed.
 */
internal object AccessibilityWatchdogScript {

    private const val SCRIPT_PATH = "/data/local/tmp/klickr_watchdog.sh"
    private const val PID_PATH = "/data/local/tmp/klickr_watchdog.pid"
    private const val INTERVAL_SECONDS = 10

    fun start(flattenedComponent: String) {
        val component = ComponentName.unflattenFromString(flattenedComponent)
            ?: error("Invalid component $flattenedComponent")
        val full = component.flattenToString()
        val short = component.flattenToShortString()
        require(!full.contains('\'') && !short.contains('\'')) { "Invalid component $flattenedComponent" }

        ShizukuShell.writeFile(SCRIPT_PATH, buildScript(full, short))
        // Stop the previous watchdog, then start a new one, detached from this command.
        ShizukuShell.exec(
            "[ -f $PID_PATH ] && kill $(cat $PID_PATH); " +
                    "setsid sh $SCRIPT_PATH </dev/null >/dev/null 2>&1 &"
        )
        Log.i(TAG, "Accessibility watchdog started for $short")
    }

    fun stop() {
        ShizukuShell.exec("[ -f $PID_PATH ] && kill $(cat $PID_PATH); rm -f $PID_PATH")
        Log.i(TAG, "Accessibility watchdog stopped")
    }

    private fun buildScript(full: String, short: String): String = """
        echo ${'$'}${'$'} > $PID_PATH
        COMP='$full'
        SHORT='$short'
        while true; do
          cur=${'$'}(settings get secure enabled_accessibility_services)
          en=${'$'}(settings get secure accessibility_enabled)
          case ":${'$'}cur:" in
            *":${'$'}COMP:"*|*":${'$'}SHORT:"*) ok=1 ;;
            *) ok=0 ;;
          esac
          if [ "${'$'}ok" = 0 ] || [ "${'$'}en" != 1 ]; then
            if [ -z "${'$'}cur" ] || [ "${'$'}cur" = null ]; then new="${'$'}COMP"
            elif [ "${'$'}ok" = 1 ]; then new="${'$'}cur"
            else new="${'$'}cur:${'$'}COMP"; fi
            settings put secure enabled_accessibility_services "${'$'}new"
            settings put secure accessibility_enabled 1
          fi
          sleep $INTERVAL_SECONDS
        done
    """.trimIndent() + "\n"
}

private const val TAG = "A11yWatchdog"
