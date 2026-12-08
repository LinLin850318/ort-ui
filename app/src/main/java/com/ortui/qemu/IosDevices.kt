package com.ortui.qemu

import android.content.Context
import org.json.JSONArray

/** One known Apple device, used to make sense of IPSW identifiers. */
data class IosDevice(
    val identifier: String,
    val name: String,
    val chip: String,
    val kind: String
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
                kind = item.optString("kind")
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun byIdentifier(context: Context, identifier: String): IosDevice? =
        all(context).firstOrNull { it.identifier == identifier }
}
