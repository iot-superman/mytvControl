package com.mytvcontrol.tvcontroller.core

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** 遙控協定只用到少數幾種訊息，所以自己做最小的 protobuf 編解碼。 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun int(field: Int, value: Int) = apply {
        if (value != 0) { varint((field shl 3).toLong()); varint(value.toLong()) }
    }

    fun bytes(field: Int, value: ByteArray) = apply {
        varint(((field shl 3) or 2).toLong()); varint(value.size.toLong()); out.write(value)
    }

    fun string(field: Int, value: String) = apply {
        if (value.isNotEmpty()) bytes(field, value.toByteArray(Charsets.UTF_8))
    }

    fun message(field: Int, build: ProtoWriter.() -> Unit) =
        bytes(field, ProtoWriter().apply(build).toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {
    fun has(field: Int) = field in fields
    fun int(field: Int): Int = (fields[field]?.lastOrNull() as? Long)?.toInt() ?: 0
    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull() as? ByteArray
    fun string(field: Int): String = bytes(field)?.toString(Charsets.UTF_8) ?: ""
    fun message(field: Int): ProtoMessage? = bytes(field)?.let { parse(it) }

    companion object {
        fun parse(data: ByteArray): ProtoMessage {
            var pos = 0
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (pos >= data.size || shift > 63) throw IOException("訊息格式錯誤")
                    val b = data[pos++].toInt()
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            fun take(count: Long): ByteArray {
                if (count < 0 || count > data.size - pos) throw IOException("訊息長度錯誤")
                return data.copyOfRange(pos, pos + count.toInt()).also { pos += count.toInt() }
            }
            val fields = mutableMapOf<Int, MutableList<Any>>()
            while (pos < data.size) {
                val tag = varint()
                val value: Any = when ((tag and 7).toInt()) {
                    0 -> varint()
                    1 -> take(8)
                    2 -> take(varint())
                    5 -> take(4)
                    else -> throw IOException("不支援的訊息格式")
                }
                fields.getOrPut((tag ushr 3).toInt()) { mutableListOf() }.add(value)
            }
            return ProtoMessage(fields)
        }
    }
}

private const val MAX_FRAME = 64 * 1024

/** 每則訊息前面是 varint 表示的長度。 */
fun OutputStream.writeFrame(payload: ByteArray) {
    val frame = ByteArrayOutputStream()
    var length = payload.size
    while (length >= 0x80) { frame.write((length and 0x7F) or 0x80); length = length ushr 7 }
    frame.write(length)
    frame.write(payload)
    write(frame.toByteArray())
    flush()
}

fun InputStream.readFrame(): ByteArray {
    var length = 0
    var shift = 0
    while (true) {
        val b = read()
        if (b < 0) throw EOFException("電視中斷了連線")
        length = length or ((b and 0x7F) shl shift)
        if (b and 0x80 == 0) break
        shift += 7
        if (shift > 28) throw IOException("訊息長度錯誤")
    }
    if (length < 0 || length > MAX_FRAME) throw IOException("訊息長度錯誤")
    val data = ByteArray(length)
    var read = 0
    while (read < length) {
        val n = read(data, read, length - read)
        if (n < 0) throw EOFException("電視中斷了連線")
        read += n
    }
    return data
}
