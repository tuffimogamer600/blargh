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

/** Wire format of the touch events sent from the app to the shell service. */
object TouchProtocol {
    const val ACTION_DOWN = 0
    const val ACTION_MOVE = 1
    const val ACTION_UP = 2

    /** Number of ints used by one pointer event: key, action, x, y. */
    const val EVENT_SIZE = 4

    const val BACKEND_RAW_TOUCHSCREEN = 0
    const val BACKEND_SYSTEM_INPUT = 1
}

/** Applies batches of pointer events. */
internal interface TouchInjector {
    /** Apply the events of one frame. See [TouchProtocol]. */
    fun apply(events: IntArray)
    fun setScreen(width: Int, height: Int, rotation: Int)
    fun releaseAll()
    fun close()
}
