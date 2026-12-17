// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.engine

import com.ortui.model.SystemImage

interface VmSession {
    val running: Boolean
    fun stop()
}

interface VmEngine {
    val name: String
    fun isAvailable(): Boolean
    fun supports(image: SystemImage): Boolean
    fun command(image: SystemImage): String
    fun launch(image: SystemImage, onLine: (String) -> Unit, onExit: (Int) -> Unit): VmSession
}
