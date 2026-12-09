package com.ortui.model

import com.ortui.data.ProfileMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinProfilesTest {
    @Test fun includesRealmeGt8Family() {
        val titles = BuiltinProfiles.essential.map { it.title }
        assertTrue(titles.contains("真我 GT8 Pro"))
        assertTrue(titles.contains("真我 GT8"))
        val pro = BuiltinProfiles.essential.first { it.title == "真我 GT8 Pro" }
        assertEquals("realme UI", pro.os)
        assertEquals("36", pro.androidApi)
        assertEquals("*", pro.soc)
    }

    @Test fun gt8ProMatchesWithoutBuildPropModelNoise() {
        val pro = BuiltinProfiles.essential.first { it.title == "真我 GT8 Pro" }
        val m = ProfileMatcher.matchOne(
            pro,
            mapOf(
                "vendor" to "realme", "brand" to "realme", "model" to "GT8 Pro",
                "os" to "realme UI", "os_version" to "7.0", "android_api" to "36",
                "soc" to "Snapdragon 8 Elite Gen 5"
            ),
            listOf("realme_GT8_Pro_full_ota.zip")
        )
        assertTrue(m.matched)
        assertTrue(m.hits.any { it.field == "model" })
        assertNotNull(ProfileMatcher.match(BuiltinProfiles.essential, mapOf(
            "vendor" to "realme", "brand" to "realme", "model" to "GT8 Pro"
        )))
    }

    @Test fun genericVendorFallbackStillMatchesWhenModelIsMissing() {
        val vivo = BuiltinProfiles.essential.first { it.title == "vivo X 系列" }
        val m = ProfileMatcher.matchOne(vivo, mapOf("vendor" to "vivo", "brand" to "vivo"))
        assertTrue(m.matched)
    }
}
