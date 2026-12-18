package com.ortui

import com.ortui.data.LiveRomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 市场目录与实时源的硬约束：不能有编出来的地址，也不能把官网当直链。 */
class LiveCatalogTest {

    private val sources = LiveRomSource.sources

    @Test
    fun idsAreUnique() {
        val ids = sources.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }

    @Test
    fun githubSourcesLookLikeOwnerRepo() {
        val github = sources.filter { it.feed == LiveRomSource.Feed.GITHUB }
        assertTrue(github.isNotEmpty())
        github.forEach { source ->
            assertTrue("${source.id} repo 形状不对：${source.repo}", Regex("^[\\w.-]+/[\\w.-]+$").matches(source.repo))
            assertTrue(source.refreshable)
            assertTrue(source.page.isBlank())
        }
    }

    @Test
    fun pageAndVendorSourcesCarryHttpsPage() {
        sources.filter { it.feed != LiveRomSource.Feed.GITHUB }.forEach { source ->
            assertTrue("${source.id} 缺官方页", source.page.startsWith("https://"))
            assertFalse(source.refreshable)
            assertTrue(source.repo.isBlank())
        }
    }

    @Test
    fun catalogCoversRequestedSystems() {
        val labels = sources.map { it.label.lowercase() }
        listOf("infinity", "axion", "evolution", "crdroid", "lineage", "pixelos", "mistos",
            "lunaris", "originos", "flyme", "magicos", "miui", "hyperos", "coloros", "one ui", "aosp")
            .forEach { key ->
                assertTrue("目录里缺 $key", labels.any { it.contains(key) })
            }
    }

    @Test
    fun androidVersionRangesAreSane() {
        sources.forEach { source ->
            if (source.android.isBlank()) return@forEach
            val numbers = Regex("[0-9]{2}").findAll(source.android).map { it.value.toInt() }.toList()
            assertTrue("${source.id} 版本区间为空", numbers.isNotEmpty())
            numbers.forEach { assertTrue("${source.id} 版本越界：$it", it in 10..18) }
        }
    }

    @Test
    fun relativeLocationBecomesAbsolute() {
        val source = LiveRomSource
        assertEquals(
            "https://github.com/a/b/releases/tag/v1",
            source.absolute("https://github.com/a/b", "/a/b/releases/tag/v1")
        )
        assertEquals(
            "https://example.com/x",
            source.absolute("https://github.com/a", "https://example.com/x")
        )
    }
}
