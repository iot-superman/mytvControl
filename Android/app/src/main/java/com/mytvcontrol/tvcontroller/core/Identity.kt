package com.mytvcontrol.tvcontroller.core

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import java.net.InetSocketAddress
import java.net.Socket
import java.security.PrivateKey

/** 手機的身分（自簽憑證＋私鑰）。電視配對時記住它，之後靠它認得這支手機。 */
class Identity(val privateKey: PrivateKey, val certificate: X509Certificate) {

    /** 舊版每支手機都用同一個憑證名稱，同名的裝置配對後可能互相取代。 */
    val usesSharedName: Boolean get() = certificate.subjectX500Principal.name == "CN=$SHARED_NAME"

    fun connect(host: String, port: Int, timeoutMs: Int): SSLSocket {
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("client", privateKey, PASSWORD, arrayOf(certificate))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, PASSWORD)
        val context = SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, arrayOf(TrustTv), SecureRandom())
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), timeoutMs)
            plain.soTimeout = timeoutMs
            val socket = context.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            socket.startHandshake()
            return socket
        } catch (e: Exception) {
            plain.close()
            throw e
        }
    }

    /** 電視用的是自簽憑證，沒有公開機構可以驗證；配對碼才是確認對象的方式。 */
    private object TrustTv : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        // 檔案放在 App 私有目錄；這組字串只是 PKCS12 格式需要，不是保護機制
        private val PASSWORD = "tvcontroller".toCharArray()

        const val SHARED_NAME = "tv-controller"

        private fun uniqueName(): String {
            val suffix = ByteArray(4).also { SecureRandom().nextBytes(it) }
            return "$SHARED_NAME-" + suffix.joinToString("") { "%02x".format(it) }
        }

        fun generate(name: String = uniqueName()): Identity {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val subject = X500Name("CN=$name")
            val now = System.currentTimeMillis()
            val day = 86_400_000L
            val builder = JcaX509v3CertificateBuilder(
                subject, BigInteger(63, SecureRandom()).add(BigInteger.ONE),
                Date(now - day), Date(now + 3650 * day), subject, pair.public,
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
            val certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))
            return Identity(pair.private, certificate)
        }

        fun loadOrCreate(file: File): Identity {
            if (file.exists()) {
                val store = KeyStore.getInstance("PKCS12")
                file.inputStream().use { store.load(it, PASSWORD) }
                return Identity(
                    store.getKey("client", PASSWORD) as PrivateKey,
                    store.getCertificate("client") as X509Certificate,
                )
            }
            val identity = generate()
            val store = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("client", identity.privateKey, PASSWORD, arrayOf(identity.certificate))
            }
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.outputStream().use { store.store(it, PASSWORD) }
            check(temp.renameTo(file)) { "無法儲存配對金鑰" }
            return identity
        }
    }
}

internal fun RSAPublicKey.pairingParts(): List<ByteArray> =
    listOf(modulus, publicExponent).map { number ->
        val raw = number.toByteArray()
        if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }
