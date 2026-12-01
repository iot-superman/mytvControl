package com.mytvcontrol.tvcontroller

import java.io.IOException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException
import com.mytvcontrol.tvcontroller.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec

/** 標準答案由電腦版使用的 androidtvremote2（Google protobuf）產生。 */
class ProtocolTest {
    private val golden = mapOf(
        "configure" to "0a1c08e704121718012201312a0961747672656d6f74653205312e302e30",
        "setActive" to "120308e704",
        "ping" to "4a0308ac02",
        "key" to "520508a4011003",
        "text" to "aa0119080710021a130801120f080510051a09486920e99bbbe8a696",
        "appLink" to "d205250a236d61726b65743a2f2f6c61756e63683f69643d636f6d2e6578616d706c652e6c697665",
        "request" to "080210c801520f0a0961747672656d6f746512027476",
        "options" to "080210c801a201080a04080310061801",
        "configuration" to "080210c801f201080a04080310061001",
        "secret" to "080210c801c202220a20000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
    )

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun encodingMatchesGoogleProtobuf() {
        val mine = mapOf(
            "configure" to RemoteMessages.configure(RemoteMessages.FEATURES),
            "setActive" to RemoteMessages.setActive(RemoteMessages.FEATURES),
            "ping" to RemoteMessages.pingResponse(300),
            "key" to RemoteMessages.key(Keys.codes.getValue("mute")),
            "text" to RemoteMessages.text("Hi 電視", 7, 2),
            "appLink" to RemoteMessages.appLink("com.example.live"),
            "request" to PairingMessages.request("tv"),
            "options" to PairingMessages.options(),
            "configuration" to PairingMessages.configuration(),
            "secret" to PairingMessages.secret(ByteArray(32) { it.toByte() }),
        )
        for ((name, expected) in golden) assertEquals(name, expected, hex(mine.getValue(name)))
    }

    @Test fun decodesIncomingMessages() {
        val start = ProtoMessage.parse(unhex("c202020801"))
        assertEquals(1, start.message(RemoteMessages.START)!!.int(1))
        val inject = ProtoMessage.parse(unhex("a2011a0a1408096210636f6d2e6578616d706c652e6c69766512020804"))
            .message(RemoteMessages.IME_KEY_INJECT)!!
        assertEquals(9, inject.message(1)!!.int(1))
        assertEquals("com.example.live", inject.message(1)!!.string(12))
        assertEquals(4, inject.message(2)!!.int(1))
    }

    private fun key(modulus: String) = KeyFactory.getInstance("RSA")
        .generatePublic(RSAPublicKeySpec(BigInteger(modulus, 16), BigInteger.valueOf(65537))) as RSAPublicKey

    @Test fun pairingHashMatchesLibrary() {
        val client = key("a0a96492d3ac830f58dd0e11aa99b2f9d7c272ce62c088d9bc5a0682badabceeaa4c24b82f61357e89b0b28aa658a224fcfb8df568325d85bd99b386acc8be39b009554b2b2813891ec1c173f6ecde49af912a250653f8e32f2fdfaa76c3e15daeec8d31d3370383928b57e4d27b6881568a12aa54aee9e125ae300720ed7ea98a98b3c15880ec9f1570f1b292b44859c8ac6d72a78fdd79c006557b3d20f4ff49f4bc8d71d73211045c7a49b5453994174881e0fa0ff298e6ffdb0723836c70625c60b56565aa031b44f7abf9ab628b731699ab0e33f77e4ef71fe749f36cc8c2dbf95aa7df14273fe48924b71bb2a154a54250b2f633aac4ffb9a6b1c83349")
        val server = key("a5b81f9854cdcca5aa14a1fc4af3e6393288317ceaf91f176e505bf9008d6f8e6cd2c4476ef5ffd996ef797731793f1b500fdc2378df9eddd642963da6320a0317a710e031b7a2e53373bd9c8960116beee3f0a4ba6ff72ab4347a7d415754f89652cefe2535838630e6fccbf04e2dad1a20871868b46d3d05ea3e196759872ffad33d5a9f5c427619b79dcf2e576688480fee53d0601805bb87fde89cccef5a2488295de62e48cda06f441dd82e242fd1dd2f60f2790d060cc6349a521bed7bc169783c24444963660cb7263e3fdb8a511527886a39089d1a7d10ea6533bdf6ef2c4c44cd32cf032572ad38f94ad48f9ff208796fc476467b2cadd2850e56e3")
        assertEquals("1dbde52f9a09b863b4fa27f527d9eeea1828a21ee03d0bfc2dc2f96acbf87cca", hex(PairingMessages.secretHash(client, server, "1DBEEF")!!))
        assertNull(PairingMessages.secretHash(client, server, "1CBEEF"))
        for (bad in listOf("", "12345", "1234567", "GGGGGG")) assertNull(PairingMessages.secretHash(client, server, bad))
    }

