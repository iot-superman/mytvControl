package com.mytvcontrol.tvcontroller

import com.mytvcontrol.tvcontroller.core.*
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/**
 * 連真電視的檢查，設定環境變數 TV_IP 才會執行。只連線和讀畫面，不送任何按鍵。
 * 借用電腦版已配對的憑證（~/.mytvControl）和這台電腦的 adb 金鑰（~/.android）。
 */
class RealTvTest {
    private val host = System.getenv("TV_IP").orEmpty()
    private val home = File(System.getProperty("user.home"))

    private fun pem(name: String): Any = File(home, ".mytvControl/$name").reader().use { PEMParser(it).readObject() }

    @Test fun pairedIdentityConnects() {
        assumeTrue(host.isNotEmpty() && File(home, ".mytvControl/key.pem").exists())
        val key = when (val k = pem("key.pem")) {
            is PEMKeyPair -> JcaPEMKeyConverter().getKeyPair(k).private
            else -> JcaPEMKeyConverter().getPrivateKey(k as PrivateKeyInfo)
        }
        val cert = JcaX509CertificateConverter().getCertificate(pem("cert.pem") as X509CertificateHolder)
        val remote = TvRemote(host, Identity(key, cert))
        try {
            remote.connect()
            assertTrue(remote.connected)
            Thread.sleep(7_000) // 撐過一次電視的 ping，確認回應正確、沒被踢掉
            assertTrue(remote.connected)
            println("REAL remote: connected, isOn=${remote.isOn}")
        } finally {
            remote.close()
        }
    }

    @Test fun unknownIdentityNeedsPairing() {
        assumeTrue(host.isNotEmpty())
        assertThrows(NeedPairingException::class.java) { TvRemote(host, Identity.generate()).connect() }
        println("REAL remote: new identity -> needs pairing")
    }

    @Test fun adbScreenshot() {
        val keys = File(home, ".android")
        assumeTrue(host.isNotEmpty() && File(keys, "adbkey").exists() && File(keys, "adbkey.pub").exists())
        AdbScreen(host, keys).use { adb ->
            val png = adb.screenshot()
            val size = ByteBuffer.wrap(png, 16, 8)
            println("REAL adb: screenshot ${size.int}x${size.int}, ${png.size / 1024} KB, packages=${adb.packages().size}")
        }
    }

    @Test fun appIconsFromRealTv() {
        val keys = File(home, ".android")
        assumeTrue(host.isNotEmpty() && File(keys, "adbkey").exists() && File(keys, "adbkey.pub").exists())
        val cache = java.nio.file.Files.createTempDirectory("tvicons").toFile()
        try {
            AdbScreen(host, keys).use { adb ->
                val loader = AppIconLoader(adb, cache)
                val started = System.currentTimeMillis()
                var withIcon = 0
                val packages = adb.packages()
                for (name in packages) {
                    try {
                        val info = loader.load(name)
                        if (info.image.isNotEmpty()) withIcon++
                        println("REAL app: ${if (info.image.isEmpty()) "無圖" else "有圖 ${info.image.size / 1024}KB"} | ${info.label} | $name")
                    } catch (e: TvException) {
                        println("REAL app: 失敗 | $name | ${e.message}")
                    }
                }
                println("REAL app: $withIcon/${packages.size} 有圖示, ${(System.currentTimeMillis() - started) / 1000} 秒")
                assertTrue(withIcon >= packages.size - 1)
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun identitySurvivesReload() {
        val file = File.createTempFile("identity", ".p12").apply { delete() }
        try {
            val first = Identity.loadOrCreate(file)
            assertEquals(first.certificate, Identity.loadOrCreate(file).certificate)
        } finally {
            file.delete()
        }
    }
}
