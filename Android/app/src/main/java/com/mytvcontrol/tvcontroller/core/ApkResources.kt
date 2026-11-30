package com.mytvcontrol.tvcontroller.core

/**
 * 解析 APK 裡的二進位 AndroidManifest.xml 和 resources.arsc，只取 App 名稱和圖示用得到的部分。
 * 格式定義見 AOSP 的 ResourceTypes.h。輸入來自電視上的檔案，所有讀取都檢查範圍。
 */
private class Bytes(val data: ByteArray) {
    fun u8(at: Int) = data[at].toInt() and 0xFF
    fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    fun int(at: Int) = u16(at) or (u16(at + 2) shl 16)
}

private const val CHUNK_STRING_POOL = 0x0001
private const val CHUNK_XML_START = 0x0102
private const val CHUNK_XML_RESOURCE_MAP = 0x0180
private const val CHUNK_PACKAGE = 0x0200
private const val CHUNK_TYPE = 0x0201
private const val TYPE_REFERENCE = 0x01
private const val TYPE_STRING = 0x03

/** 逐一走過 from 到 to 之間的區塊；大小不合理就停。 */
private inline fun Bytes.chunks(from: Int, to: Int, action: (type: Int, start: Int, headerSize: Int, size: Int) -> Unit) {
    var at = from
    while (at + 8 <= to) {
        val header = u16(at + 2)
        val size = int(at + 4)
        if (header < 8 || size < header || size > to - at) break
        action(u16(at), at, header, size)
        at += size
    }
}

private class StringPool(private val b: Bytes, private val start: Int) {
    private val count = b.int(start + 8)
    private val utf8 = b.int(start + 16) and 0x100 != 0
    private val stringsStart = start + b.int(start + 20)
    private val offsets = start + b.u16(start + 2)

    operator fun get(index: Int): String? {
        if (index < 0 || index >= count) return null
        var at = stringsStart + b.int(offsets + index * 4)
        return if (utf8) {
            // 先是字元數、再是位元組數，各占 1 或 2 個位元組
            at += if (b.u8(at) and 0x80 != 0) 2 else 1
            var length = b.u8(at++)
            if (length and 0x80 != 0) length = ((length and 0x7F) shl 8) or b.u8(at++)
            String(b.data, at, length, Charsets.UTF_8)
        } else {
            var length = b.u16(at)
            at += 2
            if (length and 0x8000 != 0) {
                length = ((length and 0x7FFF) shl 16) or b.u16(at)
                at += 2
            }
            String(b.data, at, length * 2, Charsets.UTF_16LE)
        }
    }
}

/** <application> 上我們需要的屬性：資源編號，或直接寫死的名稱。 */
data class ManifestInfo(val ids: Map<String, Int>, val literalLabel: String?)

private val ATTRIBUTE_IDS = mapOf(
    0x01010001 to "label", 0x01010002 to "icon", 0x010103f2 to "banner", 0x0101052c to "roundIcon",
)

fun parseManifest(data: ByteArray): ManifestInfo {
    val b = Bytes(data)
    var pool: StringPool? = null
    var resourceMap = intArrayOf()
    val ids = mutableMapOf<String, Int>()
    var literal: String? = null
    b.chunks(b.u16(2), data.size) { type, start, header, size ->
        when (type) {
            CHUNK_STRING_POOL -> pool = StringPool(b, start)
            CHUNK_XML_RESOURCE_MAP -> resourceMap = IntArray((size - header) / 4) { b.int(start + header + it * 4) }
            CHUNK_XML_START -> {
                val element = start + header
                if (pool?.get(b.int(element + 4)) == "application") {
                    var attribute = element + b.u16(element + 8)
                    val width = b.u16(element + 10)
                    repeat(b.u16(element + 12)) {
                        val nameIndex = b.int(attribute + 4)
                        // 有些 App 混淆掉屬性名稱，所以用系統資源編號認
                        val name = resourceMap.getOrNull(nameIndex)?.let(ATTRIBUTE_IDS::get)
                        val valueType = b.u8(attribute + 15)
                        val value = b.int(attribute + 16)
                        if (name != null && valueType == TYPE_REFERENCE) ids[name] = value
                        if (name == "label" && valueType == TYPE_STRING) literal = pool?.get(value)
                        attribute += width
                    }
                }
            }
        }
    }
    return ManifestInfo(ids, literal)
}

