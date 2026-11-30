package com.mytvcontrol.tvcontroller.core

import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 把 H.264 Annex B 位元組流切成一個個 NAL 單元（輸出一律帶 4 位元組起始碼）。 */
class NalSplitter {
    private var data = ByteArray(256 * 1024)
    private var size = 0
    private var scanned = 0
    private var start = -1 // 目前 NAL 內容的開頭；-1 代表還沒看到起始碼

    fun feed(chunk: ByteArray, length: Int = chunk.size, onNal: (ByteArray) -> Unit) {
        if (size + length > data.size) data = data.copyOf(maxOf(data.size * 2, size + length))
        chunk.copyInto(data, size, 0, length)
        size += length
        var i = maxOf(scanned, 2)
        while (i < size) {
            if (data[i] == 1.toByte() && data[i - 1] == 0.toByte() && data[i - 2] == 0.toByte()) {
                if (start >= 0) {
                    var end = i - 2
                    while (end > start && data[end - 1] == 0.toByte()) end-- // 4 位元組起始碼多出的 0
                    emit(start, end, onNal)
                }
                start = i + 1
            }
            i++
        }
        scanned = size
        compact()
    }

    /** 傳輸停頓代表這一格已經送完（畫面靜止時不會有下一個起始碼可以當結尾）。 */
    fun flush(onNal: (ByteArray) -> Unit) {
        if (start < 0 || size <= start) return
        emit(start, size, onNal)
        size = 0
        scanned = 0
        start = -1
    }

    private fun emit(from: Int, to: Int, onNal: (ByteArray) -> Unit) {
        if (to <= from) return
        val nal = ByteArray(to - from + 4)
        nal[3] = 1
        data.copyInto(nal, 4, from, to)
        onNal(nal)
    }

    private fun compact() {
        // 丟掉已經輸出的部分；起始碼可能剛好跨在兩段中間，所以保留尾端
        val keepFrom = if (start >= 0) start - 3 else size - 2
        if (keepFrom <= 0) return
        data.copyInto(data, 0, keepFrom, size)
        size -= keepFrom
        scanned -= keepFrom
        if (start >= 0) start -= keepFrom
    }

    companion object {
        fun type(nal: ByteArray): Int = nal[4].toInt() and 0x1F
    }
}

private val END = ByteArray(0)

/**
 * 讀串流直到結束或 stopped() 為真。onNal 和 onTick 都在呼叫者的執行緒上執行；
 * 超過 idleMs 沒有新資料就把暫存的最後一格送出去。
 */
fun pumpNals(
    input: InputStream,
    stopped: () -> Boolean,
    idleMs: Long = 60,
    onTick: () -> Unit = {},
    onNal: (ByteArray) -> Unit,
) {
    val queue = LinkedBlockingQueue<ByteArray>(256)
    thread(name = "tv-stream-reader", isDaemon = true) {
        try {
            val buffer = ByteArray(64 * 1024)
            while (!stopped()) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) queue.put(buffer.copyOf(n))
            }
        } catch (_: Exception) {
            // 連線被關掉時會到這裡
        } finally {
            queue.offer(END, 1, TimeUnit.SECONDS)
        }
    }
    val splitter = NalSplitter()
    var pending = false
    while (!stopped()) {
        val chunk = queue.poll(if (pending) idleMs else 10, TimeUnit.MILLISECONDS)
        if (chunk === END) break
        if (chunk != null) {
            splitter.feed(chunk, onNal = onNal)
            pending = true
        } else if (pending) {
            splitter.flush(onNal)
            pending = false
        }
        onTick()
    }
    if (!stopped()) splitter.flush(onNal)
}
