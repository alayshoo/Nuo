package com.alayshoo.nuo.server

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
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
suspend fun FragmentActivity.authenticate(
    title: String,
    subtitle: String? = null,
    /** Runs the system's confirm-screen-lock intent and answers whether it succeeded. It must outlive the activity (see MainActivity). */
    confirmScreenLock: suspend (Intent) -> Boolean,
): Boolean {
    val screenLock = suspend {
        val keyguard = getSystemService(KeyguardManager::class.java)
        @Suppress("DEPRECATION")
        val intent: Intent = keyguard.createConfirmDeviceCredentialIntent(title, subtitle) ?: throw NoScreenLock()
        confirmScreenLock(intent)
    }
    if (Build.VERSION.SDK_INT < 30 && BiometricManager.from(this).canAuthenticate(BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
        return screenLock()
    }
    val answer = suspendCancellableCoroutine<Answer> { cont ->
        val prompt = BiometricPrompt(
            this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (cont.isActive) cont.resume(Answer.Yes)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!cont.isActive) return
                    val old = Build.VERSION.SDK_INT < 30
                    when (errorCode) {
                        // Before Android 11 the prompt has no PIN option: its button, or a locked-out sensor, leads to the screen lock.
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON -> cont.resume(if (old) Answer.ScreenLock else Answer.No)
                        BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> if (old) cont.resume(Answer.ScreenLock) else cont.resumeWithException(AuthUnavailable(errString.toString()))
                        BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_CANCELED -> cont.resume(Answer.No)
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
                else setAllowedAuthenticators(BIOMETRIC_STRONG).setNegativeButtonText("Use screen lock")
            }
            .build()
        prompt.authenticate(info)
        cont.invokeOnCancellation { prompt.cancelAuthentication() }
    }
    return when (answer) {
        Answer.Yes -> true
        Answer.No -> false
        Answer.ScreenLock -> screenLock()
    }
}

private enum class Answer { Yes, No, ScreenLock }