data class ResourceValue(val density: Int, val language: String, val country: String, val type: Int, val data: Int, val text: String?)

class ResourceTable(data: ByteArray) {
    private val b = Bytes(data)

    private fun find(id: Int): List<ResourceValue> {
        val packageId = id ushr 24
        val typeId = (id ushr 16) and 0xFF
        val entryId = id and 0xFFFF
        var pool: StringPool? = null
        val found = mutableListOf<ResourceValue>()
        b.chunks(b.u16(2), b.data.size) { type, start, header, size ->
            if (type == CHUNK_STRING_POOL) pool = StringPool(b, start)
            if (type == CHUNK_PACKAGE && b.int(start + 8) == packageId) {
                b.chunks(start + header, start + size) { child, at, childHeader, childSize ->
                    if (child == CHUNK_TYPE && b.u8(at + 8) == typeId) {
                        readEntry(at, childHeader, childSize, entryId, pool)?.let(found::add)
                    }
                }
            }
        }
        return found
    }

    private fun readEntry(chunk: Int, header: Int, size: Int, entryId: Int, pool: StringPool?): ResourceValue? {
        val flags = b.u8(chunk + 9)
        val count = b.int(chunk + 12)
        val entries = chunk + b.int(chunk + 16)
        val table = chunk + header
        val offset: Int = when {
            flags and 0x01 != 0 -> { // 稀疏格式：只列出有值的 (編號, 位移/4)
                (0 until count).firstOrNull { b.u16(table + it * 4) == entryId }
                    ?.let { b.u16(table + it * 4 + 2) * 4 } ?: return null
            }
            entryId >= count -> return null
            flags and 0x02 != 0 -> { // 16 位元位移
                val short = b.u16(table + entryId * 2)
                if (short == 0xFFFF) return null else short * 4
            }
            else -> b.int(table + entryId * 4).also { if (it == -1) return null }
        }
        val entry = entries + offset
        if (offset < 0 || entry + 8 > chunk + size) return null
        val entryFlags = b.u16(entry + 2)
        val valueType: Int
        val value: Int
        when {
            entryFlags and 0x0008 != 0 -> { // 精簡格式：型別放在旗標高位元組
                valueType = entryFlags ushr 8
                value = b.int(entry + 4)
            }
            entryFlags and 0x0001 != 0 -> return null // 陣列、樣式
            else -> {
                val at = entry + b.u16(entry)
                valueType = b.u8(at + 3)
                value = b.int(at + 4)
            }
        }
        val config = chunk + 20
        fun code(at: Int) = if (b.u8(at) == 0) "" else "${b.u8(at).toChar()}${b.u8(at + 1).toChar()}"
        return ResourceValue(
            density = b.u16(config + 14), language = code(config + 8), country = code(config + 10),
            type = valueType, data = value, text = if (valueType == TYPE_STRING) pool?.get(value) else null,
        )
    }

    /** 取得所有設定下的值，順著「指到另一個資源」的參照走到底。 */
    fun values(id: Int, depth: Int = 0): List<ResourceValue> = find(id).flatMap { value ->
        if (value.type == TYPE_REFERENCE && value.data != 0 && depth < 4) values(value.data, depth + 1)
        else listOf(value)
    }

    /** 名稱優先順序：繁體中文、預設、其他中文、英文。 */
    fun label(id: Int): String? {
        val texts = values(id).filter { !it.text.isNullOrBlank() }
        return (texts.firstOrNull { it.language == "zh" && it.country == "TW" }
            ?: texts.firstOrNull { it.language == "" }
            ?: texts.firstOrNull { it.language == "zh" }
            ?: texts.firstOrNull { it.language == "en" }
            ?: texts.firstOrNull())?.text
    }

    /** 最清楚的點陣圖檔；XML 向量圖示手機沒辦法脫離原 App 顯示。 */
    fun bestImage(id: Int): String? = values(id)
        .filter { value ->
            val path = value.text?.lowercase() ?: return@filter false
            listOf(".png", ".webp", ".jpg", ".jpeg").any(path::endsWith)
        }
        .maxByOrNull { if (it.density >= 0xFFFE) 0 else it.density }
        ?.text
        // unzip 會把這些當萬用字元，開頭是 - 會被當成參數
        ?.takeIf { path -> !path.startsWith("-") && path.none { it in "*?[]\\'" } }
}
