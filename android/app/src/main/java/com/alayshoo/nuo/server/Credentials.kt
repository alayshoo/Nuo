package com.alayshoo.nuo.server

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What pairs this phone with the server: its device token, and the master key that unlocks the vaults. */
class Credentials(val token: String, val masterKey: ByteArray)

/** The Keystore key needs a fingerprint, face or screen lock first. */
class NeedsAuthentication : Exception("Couldn't open Nuo's key. Try again.")

/** Biometrics or the screen lock changed, so the Keystore threw the key away; the passphrase is needed again. */
class KeyInvalidated : Exception()

/** The phone has no screen lock, so there is nothing to bind the key to. */
class NoScreenLock : Exception("Set a screen lock on this phone first: Nuo keeps its key behind it.")

/**
 * Where the phone keeps the server's address and its credentials. The address
 * and the server's own key aren't secret; the credentials are encrypted under a Keystore key that only
 * works within 30 s of a strong authentication (doc 02, "Phone").
 */
interface CredentialStore {
    var address: String?
    /** The key of the server at [address] (see [SecureLink]). */
    val serverKey: ServerKey
    val hasCredentials: Boolean
    /** @throws NeedsAuthentication, KeyInvalidated */
    fun read(): Credentials
    /** @throws NeedsAuthentication, NoScreenLock */
    fun write(credentials: Credentials)
    /** Makes sure credentials can be kept, before the server is asked for any. @throws NoScreenLock */
    fun prepare()
    fun clearCredentials()
}

class KeystoreCredentialStore(context: Context) : CredentialStore {
    private val prefs = context.getSharedPreferences("server", Context.MODE_PRIVATE)

    override var address: String?
        get() = prefs.getString("address", null)
        set(value) { prefs.edit().putString("address", value).apply() }

    override val serverKey = object : ServerKey {
        override var fingerprint: String?
            get() = prefs.getString("server_key", null)
            set(value) { prefs.edit().putString("server_key", value).apply() }
    }

    override val hasCredentials: Boolean get() = prefs.contains("credentials")

    override fun read(): Credentials {
        val blob = Base64.getDecoder().decode(prefs.getString("credentials", null) ?: throw KeyInvalidated())
        val key = existingKey() ?: throw KeyInvalidated()
        val plain = try {
            Cipher.getInstance(Transformation).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IvLength))
                doFinal(blob, IvLength, blob.size - IvLength)
            }
        } catch (e: UserNotAuthenticatedException) {
            throw NeedsAuthentication()
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw KeyInvalidated()
        }
        val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
        plain.fill(0)
        return Credentials(o.str("token"), Base64.getDecoder().decode(o.str("master_key")))
    }

    override fun write(credentials: Credentials) {
        val key = existingKey() ?: newKey()
        val plain = buildJsonObject {
            put("token", credentials.token)
            put("master_key", Base64.getEncoder().encodeToString(credentials.masterKey))
        }.toString().toByteArray()
        val blob = try {
            Cipher.getInstance(Transformation).run {
                init(Cipher.ENCRYPT_MODE, key)
                iv + doFinal(plain)
            }
        } catch (e: UserNotAuthenticatedException) {
            throw NeedsAuthentication()
        } catch (e: KeyPermanentlyInvalidatedException) {
            // An old key from before a biometric change: start over with a new one.
            keyStore().deleteEntry(Alias)
            return write(credentials)
        } finally {
            plain.fill(0)
        }
        prefs.edit().putString("credentials", Base64.getEncoder().encodeToString(blob)).apply()
    }

    override fun prepare() {
        existingKey() ?: newKey()
    }

    override fun clearCredentials() {
        prefs.edit().remove("credentials").apply()
        runCatching { keyStore().deleteEntry(Alias) }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun existingKey(): SecretKey? = keyStore().getKey(Alias, null) as? SecretKey

    private fun newKey(strongBox: Boolean = Build.VERSION.SDK_INT >= 28): SecretKey {
        val spec = KeyGenParameterSpec.Builder(Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply {
                if (Build.VERSION.SDK_INT >= 30) {
                    setUserAuthenticationParameters(AuthWindowSeconds, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                } else {
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(AuthWindowSeconds)
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    setUnlockedDeviceRequired(true)
                    setIsStrongBoxBacked(strongBox)
                }
            }
            .build()
        return try {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run { init(spec); generateKey() }
        } catch (e: Exception) {
            when {
                strongBox && (e is StrongBoxUnavailableException || e.cause is StrongBoxUnavailableException) -> newKey(strongBox = false)
                e is InvalidAlgorithmParameterException || e is IllegalStateException -> throw NoScreenLock()
                else -> throw e
            }
        }
    }

    companion object {
        private const val Alias = "nuo-server"
        private const val Transformation = "AES/GCM/NoPadding"
        private const val IvLength = 12
        /** Any strong authentication in the last 30 s releases the key, unlocking the phone included. */
        const val AuthWindowSeconds = 30
    }
}

/** Keeps everything in memory: for screenshots and tests, where there is no Keystore. */
class MemoryCredentialStore(override var address: String? = null, private var stored: Credentials? = null) : CredentialStore {
    override val serverKey = MemoryServerKey()
    override val hasCredentials get() = stored != null
    // Copies both ways, like the real store: the session zeroes its key when it locks.
    override fun read() = stored?.let { Credentials(it.token, it.masterKey.copyOf()) } ?: throw KeyInvalidated()
    override fun write(credentials: Credentials) { stored = Credentials(credentials.token, credentials.masterKey.copyOf()) }
    override fun prepare() {}
    override fun clearCredentials() { stored = null }
}
