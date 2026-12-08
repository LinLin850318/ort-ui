package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlistTest {

    @Test
    fun xmlPlistIsParsed() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0">
            <dict>
              <key>ProductVersion</key><string>17.5.1</string>
              <key>ProductBuildVersion</key><string>21F90</string>
              <key>SupportedProductTypes</key>
              <array><string>iPhone15,2</string><string>iPhone15,3</string></array>
              <key>Count</key><integer>42</integer>
              <key>Enabled</key><true/>
            </dict>
            </plist>
        """.trimIndent().toByteArray()
        val map = Plist.parse(xml) as Map<*, *>
        assertEquals("17.5.1", map["ProductVersion"])
        assertEquals("21F90", map["ProductBuildVersion"])
        assertEquals(listOf("iPhone15,2", "iPhone15,3"), map["SupportedProductTypes"])
        assertEquals(42L, map["Count"])
        assertEquals(true, map["Enabled"])
    }

    @Test
    fun binaryPlistIsParsed() {
        // plistlib.dumps({"ProductVersion": "17.5.1", "ProductBuildVersion": "21F90",
        //   "SupportedProductTypes": ["iPhone15,2", "iPhone15,3"],
        //   "Nested": {"Answer": 42}}, fmt=FMT_BINARY)
        val hex = "62706c6973743030d4010203040508090a564e65737465645f101350726f64756374" +
            "4275696c6456657273696f6e5e50726f6475637456657273696f6e5f1015537570706f72" +
            "74656450726f647563745479706573d1060756416e73776572102a553231463930563137" +
            "2e352e31a20b0c5a6950686f6e6531352c325a6950686f6e6531352c330811182e3d55" +
            "585f61676e717c0000000000000101000000000000000d000000000000000000000000" +
            "00000087"
        val bytes = ByteArray(hex.length / 2) {
            hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
        val map = Plist.parse(bytes) as Map<*, *>
        assertEquals("17.5.1", map["ProductVersion"])
        assertEquals("21F90", map["ProductBuildVersion"])
        assertEquals(listOf("iPhone15,2", "iPhone15,3"), map["SupportedProductTypes"])
        val nested = map["Nested"] as Map<*, *>
        assertEquals(42L, nested["Answer"])
        assertTrue(map.isNotEmpty())
    }
}
