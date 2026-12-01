package com.mytvcontrol.tvcontroller.core

import dadb.AdbKeyPair
import dadb.AdbStream
import dadb.Dadb
import java.io.File

private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")

/** 透過網路 ADB 抓畫面、列出和開啟 App。電視要開啟網路偵錯。方法會阻塞。 */
class AdbScreen(host: String, keyDir: File, port: Int = 5555) : AutoCloseable, ApkSource {
    private val dadb: Dadb

    init {
        keyDir.mkdirs()
        val private = File(keyDir, "adbkey")
        val public = File(keyDir, "adbkey.pub")
        if (!private.exists() || !public.exists()) AdbKeyPair.generate(private, public)
        // 第一次連線要等使用者在電視上按「允許」，所以讀取逾時給長一點
        dadb = Dadb.create(host, port, AdbKeyPair.read(private, public), 5_000, 40_000)
    }

    private fun shell(command: String): String = guard { dadb.shell(command).allOutput }

    fun check() {
        shell("true")
    }

    fun screenshot(): ByteArray = guard {
        val data = dadb.open("exec:screencap -p").use { it.source.readByteArray() }
        // 部分裝置會在圖片前輸出警告文字
        val start = (0..minOf(data.size - PNG_MAGIC.size, 4096)).firstOrNull { offset ->
            PNG_MAGIC.indices.all { data[offset + it] == PNG_MAGIC[it] }
        } ?: throw TvException("截圖失敗：電視沒有回傳圖片")
        data.copyOfRange(start, data.size)
    }

    /** 電視畫面的 H.264 即時串流。實測約 0.5 秒開始有畫面，比 PNG 截圖（約 4.6 秒）快很多。 */
    fun openStream(width: Int, height: Int, bitRate: Int): AdbStream = guard {
        dadb.open("exec:screenrecord --output-format=h264 --size ${width}x$height --bit-rate $bitRate --time-limit 180 -")
    }

    // ---------- 即時聲音 ----------
    private fun audioDump(): String = shell("dumpsys package $AUDIO_PACKAGE | grep versionCode= || true")

    /** 電視上小程式的版本；沒安裝回傳 null。 */
    fun audioVersion(): Int? = audioVersionIn(audioDump())

    /** 電視上有沒有夠新的小程式。 */
    fun audioInstalled(): Boolean = audioUpToDate(audioDump())

    /** 把隨附的小程式裝到電視上。 */
    fun installAudio(apk: File) {
        val sdk = shell("getprop ro.build.version.sdk").trim().toIntOrNull()
        if (sdk != null && sdk < 29) throw TvException("即時聲音需要 Android 10 以上的電視")
        try {
            guard { dadb.install(apk, "-r") }
        } catch (e: TvException) {
            if ("INSTALL_FAILED_UPDATE_INCOMPATIBLE" !in e.message.orEmpty()) throw e
            throw TvException("電視上的舊版簽章不同，請先在電視的應用程式設定解除安裝「tv 聲音傳送」")
        }
    }

    /** 打開小程式，讓使用者在電視上同意傳送聲音。 */
    fun startAudioSender() {
        shell("am start -n $AUDIO_PACKAGE/.MainActivity")
    }

    /** 電視端沒在傳送時，這裡或第一次讀取會失敗。 */
    fun openAudio(): AdbStream = dadb.open(AUDIO_SOCKET)

    override fun apkPaths(packageName: String): List<String> {
        if (!PACKAGE_NAME.matches(packageName)) throw TvException("App 套件名稱格式錯誤")
        return shell("pm path $packageName").lines()
            .mapNotNull { line -> line.trim().takeIf { it.startsWith("package:") }?.removePrefix("package:") }
    }

    override fun apkEntry(apk: String, entry: String, limit: Int): ByteArray = guard {
        // 檔名放進單引號，電視的 shell 才不會解讀裡面的字元
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        dadb.open("exec:unzip -p ${quote(apk)} ${quote(entry)}").use { stream ->
            if (stream.source.request(limit + 1L)) throw TvException("安裝檔內容過大，略過")
            stream.source.readByteArray()
        }
    }

    fun packages(): List<String> = shell("pm list packages -3").lines()
        .mapNotNull { line -> line.trim().takeIf { it.startsWith("package:") }?.removePrefix("package:") }
        .filter(PACKAGE_NAME::matches)
        .sorted()

    fun launch(packageName: String) {
        if (!PACKAGE_NAME.matches(packageName)) throw TvException("App 套件名稱格式錯誤")
        val categories = listOf("android.intent.category.LEANBACK_LAUNCHER", "android.intent.category.LAUNCHER")
        val opened = categories.any { "Events injected: 1" in shell("monkey -p $packageName -c $it 1") }
        if (!opened) throw TvException("無法開啟 $packageName")
    }

    private fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: TvException) {
        throw e
    } catch (e: Exception) {
        throw TvException("ADB 連線失敗。請確認電視已開啟網路偵錯，並在電視上按「一律允許」（${e.message}）")
    }

    override fun close() {
        runCatching { dadb.close() }
    }
}
