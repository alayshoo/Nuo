package com.alayshoo.nuo.update

import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request

/** MAJOR.MINOR.PATCH: 0.10.0 comes after 0.9.0. */
data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version) = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    override fun toString() = "$major.$minor.$patch"

    companion object {
        fun parse(s: String): Version? = s.split('.').takeIf { it.size == 3 }?.map { it.toIntOrNull() ?: return null }?.let { (a, b, c) -> Version(a, b, c) }
    }
}

/** A file of a release: its name there, its size, and its SHA-256 in hex. */
data class ReleaseFile(val name: String, val size: Long, val sha256: String)

/**
 * A release of the apps, as its `update.json` describes it. That is signed
 * with the key the APK is signed with (tools/SignUpdate.java), so nothing
 * put on GitHub by someone else is taken for one.
 */
data class Release(val version: Version, val build: Int, val files: Map<String, ReleaseFile>) {
    companion object {
        /** The public half of the signing key. */
        private const val Key =
            "MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAnemCk+/drsyuCMWojW2WnXakxTF3gaH23EQnlzvCyK/by/XTg9IYUOfZf7+D62KUIlf3ho4OzQaf" +
            "chekP27RGwGfMEOtPS03VSHwjmChv8Bn/9VMgNY4BrHUm7OagZQB6bbymakeNsEv0W3QOgm+epZTqY0m3mOqvKCLMhckiZ9uBRWWrsQylo7Jls7evcECFhw1" +
            "xC4vJ7Gg/TjYVSU8mWkzPPhR3L9U6xIWMHi2znqyaV9k0dwhc0HhVdYyDX9KwmKq7mpDcx7ch05txkIYjHB0noUd+NhXbe+bvyz36MHpAaDiqeWLZKXSY4UN" +
            "w+8BsMAiRckGDBbsAo9hHTHYz2X1XElXhbkuhNk+VTSGY8heTV3jTyxw6kA95toPldUK7aln63s5ezF4QVQaIX3hPVcP3iRLv8q4byn6eYnrtSpsWtarEEJZ" +
            "J8itg2jHpZPVInMwNwQxt6gtGURq6ygNd97zb/Zb4fUTVqYo3LdcuCxPCiuECL8G5y0AKWY4xieP7m35tyHxnWUbAkk4yw3ytQGV6jsOcBaJBEHzZEAn8vVZ" +
            "qKZ1kFYbd/i/BBBi2sOdr48x+ruwARbT53qquZ70u4lnVXOXlwyRkROerYYw/zhR8aTOIf2fJbkQJLUYjRTuBdqoiuxZzJIsS7HeL4kuqZ3gA80mrJyR/mIv" +
            "P/1ysMECAwEAAQ=="

        val nuoKey: PublicKey by lazy { publicKey(Key) }

        internal fun publicKey(base64: String): PublicKey =
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64)))

        /** Reads [text], or says in an [IOException] why it isn't a release. */
        fun parse(text: String, key: PublicKey = nuoKey): Release = try {
            val o = Json.parseToJsonElement(text).jsonObject
            fun part(name: String) = Base64.getDecoder().decode(o.getValue(name).jsonPrimitive.content)
            val manifest = part("manifest")
            val signed = Signature.getInstance("SHA256withRSA").run { initVerify(key); update(manifest); verify(part("signature")) }
            if (!signed) throw IOException("The release isn't signed with Nuo's key.")
            val m = Json.parseToJsonElement(manifest.decodeToString()).jsonObject
            if (m.getValue("product").jsonPrimitive.content != "nuo-app") throw IOException("That isn't a release of the app.")
            Release(
                Version.parse(m.getValue("version").jsonPrimitive.content)!!, m.getValue("build").jsonPrimitive.int,
                m.getValue("files").jsonObject.mapValues { (_, f) ->
                    val file = f.jsonObject
                    ReleaseFile(file.getValue("name").jsonPrimitive.content, file.getValue("size").jsonPrimitive.long, file.getValue("sha256").jsonPrimitive.content)
                },
            )
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("That doesn't read as a release.", e)
        }
    }
}

/** The apps' releases on GitHub. No sign-in, and nothing sent but the request itself. */
class Releases(
    private val base: String = "https://github.com/alayshoo/nuo/releases",
    private val key: PublicKey = Release.nuoKey,
) {
    private val http by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }

    suspend fun newest(): Release = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url("$base/latest/download/update.json").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("GitHub answered ${r.code}.")
            Release.parse(r.body.source().run { request(MaxText); buffer.readUtf8(minOf(buffer.size, MaxText)) }, key)
        }
    }

    /** Downloads [file] of [release] to [to], which is there only once it's whole and the one that was signed. */
    suspend fun download(release: Release, file: ReleaseFile, to: File) = withContext(Dispatchers.IO) {
        if (to.isFile && to.length() == file.size && sha256(to) == file.sha256) return@withContext
        to.parentFile?.mkdirs()
        val part = File(to.path + ".part")
        try {
            http.newCall(Request.Builder().url("$base/download/build-${release.build}/${file.name}").build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("GitHub answered ${r.code}.")
                val input = r.body.byteStream()
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var had = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        had += n
                        if (had > file.size) throw IOException("The download is bigger than it should be.")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (sha256(part) != file.sha256) throw IOException("The download isn't the file that was signed.")
            if (!part.renameTo(to)) { to.delete(); if (!part.renameTo(to)) throw IOException("The download couldn't be kept.") }
        } finally {
            part.delete()
        }
    }

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val buf = ByteArray(64 * 1024); while (true) { val n = i.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object { const val MaxText = 1024L * 1024 }
}
