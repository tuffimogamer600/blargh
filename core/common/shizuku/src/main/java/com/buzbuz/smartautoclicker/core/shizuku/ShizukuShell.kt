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

import rikka.shizuku.Shizuku
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Runs commands as the shell user, through the Shizuku server.
 *
 * Only needs the Shizuku permission: it doesn't depend on the Shizuku user services, which some devices fail to start.
 * Note that Shizuku kills those processes when the app process dies.
 */
internal object ShizukuShell {

    private val newProcessMethod: Method by lazy {
        Shizuku::class.java
            .getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            .apply { isAccessible = true }
    }

    /** Start a process. Its streams are the standard ones of the remote process. */
    fun spawn(vararg command: String): Process =
        try {
            newProcessMethod.invoke(null, arrayOf(*command), null, null) as Process
        } catch (ex: InvocationTargetException) {
            throw ex.cause ?: ex
        }

    /**
     * Run a shell command and wait for it, returns what it printed (standard and error outputs).
     * A command that doesn't end is killed: nothing must block forever on a Shizuku command.
     */
    fun exec(command: String, timeoutMs: Long = EXEC_TIMEOUT_MS): String {
        val process = spawn("sh", "-c", "( $command ) 2>&1")

        val output = StringBuilder()
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().use { output.append(it.readText()) }
            } catch (ignored: Exception) {
                // The process has been killed
            }
        }, "klickr-shell-exec").apply { isDaemon = true }
        reader.start()

        reader.join(timeoutMs)
        if (reader.isAlive) {
            try { process.destroy() } catch (ignored: Exception) { /* Nothing to do */ }
            throw IllegalStateException("command didn't end in ${timeoutMs / 1000}s: $command")
        }

        try { process.waitFor() } catch (ignored: InterruptedException) { /* Nothing to do */ }
        return output.toString()
    }

    /** Write a text file as the shell user. */
    fun writeFile(path: String, content: String) {
        val process = spawn("sh", "-c", "cat > $path")
        process.outputStream.use { it.write(content.toByteArray()) }
        process.waitFor()
    }
}

private const val EXEC_TIMEOUT_MS = 10_000L