    @Test fun onlyCertificateAlertsMeanUnpaired() {
        // 模擬器（Conscrypt）和 JVM 對同一種拒絕的訊息
        assertTrue(isCertificateRejected(SSLProtocolException(
            "Read error: Failure in SSL library: SSLV3_ALERT_CERTIFICATE_UNKNOWN")))
        assertTrue(isCertificateRejected(SSLHandshakeException("Received fatal alert: certificate_unknown")))
        assertTrue(isCertificateRejected(SSLHandshakeException("handshake").apply {
            initCause(SSLException("TLSV1_ALERT_UNKNOWN_CA"))
        }))
        // 網路中斷不是沒配對
        assertFalse(isCertificateRejected(SSLException("Read error: I/O error, Software caused connection abort")))
        assertFalse(isCertificateRejected(SSLHandshakeException("Connection reset by peer")))
        assertFalse(isCertificateRejected(IOException("certificate")))
        assertFalse(isCertificateRejected(null))
    }

    @Test fun everyInstallGetsItsOwnCertificateName() {
        val first = Identity.generate()
        val second = Identity.generate()
        assertNotEquals(first.certificate.subjectX500Principal, second.certificate.subjectX500Principal)
        assertFalse(first.usesSharedName)
        assertTrue(Identity.generate(Identity.SHARED_NAME).usesSharedName)
    }

    @Test fun subnetScanCoversNeighboursOnly() {
        val hosts = subnetHosts("192.168.1.23")
        assertEquals(253, hosts.size)
        assertTrue("192.168.1.1" in hosts && "192.168.1.254" in hosts)
        assertFalse("192.168.1.23" in hosts)
        assertTrue(subnetHosts("fe80::1").isEmpty())
    }

    @Test fun autoPickOnlyWhenUnambiguous() {
        assertEquals("10.0.0.5", autoPick("10.0.0.9", listOf("10.0.0.5")))   // IP 跳號
        assertEquals("10.0.0.5", autoPick("", listOf("10.0.0.5")))
        assertNull(autoPick("10.0.0.5", listOf("10.0.0.5", "10.0.0.6")))     // 目前的還在
        assertNull(autoPick("10.0.0.9", listOf("10.0.0.5", "10.0.0.6")))     // 多台讓使用者選
        assertNull(autoPick("10.0.0.9", emptyList()))
    }

    @Test fun framing() {
        val payload = ByteArray(300) { it.toByte() }
        val out = ByteArrayOutputStream().apply { writeFrame(payload) }
        assertEquals(302, out.size())
        assertArrayEquals(payload, ByteArrayInputStream(out.toByteArray()).readFrame())
        for (bad in listOf(byteArrayOf(5, 1), byteArrayOf(-1, -1, -1, 127), byteArrayOf())) {
            assertThrows(java.io.IOException::class.java) { ByteArrayInputStream(bad).readFrame() }
        }
        assertThrows(java.io.IOException::class.java) { ProtoMessage.parse(byteArrayOf(10, 50, 1)) }
    }

    @Test fun openStepKeepsCaseAndRuns() {
        assertEquals(listOf(Step.Open("com.cloudmosa.puffinTV"), Step.Wait(8.0), Step.Press("enter")),
            parseSteps("OPEN:com.cloudmosa.puffinTV Wait:8 ENTER"))
        for (bad in listOf("open:", "open:abc", "open:a b", "open:com.x;reboot", "open:\$(x).y")) {
            assertThrows(bad, TvException::class.java) { parseSteps(bad) }
        }
        val done = mutableListOf<String>()
        kotlinx.coroutines.runBlocking {
            runMacro(Macro("m", "open:com.greenhill.taiwan_news_yt down", gap = 0.1),
                key = { done += it }, launchApp = { done += "open $it" }, log = {})
        }
        assertEquals(listOf("wake", "open com.greenhill.taiwan_news_yt", "down"), done)
    }

