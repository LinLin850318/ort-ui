package com.ortui.hal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePolicyTest {

    @Test
    fun `default is real for everything`() {
        val p = DevicePolicy()
        assertEquals(AccessMode.REAL, p.mode(GuestDevice.CAMERA))
        assertTrue(p.allows(GuestDevice.CAMERA))
        assertFalse(p.mocks(GuestDevice.CAMERA))
    }

    @Test
    fun `deny closes the channel entirely`() {
        val p = DevicePolicy().with(GuestDevice.CAMERA, AccessMode.DENY)
        assertFalse(p.openChannels().contains(HalProtocol.CH_CAMERA))
        assertTrue(p.mockedChannels().isEmpty())
        assertTrue(p.capabilities().contains("camera:deny"))
    }

    @Test
    fun `mock keeps channel open but reports mock`() {
        val p = DevicePolicy().with(GuestDevice.SENSORS, AccessMode.MOCK)
        assertTrue(p.openChannels().contains(HalProtocol.CH_SENSORS))
        assertTrue(p.mockedChannels().contains(HalProtocol.CH_SENSORS))
        assertTrue(p.capabilities().contains("sensors:mock"))
    }

    @Test
    fun `mock sensor sample is decoded as steady device`() {
        val p = DevicePolicy().with(GuestDevice.SENSORS, AccessMode.MOCK)
        val payload = p.mockSensorSample(1234L)
        // 8 个 float：accel xyz + gyro xyz + lux + proximity
        val f = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0f, f.float, 0.001f)
        assertEquals(0f, f.float, 0.001f)
        assertEquals(9.81f, f.float, 0.001f)
    }

    @Test
    fun `serialize round trips`() {
        val p = DevicePolicy().with(GuestDevice.MIC, AccessMode.DENY)
            .with(GuestDevice.LOCATION, AccessMode.MOCK)
        val back = DevicePolicy.parse(p.serialize())
        assertEquals(AccessMode.DENY, back.mode(GuestDevice.MIC))
        assertEquals(AccessMode.MOCK, back.mode(GuestDevice.LOCATION))
        assertEquals(AccessMode.REAL, back.mode(GuestDevice.CAMERA))
    }
}
