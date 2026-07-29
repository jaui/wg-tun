package com.github.jaui.wgtun.ui

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import com.github.jaui.wgtun.tunnel.LogBuffer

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
 * Where no lock is configured at all, the action proceeds. There is nothing to verify against, and
 * blocking export on such a device would leave the profiles stranded on it.
 */
internal object BiometricGate {

    private const val ALLOWED = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    /**
     * Runs [onAuthenticated] once the user has confirmed, or immediately if there is nothing to
     * confirm against. Does nothing at all if they cancel.
     *
     * @param activity must be a [FragmentActivity] — `BiometricPrompt` needs the fragment manager
     *        to survive the configuration change that unlocking can cause. This is the reason
     *        `MainActivity` is not a bare `ComponentActivity`.
     */
    fun require(
        context: Context,
        subtitle: String,
        onAuthenticated: () -> Unit,
    ) {
        val activity = context as? FragmentActivity
        if (activity == null) {
            // Nothing to attach a prompt to (a preview, a test host). Not a security decision:
            // the export paths are only reachable from the real activity.
            onAuthenticated()
            return
        }

        val available = BiometricManager.from(context).canAuthenticate(ALLOWED)
        if (available != BiometricManager.BIOMETRIC_SUCCESS) {
            onAuthenticated()
            return
        }

        val prompt = BiometricPrompt(
            activity,
            ContextCompatMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: AuthenticationResult) {
                    onAuthenticated()
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    // Cancelling is the common case and not worth telling anyone about; a real
                    // error is, because otherwise the export silently does nothing.
                    if (code != BiometricPrompt.ERROR_USER_CANCELED &&
                        code != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        code != BiometricPrompt.ERROR_CANCELED
                    ) {
                        LogBuffer.appendInternal("Authentication failed: $message")
                    }
                }
            },
        )

        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Confirm it is you")
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(ALLOWED)
                .build()
        )
    }
}

private typealias AuthenticationResult = BiometricPrompt.AuthenticationResult

/** `ContextCompat.getMainExecutor`, named so the call site reads as what it is. */
private fun ContextCompatMainExecutor(context: Context) =
    androidx.core.content.ContextCompat.getMainExecutor(context)
