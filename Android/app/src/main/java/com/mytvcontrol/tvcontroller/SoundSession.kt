package com.mytvcontrol.tvcontroller

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import com.mytvcontrol.tvcontroller.core.AdbScreen
import com.mytvcontrol.tvcontroller.core.AudioQueue
import com.mytvcontrol.tvcontroller.core.TvException
import com.mytvcontrol.tvcontroller.core.pumpPcm
import com.mytvcontrol.tvcontroller.core.withAudioStream
import java.io.File
import kotlin.concurrent.thread

private const val QUEUE_MS = 250               // 手機上最多積這麼多聲音

/**
 * 一次收聽：電視小程式的 PCM -> 手機喇叭。
 * 回呼都在背景執行緒；stop() 之後不再呼叫。onError 之後就結束。
 */
class SoundSession(
    private val host: String,
    private val keyDir: File,
    private val onStatus: (String) -> Unit,
    private val onStarted: () -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var stopped = false
    @Volatile private var adb: AdbScreen? = null

    private val worker = thread(name = "tv-audio") {
        try {
            AdbScreen(host, keyDir).use { connection ->
                adb = connection
                if (!stopped) connection.withAudioStream({ stopped }, onStatus, ::play)
            }
        } catch (e: Exception) {
            if (!stopped) onError(e.message ?: "聲音中斷")
        }
    }

    private fun play(input: java.io.InputStream, rate: Int) {
        val bytesPerSecond = rate * 4
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        // 這支手機播出來的聲音不讓別的程式再擷取，避免繞圈回音
        if (Build.VERSION.SDK_INT >= 29) attributes.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes.build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(maxOf(minimum, bytesPerSecond / 10))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val queue = AudioQueue(bytesPerSecond * QUEUE_MS / 1000)
        var receiving = true
        // 播放和接收分開：播放會卡住等喇叭，混在一起延遲會越積越多
        val speaker = thread(name = "tv-audio-out") {
            while (receiving && !stopped) {
                val chunk = queue.take(100) ?: continue
                if (track.write(chunk, 0, chunk.size) < 0) break
            }
        }
        try {
            track.play()
            if (!stopped) onStarted()
            pumpPcm(input, { stopped }, queue::put)
            if (!stopped) throw TvException("電視停止傳送聲音")
        } finally {
            receiving = false
            runCatching { track.pause(); track.flush() }
            speaker.join(1_000)
            track.release()
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        // 關閉連線讓讀取中的執行緒立刻結束
        thread { runCatching { adb?.close() } }
        worker.interrupt()
    }
}
