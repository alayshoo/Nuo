package com.alayshoo.nuo.server

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.BCSSLParameters
import org.bouncycastle.jsse.BCSSLSocket
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider

/**
 * The server's key, as this device keeps it: the SHA-256 of its public key,
 * in hex. Null until the server has been met over an encrypted connection. It
 * isn't secret.
 */
interface ServerKey {
    var fingerprint: String?
}

class MemoryServerKey(@Volatile override var fingerprint: String? = null) : ServerKey

/** What answered has another key than the server this device was paired with. Nothing was sent to it. */
class OtherServer : Unreachable(IOException("another server's key"), sent = false)

/** The server is from before encrypted connections, and no device is set up or paired without one. */
class ServerTooOld : Exception("the server has no post-quantum encryption")

/**
 * How calls reach the server: post-quantum TLS (server/src/secure.rs), on the
 * same address and port as ever. Keys are agreed with X25519MLKEM768 alone and
 * the server signs with ML-DSA-65; there is no falling back to anything a
 * quantum computer breaks.
 *
 * No certificate authority is involved. The first time, the server's key is
 * taken as it comes, inside the tailnet, and kept in [key]; from then on only
 * that key will do, and plain HTTP is never used with that server again. A
 * server that hasn't been updated is still spoken to in plain HTTP, as before.
 *
 * An `https://` address is someone's own proxy, with an ordinary certificate:
 * that is checked as the system does, and none of this applies.
 */
internal class SecureLink(private val key: ServerKey) {
    /** Found to be from before encryption, so it isn't asked at every call. Its answers say when that changes. */
    @Volatile private var old = false
    private val secured = ConcurrentHashMap<OkHttpClient, OkHttpClient>()
    private val known = KeyCheck { key.fingerprint ?: throw CertificateException("no key kept") }

    /** Makes the call [req], with [via]'s timeouts. Off the main thread. */
    fun send(req: Request, via: OkHttpClient, mustEncrypt: Boolean = false): Response {
        if (req.url.isHttps) return via.newCall(req).execute()
        val encrypted = try {
            encrypted(req.url)
        } catch (e: IOException) {
            // The call itself never left.
            throw Unreachable(e, sent = false)
        }
        if (!encrypted) {
            if (mustEncrypt) throw ServerTooOld()
            // Updated meanwhile: the next call is encrypted.
            return via.newCall(req).execute().also { if (it.header(Offer) != null) old = false }
        }
        val client = secured.getOrPut(via) { secure(via, known) }
        return checked(known) { client.newCall(req.newBuilder().url(tls(req.url)).build()).execute() }
    }

    /** Whether the server at [url] takes encrypted connections; the first time it does, its key is kept. */
    private fun encrypted(url: HttpUrl): Boolean {
        if (key.fingerprint != null) return true
        if (old) return false
        val hello = Request.Builder().url(url.newBuilder().encodedPath("/healthz").query(null).build()).build()
        // Asked in the open: there's nothing in it. Only the header counts, whatever the status.
        val offered = DeviceApi.client.newCall(hello).execute().use { it.header(Offer) != null }
        if (!offered) {
            old = true
            return false
        }
        // It said it can, so if it then can't, that's an error: never a reason to go on in the open.
        val meet = KeyCheck { null }
        checked(meet) {
            secure(DeviceApi.client, meet).newCall(hello.newBuilder().url(tls(hello.url)).build()).execute().use {
                if (!it.isSuccessful) throw IOException("the server answered ${it.code}")
            }
        }
        val met = meet.seen ?: throw IOException("the server showed no key")
        synchronized(key) {
            val kept = key.fingerprint
            if (kept == null) key.fingerprint = met else if (kept != met) throw OtherServer()
        }
        return true
    }

    private inline fun <T> checked(check: KeyCheck, call: () -> T): T = try {
        call()
    } catch (e: IOException) {
        if (generateSequence(e as Throwable) { it.cause }.take(10).any { it is KeyCheck.Wrong }) throw OtherServer()
        throw e
    }

    /** The same place, encrypted: the port stays, 80 too. */
    private fun tls(url: HttpUrl) = url.newBuilder().scheme("https").port(url.port).build()

    private fun secure(via: OkHttpClient, check: KeyCheck): OkHttpClient = via.newBuilder()
        .sslSocketFactory(PostQuantumSockets(check), check)
        // The key says who it is; the name on the certificate means nothing.
        .hostnameVerifier(HostnameVerifier { _, _ -> true })
        .connectionSpecs(listOf(Tls13))
        .protocols(listOf(Protocol.HTTP_1_1))
        .build()

    /** Takes the one server whose key is [expected]; any, if that gives null, noting it in [seen]. */
    private class KeyCheck(private val expected: () -> String?) : X509TrustManager {
        class Wrong : CertificateException("another server's key")

        @Volatile var seen: String? = null

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val print = fingerprint(chain.first())
            val want = expected()
            if (want != null && !MessageDigest.isEqual(want.toByteArray(), print.toByteArray())) throw Wrong()
            seen = print
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("not a server")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Sockets that offer only what a quantum computer doesn't break. */
    private class PostQuantumSockets(check: KeyCheck) : SSLSocketFactory() {
        private val to = SSLContext.getInstance("TLSv1.3", Tls).apply { init(null, arrayOf(check), null) }.socketFactory

        private fun limited(s: Socket): Socket = s.apply {
            (this as BCSSLSocket).parameters = BCSSLParameters().apply {
                namedGroups = arrayOf(KeyExchange)
                signatureSchemes = arrayOf(Signature)
            }
        }

        override fun getDefaultCipherSuites(): Array<String> = to.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = to.supportedCipherSuites
        override fun createSocket(): Socket = limited(to.createSocket())
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = limited(to.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket = limited(to.createSocket(host, port))
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = limited(to.createSocket(host, port, local, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = limited(to.createSocket(host, port))
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = limited(to.createSocket(host, port, local, localPort))
    }

    companion object {
        /** On every plain answer of a server that takes encrypted connections. */
        const val Offer = "nuo-secure"
        const val KeyExchange = "X25519MLKEM768"
        const val Signature = "mldsa65"

        // Bouncy Castle's, brought along: few phones, and no Java the computer runs on, have both of these built in.
        // Used by name here only, so nothing else in the app changes.
        private val Tls by lazy { BouncyCastleJsseProvider(false, BouncyCastleProvider()) }
        private val Tls13 = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
            .tlsVersions(TlsVersion.TLS_1_3)
            .cipherSuites(okhttp3.CipherSuite.TLS_AES_256_GCM_SHA384, okhttp3.CipherSuite.TLS_CHACHA20_POLY1305_SHA256)
            .build()

        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") { "%02x".format(it) }
    }
}
