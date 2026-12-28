package com.alayshoo.nuo.widget

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import com.alayshoo.nuo.server.PrivateSealedFile
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The phone is locked (or its keys aren't ready yet), so the open bucket can't be read now. */
class BucketLocked : Exception()

/**
 * What parts of the app that work without a fingerprint may read, such as
 * the Home Screen widget. Everything else the phone keeps is sealed under
 * the master key; this is not, so what goes in is listed in doc 02 ("The
 * open bucket") and nothing else may be added without adding it there.
 *
 * It isn't plain either: its Keystore key works only while the phone is
 * unlocked, with no prompt, so files copied off a locked phone say nothing.
 */
interface OpenBucket {
    /** Null if there is nothing in it. @throws BucketLocked */
    fun read(): ByteArray?
    fun write(plain: ByteArray)
    fun clear()
}

@RequiresApi(28)
class KeystoreOpenBucket(private val context: Context, name: String) : OpenBucket {
    private val file = PrivateSealedFile(context, "$name.open")

    override fun read(): ByteArray? {
        val blob = file.read() ?: return null
        if (blob.size <= IvLength) return null
        if (isLocked()) throw BucketLocked()
        return try {
            // Its key is gone (the app's data moved to another phone, say): what's here can't be read again.
            val key = existingKey() ?: return null
            Cipher.getInstance(Transformation).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IvLength))
                doFinal(blob, IvLength, blob.size - IvLength)
            }
        } catch (e: AEADBadTagException) {
            null
        } catch (e: Exception) {
            // Some phones take a moment after unlocking before the Keystore agrees.
            throw BucketLocked()
        }
    }

    override fun write(plain: ByteArray) {
        try {
            seal(plain)
        } catch (e: java.io.IOException) {
            // The file couldn't be written, as with no space left: nothing is wrong with the key.
            throw e
        } catch (e: Exception) {
            // Locked, nothing can be written. Unlocked, the Keystore may need a moment; if it still won't, the key is broken.
            if (isLocked()) throw e
            Thread.sleep(500)
            try {
                seal(plain)
            } catch (e: Exception) {
                if (isLocked()) throw e
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(Alias)
                seal(plain)
            }
        }
    }

    private fun isLocked() = context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    private fun seal(plain: ByteArray) {
        val blob = Cipher.getInstance(Transformation).run {
            init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
            iv + doFinal(plain)
        }
        file.write(blob)
    }

    override fun clear() = file.clear()

    private fun existingKey(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(Alias, null) as? SecretKey

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUnlockedDeviceRequired(true)
                .build(),
        )
        generateKey()
    }

    companion object {
        private const val Alias = "nuo-open"
        private const val Transformation = "AES/GCM/NoPadding"
        private const val IvLength = 12

        /** The bucket, on phones whose Keystore can tie a key to the phone being unlocked; null on older ones. */
        fun orNull(context: Context, name: String): OpenBucket? =
            if (Build.VERSION.SDK_INT >= 28) KeystoreOpenBucket(context.applicationContext, name) else null
    }
}
