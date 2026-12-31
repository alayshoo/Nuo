package com.alayshoo.nuo.update

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Releases made up for tests, signed with a key of their own, on a GitHub of their own. */
internal class FakeGitHub : AutoCloseable {
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pages = mutableMapOf<String, ByteArray>()
    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            val body = pages[x.requestURI.path]
            x.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            body?.let { b -> x.responseBody.use { runCatching { it.write(b) } } }
            x.close()
        }
        start()
    }
    val key get() = keys.public
    val releases = Releases("http://127.0.0.1:${http.address.port}", keys.public)

    fun signed(manifest: String): String {
        val sig = Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(manifest.toByteArray()); sign() }
        val b64 = Base64.getEncoder()
        return """{"manifest":"${b64.encodeToString(manifest.toByteArray())}","signature":"${b64.encodeToString(sig)}"}"""
    }

    fun manifest(version: String, build: Int, file: ByteArray, product: String = "nuo-app"): String {
        val sha = MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }
        return """{"product":"$product","version":"$version","build":$build,"files":{"apk":{"name":"nuo-$build.apk","size":${file.size},"sha256":"$sha"}}}"""
    }

    fun publish(version: String, build: Int, file: ByteArray, served: ByteArray = file) {
        pages["/latest/download/update.json"] = signed(manifest(version, build, file)).toByteArray()
        pages["/download/build-$build/nuo-$build.apk"] = served
    }

    override fun close() = http.stop(0)
}

class ReleaseTest {
    private val apk = ByteArray(200_000) { (it * 7).toByte() }

    @Test fun versionsCountUpByNumber() {
        val inOrder = listOf("0.2.9", "0.2.10", "0.9.0", "0.10.0", "1.0.0").map { Version.parse(it)!! }
        assertEquals(inOrder, inOrder.shuffled().sorted())
        for (bad in listOf("", "1.2", "1.2.x", "1.2.3.4")) assertNull(Version.parse(bad))
    }

    @Test fun theKeyIsTheApksOwn() = assertEquals(4096, (Release.nuoKey as RSAPublicKey).modulus.bitLength())

    @Test fun onlyWhatNuoSignedIsARelease(): Unit = FakeGitHub().use { g ->
        val good = g.signed(g.manifest("0.5.0", 850, apk))
        assertEquals(Version(0, 5, 0) to 850, Release.parse(good, g.key).run { version to build })
        fun refused(text: String, key: java.security.PublicKey = g.key) { assertThrows(IOException::class.java) { Release.parse(text, key) } }
        refused(good, Release.nuoKey)
        refused(g.signed(g.manifest("0.5.0", 850, apk, product = "nuo-server")))
        val other = Base64.getEncoder().encodeToString(g.manifest("0.6.0", 851, apk).toByteArray())
        refused(good.replace(Regex("\"manifest\":\"[^\"]*\""), "\"manifest\":\"$other\""))
        refused("<html>Not found</html>")
        refused("{}")
    }

    @Test fun aDownloadIsKeptOnlyIfItsTheOneSigned() = runBlocking {
        FakeGitHub().use { g ->
            val to = File(Files.createTempDirectory("nuo").toFile(), "updates/850.apk")
            for (served in listOf(apk.copyOf(1_000), apk + 1, apk.copyOf().also { it[5] = 0 })) {
                g.publish("0.5.0", 850, apk, served)
                val r = g.releases.newest()
                assertTrue(runCatching { g.releases.download(r, r.files.getValue("apk"), to) }.exceptionOrNull() is IOException)
                assertEquals(0, to.parentFile!!.list()!!.size)
            }
            g.publish("0.5.0", 850, apk)
            val r = g.releases.newest()
            g.releases.download(r, r.files.getValue("apk"), to)
            assertArrayEquals(apk, to.readBytes())
        }
    }
}
