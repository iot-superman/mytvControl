package com.mytvcontrol.tvcontroller

import com.mytvcontrol.tvcontroller.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipInputStream

/** fixture.apk 由官方工具 aapt2 建立：名稱有英文和繁中、圖示有兩種解析度和一個向量版本。 */
class AppIconTest {
    private val entries: Map<String, ByteArray> = ZipInputStream(javaClass.getResourceAsStream("/fixture.apk")!!).use { zip ->
        generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
    }

    private inner class FakeSource(var base: String = "/data/app/x/base.apk") : ApkSource {
        val read = mutableListOf<String>()
        override fun apkPaths(packageName: String) = listOf(base)
        override fun apkEntry(apk: String, entry: String, limit: Int): ByteArray {
            read += entry
            return entries.getValue(entry)
        }
    }

    @Test fun readsLabelAndSharpestIcon() {
        val manifest = parseManifest(entries.getValue("AndroidManifest.xml"))
        assertTrue(manifest.ids.keys.containsAll(listOf("label", "icon", "banner")))
        val table = ResourceTable(entries.getValue("resources.arsc"))
        // label 指到另一個字串資源，而且要挑繁體中文
        assertEquals("台灣新聞台", table.label(manifest.ids.getValue("label")))
        val icon = table.bestImage(manifest.ids.getValue("icon"))!!
        assertTrue(icon, "xxhdpi" in icon && icon.endsWith(".png"))
        assertTrue(table.bestImage(manifest.ids.getValue("banner"))!!.contains("banner"))
    }

    @Test fun loaderCachesUntilAppUpdates() {
        val cache = Files.createTempDirectory("icons").toFile()
        try {
            val source = FakeSource()
            val loader = AppIconLoader(source, cache)
            val first = loader.load("com.example.fixture")
            assertEquals("台灣新聞台", first.label)
            assertEquals(0x89.toByte(), first.image[0])
            source.read.clear()
            assertArrayEquals(first.image, loader.load("com.example.fixture").image)
            assertTrue(source.read.isEmpty())
            source.base = "/data/app/y/base.apk"
            loader.load("com.example.fixture")
            assertTrue(source.read.isNotEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun damagedFilesFailCleanly() {
        for (bad in listOf(ByteArray(0), ByteArray(64) { 7 }, entries.getValue("resources.arsc").copyOf(100))) {
            val source = object : ApkSource {
                override fun apkPaths(packageName: String) = listOf("/a/base.apk")
                override fun apkEntry(apk: String, entry: String, limit: Int) = bad
            }
            val cache = Files.createTempDirectory("icons").toFile()
            try {
                // 壞資料只能得到 TvException 或空結果，不能讓 App 當掉
                try {
                    assertEquals(0, AppIconLoader(source, cache).load("a.b").image.size)
                } catch (_: TvException) {
                }
            } finally {
                cache.deleteRecursively()
            }
        }
    }
}
