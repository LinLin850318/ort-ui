// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import org.json.JSONArray

/** One known Apple device, used to make sense of IPSW identifiers. */
data class IosDevice(
    val identifier: String,
    val name: String,
    val chip: String,
    val kind: String,
    /** Boardconfig, the name Apple's own DeviceTree.<board>.im4p carries. */
    val board: String = ""
)

object IosDevices {

    fun all(context: Context): List<IosDevice> = try {
        val text = context.assets.open("qemu/ios/devices.json")
            .bufferedReader().use { it.readText() }
        val array = JSONArray(text)
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            IosDevice(
                identifier = item.optString("identifier"),
                name = item.optString("name"),
                chip = item.optString("chip"),
                kind = item.optString("kind"),
                board = item.optString("board")
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun byIdentifier(context: Context, identifier: String): IosDevice? =
        all(context).firstOrNull { it.identifier == identifier }

    /**
     * The models the built-in device tree names, in file order. The pickers list these and
     * nothing else: a device tree entry is a promise that the kernel can be handed that
     * board, so the list is as short as that promise.
     */
    fun ofKind(context: Context, kind: String): List<IosDevice> =
        all(context).filter { it.kind.equals(kind, ignoreCase = true) }
}
