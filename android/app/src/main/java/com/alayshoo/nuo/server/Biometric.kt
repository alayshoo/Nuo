package com.alayshoo.nuo.server

import android.os.Build
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Asks for a fingerprint, face or the screen lock, which opens the Keystore
 * key's 30 s window. Strong biometrics only (Class 3): a weak face unlock can't
 * release the key, so the prompt offers fingerprint or PIN instead. No confirm
 * tap after a recognised face. True if the user got through.
 */
suspend fun FragmentActivity.authenticate(title: String, subtitle: String? = null): Boolean = suspendCancellableCoroutine { cont ->
    val prompt = BiometricPrompt(
        this, ContextCompat.getMainExecutor(this),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (cont.isActive) cont.resume(false)
            }
        },
    )
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .apply { subtitle?.let(::setSubtitle) }
        .setConfirmationRequired(false)
        .apply {
            // Strong biometrics or the screen lock in one prompt from Android 11; before that, biometrics with a cancel button.
            if (Build.VERSION.SDK_INT >= 30) setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            else setAllowedAuthenticators(BIOMETRIC_STRONG).setNegativeButtonText("Cancel")
        }
        .build()
    prompt.authenticate(info)
    cont.invokeOnCancellation { prompt.cancelAuthentication() }
}
