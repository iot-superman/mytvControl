package com.mytvcontrol.tvcontroller.core

import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 電視上的「tv 聲音傳送」小程式（原始碼在 Android/tvaudio）。 */
const val AUDIO_PACKAGE = "com.mytvcontrol.tvaudio"
const val AUDIO_SOCKET = "localabstract:mytvaudio"

/** Android/tvaudio 的 versionCode；電視上比這舊就要更新。 */
const val AUDIO_REQUIRED_VERSION = 2

/** 從 `dumpsys package` 的輸出取出小程式版本；沒安裝回傳 null。 */
fun audioVersionIn(dumpsys: String): Int? =
    Regex("versionCode=(\\d+)").find(dumpsys)?.groupValues?.get(1)?.toIntOrNull()

/** 電視上的小程式夠不夠新。 */
fun audioUpToDate(dumpsys: String): Boolean = (audioVersionIn(dumpsys) ?: 0) >= AUDIO_REQUIRED_VERSION

private const val CONSENT_TIMEOUT_MS = 90_000L // 等使用者在電視上按「允許」
private const val PROBE_SECONDS = 2

/**
 * 連上電視的聲音通道後呼叫 use(串流, 取樣率)。電視端沒在傳送時先打開小程式，等使用者在電視上同意。
 * stopped() 為真時直接返回。
 */
fun AdbScreen.withAudioStream(
    stopped: () -> Boolean,
    onStatus: (String) -> Unit,
    use: (InputStream, Int) -> Unit,
) {
    val deadline = System.currentTimeMillis() + CONSENT_TIMEOUT_MS
    var asked = false
    while (!stopped()) {
        val stream = runCatching { openAudio() }.getOrNull()
        if (stream != null) {
            stream.use {
                val input = it.source.inputStream()
                val rate = readAudioRate(input)
                if (rate != null) {
                    use(input, rate)
                    return
                }
            }
        }
        if (stopped()) return
        if (!asked) {
            startAudioSender()
            onStatus("請看電視畫面，按「允許／立即開始」")
            asked = true
        }
        if (System.currentTimeMillis() > deadline) throw TvException("等不到電視同意傳送聲音")
        Thread.sleep(1_000)
    }
}

/** 16-bit little-endian PCM 的最大音量；0 代表全是靜音。 */
fun pcmPeak(data: ByteArray): Int = (0 until data.size - 1 step 2).maxOfOrNull { i ->
    kotlin.math.abs(((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt())
} ?: 0

/** 收一小段聲音確認整條路是通的，回傳最大音量。不播放。被取消時回傳 null。 */
fun AdbScreen.probeAudio(stopped: () -> Boolean, onStatus: (String) -> Unit): Int? {
    var result: Int? = null
    withAudioStream(stopped, onStatus) { input, rate ->
        val wanted = rate * 4 * PROBE_SECONDS
        var received = 0
        var peak = 0
        pumpPcm(input, { stopped() || received >= wanted }) {
            received += it.size
            peak = maxOf(peak, pcmPeak(it))
        }
        if (stopped()) return@withAudioStream
        if (received < wanted) throw TvException("電視停止傳送聲音")
        result = peak
    }
    return result
}

/**
 * 讀串流開頭："MTA1" + 4 位元組取樣率。
 * 回傳 null 代表電視端沒在傳送（連線一開就被關掉）。
 */
fun readAudioRate(input: InputStream): Int? {
    val header = ByteArray(8)
    var filled = 0
    while (filled < header.size) {
        val count = try {
            input.read(header, filled, header.size - filled)
        } catch (_: java.io.IOException) {
            return null
        }
        if (count < 0) return null
        filled += count
    }
    val magic = String(header, 0, 4, Charsets.US_ASCII)
    val rate = (4 until 8).fold(0) { value, i -> (value shl 8) or (header[i].toInt() and 0xFF) }
    // 滿了的回覆裡，後 4 位元組是上限台數
    if (magic == "MTAF") throw TvException("電視聲音已經有 $rate 台裝置在收聽，請先關掉其中一台")
    if (magic != "MTA1") throw TvException("聲音資料格式不符，請重新安裝電視上的「tv 聲音傳送」")
    if (rate !in 8000..192000) throw TvException("聲音取樣率不正確")
    return rate
}

/**
 * 接收和播放之間的緩衝。超過上限就丟掉最舊的，聲音才不會越落越後面。
 * 放進來的每段都必須是完整的取樣點（4 的倍數），丟掉整段才不會左右聲道錯位。
 */
class AudioQueue(private val maxBytes: Int) {
    private val chunks = ArrayDeque<ByteArray>()
    private var size = 0
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()

    fun put(chunk: ByteArray) = lock.withLock {
        chunks.addLast(chunk)
        size += chunk.size
        while (size > maxBytes && chunks.size > 1) size -= chunks.removeFirst().size
        arrived.signal()
    }

    /** 沒有資料時最多等 waitMs，仍沒有就回傳 null。 */
    fun take(waitMs: Long): ByteArray? = lock.withLock {
        if (chunks.isEmpty()) arrived.await(waitMs, TimeUnit.MILLISECONDS)
        chunks.removeFirstOrNull()?.also { size -= it.size }
    }
}

/** 一直讀到串流結束或 stopped()；交出去的每段都是 4 的倍數。 */
fun pumpPcm(input: InputStream, stopped: () -> Boolean, onChunk: (ByteArray) -> Unit) {
    val buffer = ByteArray(16 * 1024)
    var kept = 0
    while (!stopped()) {
        val count = input.read(buffer, kept, buffer.size - kept)
        if (count < 0) return
        val total = kept + count
        val whole = total - total % 4
        if (whole > 0) onChunk(buffer.copyOf(whole))
        buffer.copyInto(buffer, 0, whole, total)
        kept = total - whole
    }
}