    @Test fun nalSplittingSurvivesAnyChunking() {
        val nals = listOf(byteArrayOf(0x67, 1, 2, 0, 0, 3, 1), byteArrayOf(0x68, 9), ByteArray(200_000) { (it % 250 + 2).toByte() },
            byteArrayOf(0x41, 5, 5, 5))
        // 混用 3 和 4 位元組起始碼
        val stream = ByteArrayOutputStream().apply {
            nals.forEachIndexed { i, n -> write(if (i % 2 == 0) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 1)); write(n) }
        }.toByteArray()
        for (size in listOf(1, 2, 3, 5, 4096, 65536, stream.size)) {
            val splitter = NalSplitter()
            val got = mutableListOf<ByteArray>()
            stream.toList().chunked(size).forEach { splitter.feed(it.toByteArray()) { n -> got += n } }
            splitter.flush { got += it }
            assertEquals("chunk $size", nals.size, got.size)
            nals.zip(got).forEach { (a, b) -> assertArrayEquals("chunk $size", byteArrayOf(0, 0, 0, 1) + a, b) }
        }
    }

    @Test fun idleStreamDeliversLastFrame() {
        val out = java.io.PipedOutputStream()
        val input = java.io.PipedInputStream(out, 1 shl 16)
        val got = java.util.concurrent.LinkedBlockingQueue<Int>()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = kotlin.concurrent.thread { pumpNals(input, { stop.get() }) { got.add(NalSplitter.type(it)) } }
        out.write(byteArrayOf(0, 0, 0, 1, 0x65, 7, 7)); out.flush()
        // 畫面靜止：沒有下一個起始碼，也要在短時間內拿到這一格
        assertEquals(5, got.poll(2, java.util.concurrent.TimeUnit.SECONDS))
        stop.set(true)
        out.close()
        worker.join(2000)
        assertFalse(worker.isAlive)
    }

    @Test fun macroRules() {
        assertEquals(4, parseSteps("Enter, down*2 wait:1.5").size)
        for (bad in listOf("entr", "wait:x", "wait:-1", "wait:nan", "wait:601", "down*0", "down*51", "down*")) {
            assertThrows(bad, TvException::class.java) { parseSteps(bad) }
        }
        assertEquals("巨集 3", Macro(" ").validated(2).name)
        for (bad in listOf(Macro("a", repeat = 0), Macro("a", gap = 0.0), Macro("a", app = "a b"),
            Macro("a", steps = "down*50", repeat = 99))) {
            assertThrows(TvException::class.java) { bad.validated(0) }
        }
    }

    @Test
    fun audioHeaderAndFormat() {
        fun input(vararg parts: ByteArray) = parts.fold(ByteArray(0)) { a, b -> a + b }.inputStream()
        val rate = byteArrayOf(0, 0, 0xBB.toByte(), 0x80.toByte()) // 48000
        assertEquals(48000, readAudioRate(input("MTA1".toByteArray(), rate)))
        assertNull(readAudioRate(input())) // 電視沒在傳送
        assertNull(readAudioRate(input("MTA1".toByteArray())))
        assertThrows(TvException::class.java) { readAudioRate(input("HTTP/1.1".toByteArray())) }
        assertThrows(TvException::class.java) { readAudioRate(input("MTA1".toByteArray(), ByteArray(4))) }
    }

    @Test
    fun audioSenderVersionAndFullReply() {
        assertTrue(audioUpToDate("    versionCode=2 minSdk=29 targetSdk=34"))
        assertTrue(audioUpToDate("versionCode=10 minSdk=29"))
        assertFalse(audioUpToDate("    versionCode=1 minSdk=29 targetSdk=34")) // 舊版要更新
        assertFalse(audioUpToDate("")) // 沒安裝
        val full = "MTAF".toByteArray() + byteArrayOf(0, 0, 0, 4)
        val error = assertThrows(TvException::class.java) { readAudioRate(full.inputStream()) }
        assertTrue(error.message!!.contains("4 台"))
    }

    @Test
    fun audioPeakAndVersion() {
        assertEquals(0, pcmPeak(ByteArray(64)))
        assertEquals(0, pcmPeak(ByteArray(0)))
        // little-endian：1000、-3000
        assertEquals(3000, pcmPeak(byteArrayOf(0xE8.toByte(), 0x03, 0x48, 0xF4.toByte())))
        assertEquals(32768, pcmPeak(byteArrayOf(0x00, 0x80.toByte())))
        assertEquals(2, audioVersionIn("    versionCode=2 minSdk=29"))
        assertNull(audioVersionIn(""))
    }

    @Test
    fun pcmChunksStayAligned() {
        val data = ByteArray(1003) { (it % 251).toByte() }
        // 每次只給幾個位元組，模擬網路把取樣點切開
        val dribble = object : java.io.InputStream() {
            var at = 0
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at >= data.size) return -1
                val count = minOf(len, 7, data.size - at)
                data.copyInto(b, off, at, at + count)
                at += count
                return count
            }
        }
        var out = ByteArray(0)
        pumpPcm(dribble, { false }) { assertEquals(0, it.size % 4); out += it }
        assertArrayEquals(data.copyOf(1000), out)
    }

    @Test
    fun audioQueueDropsOldestToLimitDelay() {
        val queue = AudioQueue(12)
        for (n in 1..5) queue.put(ByteArray(4) { n.toByte() })
        assertEquals(listOf(3, 4, 5), List(3) { queue.take(0)!!.first().toInt() })
        assertNull(queue.take(10))
        queue.put(ByteArray(40)) // 單一大段超過上限也不能整個消失
        assertEquals(40, queue.take(0)!!.size)
    }
}
