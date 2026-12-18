package com.ortui.hal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HalProtocolTest {

    @Test
    fun `frame roundtrip keeps channel type seq and payload`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val decoder = HalProtocol.Decoder()
        val frames = decoder.feed(HalProtocol.frame(HalProtocol.CH_SENSORS, HalProtocol.T_SENSOR, payload, 7))
        assertEquals(1, frames.size)
        assertEquals(HalProtocol.CH_SENSORS, frames[0].channel)
        assertEquals(HalProtocol.T_SENSOR, frames[0].type)
        assertEquals(7, frames[0].seq)
        assertArrayEquals(payload, frames[0].payload)
    }

    @Test
    fun `decoder survives split and coalesced reads`() {
        val a = HalProtocol.frame(HalProtocol.CH_AUDIO_OUT, HalProtocol.T_AUDIO_PCM, ByteArray(100) { 9 })
        val b = HalProtocol.frame(HalProtocol.CH_CONTROL, HalProtocol.T_PING, byteArrayOf(0x42), 3)
        val all = a + b
        val decoder = HalProtocol.Decoder()
        assertTrue(decoder.feed(all, 0, 7).isEmpty())
        assertTrue(decoder.feed(all, 7, 40).isEmpty())
        val rest = decoder.feed(all, 47, all.size - 47)
        assertEquals(2, rest.size)
        assertEquals(HalProtocol.CH_AUDIO_OUT, rest[0].channel)
        assertEquals(100, rest[0].payload.size)
        assertEquals(HalProtocol.T_PING, rest[1].type)
        assertEquals(3, rest[1].seq)
    }

    @Test(expected = HalProtocol.MalformedFrameException::class)
    fun `wrong magic is rejected instead of silently resyncing`() {
        val broken = HalProtocol.frame(HalProtocol.CH_CAMERA, HalProtocol.T_PING).copyOf()
        broken[0] = 0
        HalProtocol.Decoder().feed(broken)
    }

    @Test
    fun `oversize payload is rejected`() {
        try {
            HalProtocol.frame(HalProtocol.CH_CAMERA, HalProtocol.T_CAMERA_JPEG, ByteArray(HalProtocol.MAX_PAYLOAD + 1))
            throw AssertionError("超限 payload 应当被拒绝")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
    }

    @Test
    fun `sensor sample encodes eight floats and timestamp`() {
        val sample = HalProtocol.sensorSample(
            floatArrayOf(0.1f, 0.2f, 9.8f),
            floatArrayOf(0.01f, -0.02f, 0.03f),
            120f,
            5f,
            123456789L
        )
        val decoded = HalProtocol.readSensorSample(sample)
        assertNotNull(decoded)
        decoded!!
        assertEquals(0.1f, decoded.accel[0], 0.0001f)
        assertEquals(9.8f, decoded.accel[2], 0.0001f)
        assertEquals(-0.02f, decoded.gyro[1], 0.0001f)
        assertEquals(120f, decoded.lux, 0.0001f)
        assertEquals(5f, decoded.proximity, 0.0001f)
        assertEquals(123456789L, decoded.timestampNanos)
    }

    @Test
    fun `caps roundtrip`() {
        val caps = HalProtocol.parseCaps(
            HalProtocol.caps(listOf("proto=1", "audio-out=48000/2/16", "camera=jpeg"))
        )
        assertEquals("1", caps["proto"])
        assertEquals("48000/2/16", caps["audio-out"])
        assertEquals("jpeg", caps["camera"])
    }

    @Test
    fun `short payload is padded reads as null`() {
        assertEquals(null, HalProtocol.readSensorSample(ByteArray(8)))
    }
}