package com.mytvcontrol.tvcontroller.core

import java.io.File

/** App 的顯示名稱和圖示（image 是 PNG/WebP/JPEG 原始內容，沒有可用圖片時是空的）。 */
class AppInfo(val label: String, val image: ByteArray)

/** 讀安裝檔需要的兩個動作；AdbScreen 實作它，測試時可換假的。 */
interface ApkSource {
    fun apkPaths(packageName: String): List<String>
    fun apkEntry(apk: String, entry: String, limit: Int): ByteArray
}

private const val MAX_TABLE = 40 * 1024 * 1024
private const val MAX_IMAGE = 3 * 1024 * 1024

private fun isImage(data: ByteArray): Boolean {
    fun starts(vararg head: Int) = data.size > 12 && head.indices.all { data[it] == head[it].toByte() }
    return starts(0x89, 0x50, 0x4E, 0x47) || starts(0xFF, 0xD8, 0xFF) ||
        (starts(0x52, 0x49, 0x46, 0x46) && String(data, 8, 4, Charsets.US_ASCII) == "WEBP")
}

/** 不下載整個 APK：用電視內建的 unzip 只取需要的檔案，結果快取在手機上。 */
class AppIconLoader(private val source: ApkSource, private val cacheDir: File) {

    fun load(packageName: String): AppInfo {
        // base.apk 排最前面
        val paths = source.apkPaths(packageName).sortedBy { !it.endsWith("/base.apk") }
        if (paths.isEmpty()) throw TvException("找不到 $packageName 的安裝檔")
        cached(packageName, paths[0])?.let { return it }

        val tables = mutableMapOf<String, ResourceTable>()
        fun table(apk: String) = tables.getOrPut(apk) {
            ResourceTable(source.apkEntry(apk, "resources.arsc", MAX_TABLE))
        }
        val info = try {
            val manifest = parseManifest(source.apkEntry(paths[0], "AndroidManifest.xml", MAX_TABLE))
            val label = manifest.literalLabel ?: manifest.ids["label"]?.let { table(paths[0]).label(it) }
            AppInfo(label ?: "", findImage(paths, manifest, ::table))
        } catch (e: TvException) {
            throw e
        } catch (e: RuntimeException) { // 格式不符或檔案不完整
            throw TvException("無法解析 $packageName")
        }
        save(packageName, paths[0], info)
        return info
    }

    private fun findImage(paths: List<String>, manifest: ManifestInfo, table: (String) -> ResourceTable): ByteArray {
        // 依序試圖示、圓形圖示，最後用橫幅圖
        for (name in listOf("icon", "roundIcon", "banner")) {
            val id = manifest.ids[name] ?: continue
            for (apk in paths) { // 有些 App 的圖放在分割安裝檔（split APK）
                // 語言、CPU 分割檔不會有圖示
                if (apk != paths[0] && "split_config" in apk && !apk.endsWith("dpi.apk")) continue
                val file = table(apk).bestImage(id) ?: continue
                val data = source.apkEntry(apk, file, MAX_IMAGE)
                if (isImage(data)) return data
            }
        }
        return ByteArray(0)
    }

    // App 更新後安裝路徑會變，所以用路徑判斷快取是否還有效
    private fun cached(packageName: String, key: String): AppInfo? = runCatching {
        val lines = File(cacheDir, "$packageName.txt").readText().split('\n', limit = 2)
        if (lines[0] != key) null else AppInfo(lines[1], File(cacheDir, "$packageName.img").readBytes())
    }.getOrNull()

    private fun save(packageName: String, key: String, info: AppInfo) {
        runCatching {
            cacheDir.mkdirs()
            File(cacheDir, "$packageName.img").writeBytes(info.image)
            File(cacheDir, "$packageName.txt").writeText("$key\n${info.label}")
        }
    }
}
