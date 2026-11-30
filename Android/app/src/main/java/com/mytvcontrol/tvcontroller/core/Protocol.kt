package com.mytvcontrol.tvcontroller.core

import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey

/**
 * Android TV Remote Protocol v2 的訊息內容。
 * 欄位編號對照 Python 套件 androidtvremote2（Apache-2.0）的定義。
 */
object RemoteMessages {
    // RemoteMessage 欄位
    const val CONFIGURE = 1
    const val SET_ACTIVE = 2
    const val PING_REQUEST = 8
    const val PING_RESPONSE = 9
    const val KEY_INJECT = 10
    const val IME_KEY_INJECT = 20
    const val IME_BATCH_EDIT = 21
    const val IME_SHOW_REQUEST = 22
    const val START = 40
    const val APP_LINK = 90

    /** PING | KEY | IME | POWER | VOLUME | APP_LINK */
    const val FEATURES = 1 or 2 or 4 or 32 or 64 or 512
    private const val SHORT_PRESS = 3

    fun configure(features: Int) = ProtoWriter().message(CONFIGURE) {
        int(1, features)
        message(2) { int(3, 1); string(4, "1"); string(5, "atvremote"); string(6, "1.0.0") }
    }.toByteArray()

    fun setActive(features: Int) =
        ProtoWriter().message(SET_ACTIVE) { int(1, features) }.toByteArray()

    fun pingResponse(value: Int) =
        ProtoWriter().message(PING_RESPONSE) { int(1, value) }.toByteArray()

    fun key(code: Int) =
        ProtoWriter().message(KEY_INJECT) { int(1, code); int(2, SHORT_PRESS) }.toByteArray()

    fun text(value: String, imeCounter: Int, fieldCounter: Int): ByteArray {
        val length = value.codePointCount(0, value.length)
        return ProtoWriter().message(IME_BATCH_EDIT) {
            int(1, imeCounter)
            int(2, fieldCounter)
            message(3) {
                int(1, 1)
                message(2) { int(1, length); int(2, length); string(3, value) }
            }
        }.toByteArray()
    }

    fun appLink(target: String): ByteArray {
        val link = if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:.*").matches(target)) target
        else "market://launch?id=$target"
        return ProtoWriter().message(APP_LINK) { string(1, link) }.toByteArray()
    }
}

object PairingMessages {
    const val STATUS_OK = 200
    const val REQUEST = 10
    const val REQUEST_ACK = 11
    const val OPTIONS = 20
    const val CONFIGURATION = 30
    const val CONFIGURATION_ACK = 31
    const val SECRET = 40
    const val SECRET_ACK = 41
    private const val ROLE_INPUT = 1
    private const val HEXADECIMAL = 3

    private fun outer(build: ProtoWriter.() -> Unit) =
        ProtoWriter().int(1, 2).int(2, STATUS_OK).apply(build).toByteArray()

    fun request(clientName: String) =
        outer { message(REQUEST) { string(1, "atvremote"); string(2, clientName) } }

    fun options() = outer {
        message(OPTIONS) {
            message(1) { int(1, HEXADECIMAL); int(2, 6) }
            int(3, ROLE_INPUT)
        }
    }

    fun configuration() = outer {
        message(CONFIGURATION) {
            message(1) { int(1, HEXADECIMAL); int(2, 6) }
            int(2, ROLE_INPUT)
        }
    }

    fun secret(hash: ByteArray) = outer { message(SECRET) { bytes(1, hash) } }

    /** 回傳要送給電視的雜湊；配對碼打錯（前兩碼是檢查碼）回傳 null。 */
    fun secretHash(client: RSAPublicKey, server: RSAPublicKey, code: String): ByteArray? {
        if (!Regex("[0-9A-Fa-f]{6}").matches(code)) return null
        val bytes = code.chunked(2).map { it.toInt(16).toByte() }
        val digest = MessageDigest.getInstance("SHA-256")
        (client.pairingParts() + server.pairingParts()).forEach(digest::update)
        digest.update(byteArrayOf(bytes[1], bytes[2]))
        return digest.digest().takeIf { it[0] == bytes[0] }
    }
}
