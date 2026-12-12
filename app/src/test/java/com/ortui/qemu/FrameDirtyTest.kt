package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 脏矩形并集：RFB 每次只改一小块，GL 只上传这一块。 */
class FrameDirtyTest {

    @Test
    fun emptyTakeReturnsNull() {
        assertNull(FrameDirty().take())
    }

    @Test
    fun singleRectIsKeptAsIs() {
        val dirty = FrameDirty()
        dirty.add(10, 20, 30, 40, 800, 600)
        val rect = dirty.take()!!
        assertEquals(10, rect.left)
        assertEquals(20, rect.top)
        assertEquals(40, rect.right)
        assertEquals(60, rect.bottom)
        assertEquals(30, rect.width)
        assertEquals(40, rect.height)
    }

    @Test
    fun rectsAreMergedIntoUnion() {
        val dirty = FrameDirty()
        dirty.add(10, 10, 10, 10, 800, 600)
        dirty.add(100, 200, 10, 10, 800, 600)
        val rect = dirty.take()!!
        assertEquals(10, rect.left)
        assertEquals(10, rect.top)
        assertEquals(110, rect.right)
        assertEquals(210, rect.bottom)
    }

    @Test
    fun takeClearsPending() {
        val dirty = FrameDirty()
        dirty.add(1, 1, 2, 2, 100, 100)
        dirty.take()
        assertNull(dirty.take())
    }

    @Test
    fun clippedToFrameBounds() {
        val dirty = FrameDirty()
        dirty.add(-5, -5, 20, 20, 100, 100)
        val rect = dirty.take()!!
        assertEquals(0, rect.left)
        assertEquals(0, rect.top)
        assertEquals(15, rect.right)
        assertEquals(15, rect.bottom)
    }

    @Test
    fun fullyOutsideIsIgnored() {
        val dirty = FrameDirty()
        dirty.add(200, 200, 10, 10, 100, 100)
        assertNull(dirty.take())
        dirty.add(0, 0, 0, 10, 100, 100)
        assertNull(dirty.take())
    }

    @Test
    fun addAllCoversFrame() {
        val dirty = FrameDirty()
        dirty.addAll(320, 240)
        val rect = dirty.take()!!
        assertEquals(320, rect.width)
        assertEquals(240, rect.height)
    }
}