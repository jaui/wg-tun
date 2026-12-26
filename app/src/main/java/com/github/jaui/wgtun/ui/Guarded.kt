package com.github.jaui.wgtun.ui

import androidx.biometric.BiometricManager

/** Something that takes the owner of the device to go ahead, and what to tell them it is for. */
internal sealed interface Guarded {
    val reason: String

    data class Export(val profileIds: List<Long>) : Guarded {
        override val reason get() = "Exporting includes private keys"
    }

    data class ShowQrCode(val profileId: Long) : Guarded {
        override val reason get() = "The code contains the private key"
    }

    /** Showing keys as text, on the screen that is open now. */
    data object RevealSecrets : Guarded {
        override val reason get() = "The configuration contains the private key"
    }
}

/** What to do about a device, depending on what it can verify its owner with. */
internal enum class ConfirmationPolicy {
    ASK,

    /**
     * No lock is configured at all. There is nothing to verify against, and refusing would
     * leave the profiles stranded on the device.
     */
    ALLOW,

    /**
     * There is a lock, but it cannot be used right now. Going ahead regardless would make a
     * sensor that is briefly unavailable a way around it.
     */
    REFUSE,
    ;

    companion object {
        /** @param canAuthenticate the answer of `BiometricManager.canAuthenticate` */
        fun of(isDeviceSecure: Boolean, canAuthenticate: Int): ConfirmationPolicy = when {
            !isDeviceSecure -> ALLOW
            canAuthenticate == BiometricManager.BIOMETRIC_SUCCESS -> ASK
            // "Cannot tell in advance", on some older versions: the prompt itself will know.
            canAuthenticate == BiometricManager.BIOMETRIC_STATUS_UNKNOWN -> ASK
            else -> REFUSE
        }
    }
}
