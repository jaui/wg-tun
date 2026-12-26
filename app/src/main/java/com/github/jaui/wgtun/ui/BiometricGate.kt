package com.github.jaui.wgtun.ui

import android.app.KeyguardManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Asks the user to prove they are the owner of the device before something secret leaves it.
 *
 * The same guard the official app puts in front of its ZIP export, for the same reason: an export
 * carries every WireGuard private key, and wg-tun's exports additionally carry the wstunnel path
 * prefix — a shared secret that is often the only thing standing between a scanner and the server.
 * Two taps on an unlocked, unattended phone should not be enough.
 *
 * `BIOMETRIC_WEAK or DEVICE_CREDENTIAL` rather than strong biometrics only: this is a
 * confirm-it-is-you check, not key material protection, and refusing to export on a device whose
 * fingerprint sensor is merely "weak" would be theatre.
 *
 * Has to be created in `onCreate`, every time. The prompt survives the activity being recreated —
 * by a rotation, or by unlocking the device — and then reports to the callback that was registered
 * last. Created only when it is needed, that would be one belonging to the activity that is gone.
 * For the same reason the outcome goes to something that outlives the activity, and *what* was to
 * be confirmed is remembered there rather than captured in a lambda here.
 *
 * @param activity must be a [FragmentActivity] — `BiometricPrompt` needs the fragment manager.
 *        This is the reason `MainActivity` is not a bare `ComponentActivity`.
 * @param onFailed with a message worth showing, or null if the user simply changed their mind
 */
internal class BiometricGate(
    private val activity: FragmentActivity,
    private val onConfirmed: () -> Unit,
    private val onFailed: (message: String?) -> Unit,
) {

    private val prompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onConfirmed()
            }

            override fun onAuthenticationError(code: Int, message: CharSequence) {
                // Cancelling is the common case and not worth telling anyone about; a real
                // error is, because otherwise the export silently does nothing.
                val cancelled = code == BiometricPrompt.ERROR_USER_CANCELED ||
                    code == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    code == BiometricPrompt.ERROR_CANCELED
                onFailed(if (cancelled) null else "$message")
            }
        },
    )

    /** Asks, or decides at once if there is nothing to ask. The answer comes via the callbacks. */
    fun confirm(reason: String) {
        val policy = ConfirmationPolicy.of(
            isDeviceSecure =
                activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true,
            canAuthenticate = BiometricManager.from(activity).canAuthenticate(ALLOWED),
        )
        when (policy) {
            ConfirmationPolicy.ALLOW -> onConfirmed()
            ConfirmationPolicy.REFUSE -> onFailed(
                "The device cannot check your fingerprint, face or screen lock at the moment. " +
                    "Try again later."
            )
            ConfirmationPolicy.ASK -> prompt.authenticate(
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Confirm it is you")
                    .setSubtitle(reason)
                    .setAllowedAuthenticators(ALLOWED)
                    .build()
            )
        }
    }

    private companion object {
        const val ALLOWED = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
    }
}
