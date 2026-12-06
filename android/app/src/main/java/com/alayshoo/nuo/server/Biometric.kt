package com.alayshoo.nuo.server

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The prompt couldn't run at all (no fingerprint enrolled, sensor locked out…): [message] says why, in the system's words. */
class AuthUnavailable(message: String) : Exception(message)

/**
 * Asks for a fingerprint, face or the screen lock, which opens the Keystore
 * key's 30 s window. Strong biometrics only (Class 3): a weak face unlock can't
 * release the key, so the prompt offers fingerprint or PIN instead. No confirm
 * tap after a recognised face. True if the user got through, false if they
 * backed out. Call it only on a resumed activity: a prompt started after
 * onSaveInstanceState never shows and never answers.
 *
 * Before Android 11 one prompt can't offer both, so a phone with no strong
 * biometrics gets the screen-lock confirmation instead.
 */
suspend fun FragmentActivity.authenticate(title: String, subtitle: String? = null): Boolean {
    if (Build.VERSION.SDK_INT < 30 && BiometricManager.from(this).canAuthenticate(BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
        return confirmScreenLock(title, subtitle)
    }
    return suspendCancellableCoroutine { cont ->
        val prompt = BiometricPrompt(
            this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!cont.isActive) return
                    when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_CANCELED -> cont.resume(false)
                        else -> cont.resumeWithException(AuthUnavailable(errString.toString()))
                    }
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
}

/** The system's own "confirm your PIN, pattern or password" screen. */
private suspend fun FragmentActivity.confirmScreenLock(title: String, subtitle: String?): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java)
    @Suppress("DEPRECATION")
    val intent: Intent = keyguard.createConfirmDeviceCredentialIntent(title, subtitle) ?: throw NoScreenLock()
    return suspendCancellableCoroutine { cont ->
        var launcher: ActivityResultLauncher<Intent>? = null
        launcher = activityResultRegistry.register("nuo-confirm-screen-lock", ActivityResultContracts.StartActivityForResult()) { result ->
            launcher?.unregister()
            if (cont.isActive) cont.resume(result.resultCode == Activity.RESULT_OK)
        }
        launcher.launch(intent)
        cont.invokeOnCancellation { launcher.unregister() }
    }
}
