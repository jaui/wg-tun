package com.github.jaui.wgtun.ui

import androidx.biometric.BiometricManager
import org.junit.Assert.assertEquals
import org.junit.Test

/** When a secret may be shown without asking, and when not at all. */
class ConfirmationPolicyTest {

    @Test
    fun `without a lock there is nothing to ask for`() {
        assertEquals(
            ConfirmationPolicy.ALLOW,
            ConfirmationPolicy.of(false, BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED),
        )
    }

    @Test
    fun `with a lock it is asked for`() {
        listOf(BiometricManager.BIOMETRIC_SUCCESS, BiometricManager.BIOMETRIC_STATUS_UNKNOWN)
            .forEach { assertEquals(ConfirmationPolicy.ASK, ConfirmationPolicy.of(true, it)) }
    }

    @Test
    fun `a sensor that is out of order is not a way around the lock`() {
        listOf(
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
        ).forEach { assertEquals(ConfirmationPolicy.REFUSE, ConfirmationPolicy.of(true, it)) }
    }
}
