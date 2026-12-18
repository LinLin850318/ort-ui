package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fallback order and user-visible reasons of the VNC display paths. */
class VncDisplayFallbackTest {

    @Test
    fun nativeTimeoutFallsBackToSelfWrittenWebClient() {
        val fallback = VncDisplayFallback()
        assertEquals(VncDisplayFallback.Path.NATIVE, fallback.path)
        assertEquals(VncDisplayFallback.Path.WEB_CUSTOM, fallback.nativeTimedOut())
        assertEquals("原生 RFB 30s 内没有画面", fallback.reason)
    }

    @Test
    fun webFailureFallsBackToNoVnc() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        assertEquals(VncDisplayFallback.Path.NOVNC, fallback.webFailed("自研 WebView RFB 失败：boom"))
        assertEquals("自研 WebView RFB 失败：boom", fallback.reason)
    }

    @Test
    fun noVncFailureKeepsTheLastPathAndUpdatesTheReason() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        fallback.webFailed("web failed")
        fallback.noVncFailed("noVNC 加载失败：404")
        assertEquals(VncDisplayFallback.Path.NOVNC, fallback.path)
        assertEquals("noVNC 加载失败：404", fallback.reason)
    }

    @Test
    fun connectedWebClientIsNotTimedOut() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        fallback.webConnected()
        assertTrue(fallback.webReady)
        assertEquals("自研 WebView RFB 已连接", fallback.reason)
        assertEquals(VncDisplayFallback.Path.WEB_CUSTOM, fallback.webTimedOut())
        assertEquals("自研 WebView RFB 已连接", fallback.reason)
    }

    @Test
    fun webTimeoutWithoutConnectionFallsBackToNoVnc() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        assertFalse(fallback.webReady)
        assertEquals(VncDisplayFallback.Path.NOVNC, fallback.webTimedOut())
        assertEquals("自研 WebView RFB 20s 内没有画面", fallback.reason)
    }

    @Test
    fun repeatedNativeFailuresNeverMoveBackwards() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        fallback.webFailed("web failed")
        assertEquals(VncDisplayFallback.Path.NOVNC, fallback.nativeFailed("late native failure"))
        assertEquals("web failed", fallback.reason)
    }

    @Test
    fun lateWebFailureAfterNoVncOnlyUpdatesTheReason() {
        val fallback = VncDisplayFallback()
        fallback.nativeTimedOut()
        fallback.webFailed("web failed")
        assertEquals(VncDisplayFallback.Path.NOVNC, fallback.webFailed("late web failure"))
        assertEquals("late web failure", fallback.reason)
    }
}
