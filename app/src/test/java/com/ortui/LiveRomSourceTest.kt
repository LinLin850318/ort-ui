package com.ortui

import com.ortui.data.LiveRomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 附件列表是真 HTML：这里用 GitHub expanded_assets 的真实结构做样本。 */
class LiveRomSourceTest {

    private val source = LiveRomSource.sources.first()

    private val html = """
        <li class="Box-row">
          <a href="/phhusson/treble_experimentations/releases/download/v416/manifest.xml" rel="nofollow" class="wb-break-all">
            <span class="text-bold">manifest.xml</span>
          </a>
          <span class="text-bold color-fg-muted">245 KB</span>
        </li>
        <li class="Box-row">
          <a href="/phhusson/treble_experimentations/releases/download/v416/system-squeak-arm64-ab-vanilla.img.xz" rel="nofollow" class="wb-break-all">
            <span class="text-bold">system-squeak-arm64-ab-vanilla.img.xz</span>
          </a>
          <span class="text-bold color-fg-muted">702 MB</span>
        </li>
        <li class="Box-row">
          <a href="/phhusson/treble_experimentations/releases/download/v416/system-squeak-arm64-ab-gapps.img.xz" rel="nofollow" class="wb-break-all">
            <span class="text-bold">system-squeak-arm64-ab-gapps.img.xz</span>
          </a>
          <span class="text-bold color-fg-muted">1.2 GB</span>
        </li>
        <li class="Box-row">
          <a href="/other/repo/releases/download/v1/system-img.img" rel="nofollow">
            <span class="text-bold">system-img.img</span>
          </a>
          <span>10 MB</span>
        </li>
    """.trimIndent()

    @Test
    fun keeps_only_images_of_this_repo() {
        val entries = LiveRomSource.parse(source, "v416", html)
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.url!!.startsWith("https://github.com/phhusson/treble_experimentations/releases/download/v416/") })
        assertTrue(entries.none { it.title == "manifest.xml" })
    }

    @Test
    fun reads_sizes_and_variants() {
        val entries = LiveRomSource.parse(source, "v416", html)
        val vanilla = entries.first { it.title.contains("vanilla") }
        assertEquals(702L * 1024 * 1024, vanilla.sizeBytes)
        assertEquals("实时 · v416 · arm64 · vanilla", vanilla.note)
        val gapps = entries.first { it.title.contains("gapps") }
        assertEquals((1.2 * 1024 * 1024 * 1024).toLong(), gapps.sizeBytes)
        assertTrue(vanilla.downloadable)
    }
}
