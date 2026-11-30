package com.mytvcontrol.tvcontroller.ui

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.mytvcontrol.tvcontroller.core.AdbScreen
import com.mytvcontrol.tvcontroller.core.NalSplitter
import com.mytvcontrol.tvcontroller.core.pumpNals
import java.io.File
import kotlin.concurrent.thread

private const val WIDTH = 960
private const val HEIGHT = 540
private const val BIT_RATE = 2_000_000

/** 一條即時畫面：電視 screenrecord 的 H.264 串流 -> 手機硬體解碼 -> 畫在 surface 上。 */
private class VideoSession(
    private val host: String,
    private val keyDir: File,
    private val surface: Surface,
    private val onFrame: () -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var stopped = false
    @Volatile private var adb: AdbScreen? = null
    private val main = Handler(Looper.getMainLooper())

    private val worker = thread(name = "tv-video") {
        try {
            AdbScreen(host, keyDir).use { connection ->
                adb = connection
                // screenrecord 每次最多錄 3 分鐘；畫面靜止超過 ADB 的 40 秒讀取逾時也會結束。
                // 兩種情況都再開一次（新串流馬上送最新畫面），順便當作斷線的保險
                while (!stopped) {
                    if (!playOnce(connection) && !stopped) throw IllegalStateException("電視沒有送出影像")
                }
            }
        } catch (e: Exception) {
            if (!stopped) main.post { if (!stopped) onError(e.message ?: "即時畫面中斷") }
        } finally {
            surface.release()
        }
    }

    private fun playOnce(connection: AdbScreen): Boolean {
        var rendered = false
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT)
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var timestamp = 0L
            fun drain() {
                while (!stopped) {
                    val index = codec.dequeueOutputBuffer(info, 0)
                    if (index >= 0) {
                        codec.releaseOutputBuffer(index, true)
                        if (!rendered) {
                            rendered = true
                            main.post { if (!stopped) onFrame() }
                        }
                    } else if (index != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        return
                    }
                }
            }
            // 第一格遲遲不來就放棄，讓介面改用定時截圖
            val deadline = System.currentTimeMillis() + 15_000
            connection.openStream(WIDTH, HEIGHT, BIT_RATE).use { stream ->
                pumpNals(
                    stream.source.inputStream(),
                    stopped = { stopped || (!rendered && System.currentTimeMillis() > deadline) },
                    onTick = ::drain,
                ) { nal ->
                    val config = NalSplitter.type(nal) in 7..8
                    var index = -1
                    while (!stopped && index < 0) {
                        index = codec.dequeueInputBuffer(5_000)
                        drain()
                    }
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        buffer.put(nal)
                        timestamp += 40_000
                        codec.queueInputBuffer(index, 0, nal.size, timestamp,
                            if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
                        drain()
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        return rendered
    }

    fun stop() {
        if (stopped) return
        stopped = true
        // 關閉連線讓讀取中的執行緒立刻結束，電視端的 screenrecord 也會跟著停
        thread { runCatching { adb?.close() } }
        runCatching { worker.join(500) }
    }
}

@Composable
fun LiveVideo(host: String, keyDir: File, modifier: Modifier, onFrame: () -> Unit, onError: (String) -> Unit) {
    val frame by rememberUpdatedState(onFrame)
    val error by rememberUpdatedState(onError)
    key(host) {
        val holder = remember { arrayOfNulls<VideoSession>(1) }
        DisposableEffect(Unit) { onDispose { holder[0]?.stop(); holder[0] = null } }
        AndroidView(modifier = modifier, factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        holder[0]?.stop()
                        holder[0] = VideoSession(host, keyDir, Surface(texture), { frame() }, { error(it) })
                    }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        holder[0]?.stop()
                        holder[0] = null
                        return true
                    }
                }
            }
        })
    }
}
