package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ProtoGroupTest {
    @Test fun skipsDeprecatedStartGroupAndItsEndGroup() {
        // field 1 varint 2, then field 3 start-group, field 1 varint 7, nested field 3
        // start-group with field 1 varint 8 and end-group, then end-group, then field 2 varint 9.
        val bytes = byteArrayOf(
            0x08, 0x02,                   // field 1 = 2
            0x1B,                         // field 3, wire 3 (start group)
            0x08, 0x07,                   //   field 1 = 7
            0x1B, 0x08, 0x08, 0x1C,       //   nested field 3 group
            0x1C,                         // end of outer group
            0x10, 0x09                    // field 2 = 9
        )
        val proto = PayloadExtractor.Proto(bytes)
        assertEquals(1, proto.tag().first)
        assertEquals(2L, proto.varint())
        val group = proto.tag()
        assertEquals(3, group.first)
        assertEquals(3, group.second)
        proto.skip(group.second)
        val after = proto.tag()
        assertEquals(2, after.first)
        assertEquals(9L, proto.varint())
    }
}
