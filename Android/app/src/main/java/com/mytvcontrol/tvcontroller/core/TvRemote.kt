package com.mytvcontrol.tvcontroller.core

import java.io.IOException
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class TvException(message: String) : Exception(message)

/** 電視不認得這支手機，需要配對。 */
class NeedPairingException : Exception("需要配對")

/**
 * 電視不認得憑證時會回 TLS 警示（certificate_unknown、unknown_ca…）。
 * 網路中斷在 Android 上也可能是 SSLException，不能一起當成沒配對。
 */
internal fun isCertificateRejected(error: Throwable?): Boolean =
    generateSequence(error) { it.cause }.take(8).any {
        it is SSLException && CERTIFICATE_ALERT.containsMatchIn(it.message.orEmpty())
    }

private val CERTIFICATE_ALERT = Regex("certificate|unknown.?ca", RegexOption.IGNORE_CASE)
private const val SECURE_FAILED = "和電視的安全連線中斷，請再試一次"

private const val IDLE_TIMEOUT_MS = 16_000 // 電視每 5 秒會 ping 一次

/** 控制連線（6466）。所有方法都會阻塞，呼叫端要放在背景執行緒。 */
class TvRemote(
    private val host: String,
    private val identity: Identity,
    private val port: Int = 6466,
    private val onClosed: (String) -> Unit = {},
) {
    private var socket: SSLSocket? = null
    @Volatile var connected = false
        private set
    @Volatile var isOn: Boolean? = null
        private set
    @Volatile var currentApp = ""
        private set
    /** 電視憑證的 SHA-256。IP 換了以後靠它認出是不是同一台。 */
    @Volatile var serverFingerprint = ""
        private set
    @Volatile private var closedByUser = false
    @Volatile private var imeCounter = 0
    @Volatile private var fieldCounter = 0
    private var features = RemoteMessages.FEATURES
    private val writeLock = Any()

    fun connect(timeoutMs: Int = 8_000) {
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        val s = try {
            identity.connect(host, port, timeoutMs)
        } catch (e: SSLException) {
            if (isCertificateRejected(e)) throw NeedPairingException()
            throw TvException(SECURE_FAILED)
        } catch (e: IOException) {
            throw TvException("連不到電視 $host，請確認電視開機且在同一個 Wi-Fi")
        }
        socket = s
        s.soTimeout = IDLE_TIMEOUT_MS
        serverFingerprint = runCatching {
            MessageDigest.getInstance("SHA-256").digest(s.session.peerCertificates[0].encoded)
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
        thread(name = "tv-remote", isDaemon = true) {
            var reason = "連線中斷"
            try {
                while (true) {
                    handle(ProtoMessage.parse(s.inputStream.readFrame()), ready)
                }
            } catch (e: Exception) {
                failure = e
                reason = e.message ?: reason
            } finally {
                val wasConnected = connected
                connected = false
                runCatching { s.close() }
                ready.countDown()
                if (wasConnected && !closedByUser) onClosed(reason)
            }
        }
        val answered = ready.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (!connected) {
            close()
            // TLS 1.3 要到讀資料時才會知道憑證被拒絕
            if (isCertificateRejected(failure)) throw NeedPairingException()
            if (failure is SSLException) throw TvException(SECURE_FAILED)
            throw TvException(if (answered) "電視中斷了連線：${failure?.message}" else "電視沒有回應")
        }
    }

    private fun handle(message: ProtoMessage, ready: CountDownLatch) {
        with(RemoteMessages) {
            message.message(CONFIGURE)?.let {
                features = FEATURES and it.int(1)
                send(configure(features))
            }
            if (message.has(SET_ACTIVE)) send(setActive(features))
            message.message(PING_REQUEST)?.let { send(pingResponse(it.int(1))) }
            message.message(IME_KEY_INJECT)?.let { inject ->
                inject.message(1)?.let { app ->
                    imeCounter = app.int(1)
                    currentApp = app.string(12)
                }
                inject.message(2)?.let { fieldCounter = it.int(1) }
            }
            message.message(IME_SHOW_REQUEST)?.message(2)?.let { fieldCounter = it.int(1) }
            message.message(IME_BATCH_EDIT)?.let {
                if (imeCounter == 0) imeCounter = it.int(1)
                if (fieldCounter == 0) fieldCounter = it.int(2)
            }
            message.message(START)?.let {
                isOn = it.int(1) != 0
                connected = true
                ready.countDown()
            }
        }
    }

    private fun send(payload: ByteArray) {
        val s = socket ?: throw TvException("尚未連線")
        try {
            synchronized(writeLock) { s.outputStream.writeFrame(payload) }
        } catch (e: IOException) {
            runCatching { s.close() }
            throw TvException("傳送失敗，連線已中斷")
        }
    }

    private fun command(payload: ByteArray) {
        if (!connected) throw TvException("尚未連線")
        send(payload)
    }

    fun key(name: String) {
        val code = Keys.codes[name] ?: throw TvException("不認識的按鍵：$name")
        // 有些電視不理會 WAKEUP；只在確定沒開時按電源，避免把開著的電視關掉
        command(RemoteMessages.key(if (name == "wake" && isOn == false) Keys.codes.getValue("power") else code))
    }

    fun text(value: String) {
        if (value.isEmpty()) return
        command(RemoteMessages.text(value, imeCounter, fieldCounter))
    }

    fun launch(target: String) {
        val clean = target.trim()
        if (clean.isEmpty() || clean.any(Char::isWhitespace)) throw TvException("請輸入 App 套件名稱或網址")
        command(RemoteMessages.appLink(clean))
    }

    fun close() {
        closedByUser = true
        connected = false
        runCatching { socket?.close() }
    }
}

/** 配對連線（6467）：start() 後電視顯示配對碼，再呼叫 finish(code)。 */
class TvPairing(
    private val host: String,
    private val identity: Identity,
    private val port: Int = 6467,
) : AutoCloseable {
    private var socket: SSLSocket? = null

    fun start(clientName: String = "tv 控制器") = guard {
        val s = identity.connect(host, port, 10_000)
        socket = s
        s.outputStream.writeFrame(PairingMessages.request(clientName))
        expect(PairingMessages.REQUEST_ACK)
        s.outputStream.writeFrame(PairingMessages.options())
        expect(PairingMessages.OPTIONS)
        s.outputStream.writeFrame(PairingMessages.configuration())
        expect(PairingMessages.CONFIGURATION_ACK)
    }

    fun finish(code: String) = guard {
        val s = socket ?: throw TvException("配對已中斷，請重新開始")
        val server = s.session.peerCertificates[0].publicKey as RSAPublicKey
        val hash = PairingMessages.secretHash(
            identity.certificate.publicKey as RSAPublicKey, server, code.trim(),
        ) ?: throw TvException("配對碼不正確，請重新開始配對")
        s.outputStream.writeFrame(PairingMessages.secret(hash))
        expect(PairingMessages.SECRET_ACK)
        close()
    }

    private fun expect(field: Int) {
        val message = ProtoMessage.parse(socket!!.inputStream.readFrame())
        if (message.int(2) != PairingMessages.STATUS_OK || !message.has(field)) {
            throw TvException("電視拒絕配對，請重新開始")
        }
    }

    private fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            close()
            throw TvException("配對連線失敗：${e.message}")
        } catch (e: TvException) {
            close()
            throw e
        }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }
}
