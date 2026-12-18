// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.model

/**
 * Profiles compiled into every build, merged after the remote snapshot. They are the fallback
 * when a vendor full dump has no build.prop (or only a partial one): a model can still be
 * matched by its display name, package filename, or by a deliberately broad vendor pattern.
 *
 * Specific devices come before broad family entries; the matcher keeps both, and the picker
 * shows the specific one first.
 */
object BuiltinProfiles {
    private const val SOURCE = "builtin-essentials"

    val essential: List<DeviceProfile> = listOf(
        DeviceProfile(
            id = "$SOURCE#gt8-pro", sourceFile = SOURCE,
            vendor = "realme", brand = "realme", series = "GT8",
            model = "*GT8 Pro*", codename = "*", os = "realme UI", osVersion = "7.0",
            androidApi = "36", soc = "*", fingerprint = "*",
            imageKeywords = listOf("GT8 Pro", "GT8Pro", "RMX", "realme"),
            displayName = "真我 GT8 Pro"
        ),
        DeviceProfile(
            id = "$SOURCE#gt8", sourceFile = SOURCE,
            vendor = "realme", brand = "realme", series = "GT8",
            model = "*GT8*", codename = "*", os = "realme UI", osVersion = "7.0",
            androidApi = "36", soc = "*", fingerprint = "*",
            imageKeywords = listOf("GT8", "RMX", "realme"),
            displayName = "真我 GT8"
        ),
        DeviceProfile(
            id = "$SOURCE#realme-ui", sourceFile = SOURCE,
            vendor = "realme", brand = "realme", series = "*",
            model = "*realme*", codename = "*", os = "realme UI", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("realme", "RMX"),
            displayName = "真我 / realme 通用"
        ),
        DeviceProfile(
            id = "$SOURCE#vivo-x", sourceFile = SOURCE,
            vendor = "vivo", brand = "*", series = "X",
            model = "*vivo X*", codename = "*", os = "OriginOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("vivo", "X100", "X200", "X300", "PD"),
            displayName = "vivo X 系列"
        ),
        DeviceProfile(
            id = "$SOURCE#iqoo", sourceFile = SOURCE,
            vendor = "vivo", brand = "*", series = "*",
            model = "*iQOO*", codename = "*", os = "OriginOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("iQOO", "V2"),
            displayName = "iQOO 通用"
        ),
        DeviceProfile(
            id = "$SOURCE#honor", sourceFile = SOURCE,
            vendor = "honor", brand = "HONOR", series = "*",
            model = "*Honor*", codename = "*", os = "MagicOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("Honor", "HONOR", "Magic"),
            displayName = "荣耀通用（Honor）"
        ),
        DeviceProfile(
            id = "$SOURCE#honor-caps", sourceFile = SOURCE,
            vendor = "honor", brand = "HONOR", series = "*",
            model = "*HONOR*", codename = "*", os = "MagicOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("HONOR", "Magic"),
            displayName = "荣耀通用（HONOR）"
        ),
        DeviceProfile(
            id = "$SOURCE#xiaomi", sourceFile = SOURCE,
            vendor = "xiaomi", brand = "Xiaomi", series = "*",
            model = "*Xiaomi*", codename = "*", os = "HyperOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("Xiaomi", "Mi", "HyperOS"),
            displayName = "小米通用"
        ),
        DeviceProfile(
            id = "$SOURCE#redmi", sourceFile = SOURCE,
            vendor = "xiaomi", brand = "*", series = "*",
            model = "*Redmi*", codename = "*", os = "HyperOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("Redmi", "HyperOS"),
            displayName = "Redmi 通用"
        ),
        DeviceProfile(
            id = "$SOURCE#poco", sourceFile = SOURCE,
            vendor = "xiaomi", brand = "*", series = "*",
            model = "*POCO*", codename = "*", os = "HyperOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("POCO", "HyperOS"),
            displayName = "POCO 通用"
        ),
        DeviceProfile(
            id = "$SOURCE#samsung", sourceFile = SOURCE,
            vendor = "samsung", brand = "*", series = "*",
            model = "*SM-*", codename = "*", os = "One UI", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("Samsung", "Galaxy", "SM-"),
            displayName = "Samsung Galaxy 通用（SM-）"
        ),
        DeviceProfile(
            id = "$SOURCE#huawei", sourceFile = SOURCE,
            vendor = "huawei", brand = "HUAWEI", series = "*",
            model = "*Huawei*", codename = "*", os = "HarmonyOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("Huawei", "HarmonyOS"),
            displayName = "华为通用（Huawei）"
        ),
        DeviceProfile(
            id = "$SOURCE#huawei-caps", sourceFile = SOURCE,
            vendor = "huawei", brand = "HUAWEI", series = "*",
            model = "*HUAWEI*", codename = "*", os = "HarmonyOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("HUAWEI", "HarmonyOS"),
            displayName = "华为通用（HUAWEI）"
        ),
        DeviceProfile(
            id = "$SOURCE#oneplus", sourceFile = SOURCE,
            vendor = "oneplus", brand = "OnePlus", series = "*",
            model = "*OnePlus*", codename = "*", os = "ColorOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("OnePlus", "PJZ", "CPH"),
            displayName = "一加通用"
        ),
        DeviceProfile(
            id = "$SOURCE#oppo", sourceFile = SOURCE,
            vendor = "oppo", brand = "*", series = "*",
            model = "*OPPO*", codename = "*", os = "ColorOS", osVersion = "*",
            androidApi = "*", soc = "*", fingerprint = "*",
            imageKeywords = listOf("OPPO", "CPH", "PJD"),
            displayName = "OPPO 通用"
        )
    )
}
