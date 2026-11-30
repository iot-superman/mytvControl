package com.mytvcontrol.tvcontroller.core

/** 按鍵名稱和腳本語法與桌面版（common/tv.py）相同。 */
object Keys {
    val codes: Map<String, Int> = mapOf(
        "up" to 19, "down" to 20, "left" to 21, "right" to 22, "enter" to 23,
        "back" to 4, "home" to 3, "menu" to 82,
        "volup" to 24, "voldown" to 25, "mute" to 164,
        "play" to 85, "rewind" to 89, "forward" to 90,
        "chup" to 166, "chdown" to 167,
        "power" to 26, "wake" to 224, "sleep" to 223, "del" to 67,
    ) + (0..9).associate { "$it" to 7 + it }
}

sealed interface Step {
    data class Press(val key: String) : Step
    data class Wait(val seconds: Double) : Step
    data class Open(val target: String) : Step
}

const val MACRO_SLOTS = 5
private const val MAX_TOTAL = 1000

// open: 後面接套件名稱或網址
private val OPEN_TARGET = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+|[A-Za-z][A-Za-z0-9+.\\-]*://\\S+")

/** "open:com.x.tv wait:8 down*3" -> 步驟清單；寫錯時丟出 TvException。 */
fun parseSteps(text: String): List<Step> {
    val steps = mutableListOf<Step>()
    for (original in text.replace(',', ' ').replace('，', ' ').split(Regex("\\s+"))) {
        if (original.isEmpty()) continue
        if (original.startsWith("open:", ignoreCase = true)) {
            val target = original.substring(5) // 套件名稱分大小寫，不能轉小寫
            if (!OPEN_TARGET.matches(target)) throw TvException("open: 後面要接 App 套件名稱或網址：$original")
            steps += Step.Open(target)
            continue
        }
        val token = original.lowercase()
        if (token.startsWith("wait:")) {
            val number = token.removePrefix("wait:")
            val seconds = number.takeIf { Regex("[0-9]+(\\.[0-9]+)?").matches(it) }?.toDouble()
            if (seconds == null || seconds > 600) throw TvException("等待秒數需在 0–600：$token")
            steps += Step.Wait(seconds)
            continue
        }
        val name = token.substringBefore('*')
        if (name !in Keys.codes) throw TvException("不認識的按鍵：$name")
        var count = 1
        if ('*' in token) {
            count = token.substringAfter('*').toIntOrNull() ?: 0
            if (count !in 1..50) throw TvException("重複次數需為 1–50：$token")
        }
        repeat(count) { steps += Step.Press(name) }
    }
    return steps
}

data class Macro(
    val name: String,
    val steps: String = "",
    val app: String = "",
    val repeat: Int = 1,
    val gap: Double = 1.0,
) {
    val isEmpty get() = steps.isBlank() && app.isBlank()

    fun validated(index: Int): Macro {
        val clean = copy(name = name.trim().ifEmpty { "巨集 ${index + 1}" }, steps = steps.trim(), app = app.trim())
        if (clean.name.length > 30 || clean.steps.length > 1000 || clean.app.length > 300) throw TvException("內容太長")
        if (clean.app.any(Char::isWhitespace)) throw TvException("App 欄位不能有空白")
        if (repeat !in 1..99) throw TvException("重複次數需為 1–99")
        if (gap !in 0.1..30.0) throw TvException("按鍵間隔需為 0.1–30 秒")
        if (parseSteps(clean.steps).size.toLong() * repeat > MAX_TOTAL) {
            throw TvException("步驟乘上重複次數不能超過 $MAX_TOTAL")
        }
        return clean
    }

    companion object {
        fun default(index: Int) = Macro("巨集 ${index + 1}")
    }
}
