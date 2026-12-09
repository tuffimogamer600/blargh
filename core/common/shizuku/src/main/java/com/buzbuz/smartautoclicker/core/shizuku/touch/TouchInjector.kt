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

/** Applies batches of pointer events. */
internal interface TouchInjector {
    /** Apply the events of one frame. See [com.buzbuz.smartautoclicker.core.shizuku.service.TouchProtocol]. */
    fun apply(events: IntArray)
    fun setScreen(width: Int, height: Int, rotation: Int)
    fun releaseAll()
    fun close()

    /** Called when a scenario starts or stops: lets the injector run what it only needs while a scenario runs. */
    fun setActive(active: Boolean) {}

    /** False if the injector can't be trusted anymore and has to be created again. */
    val isHealthy: Boolean get() = true

    /** Why something the user asked for doesn't work, if it doesn't. */
    val lastProblem: String? get() = null
}
