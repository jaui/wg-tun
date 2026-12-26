package com.github.jaui.wgtun.service

import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What can be done from the notification, which is also on the lock screen. */
@RunWith(AndroidJUnit4::class)
class NotificationActionsTest {

    private fun notification(state: TunnelState): Notification =
        TunnelNotification.build(ApplicationProvider.getApplicationContext(), state, "home", true, null)

    @Test
    fun `stopping needs the owner of the phone`() {
        assertTrue(notification(TunnelState.WG_UP).actions.single().isAuthenticationRequired)
    }

    @Test
    fun `before Android 12 the service has to refuse it itself`() {
        assertFalse(TunnelNotification.mayStop(sdk = 30, isDeviceLocked = true))
        assertTrue(TunnelNotification.mayStop(sdk = 30, isDeviceLocked = false))
        // Unlocked by the system before it gets here.
        assertTrue(TunnelNotification.mayStop(sdk = 31, isDeviceLocked = true))
    }

    @Test
    fun `there is nothing to stop about a failure`() {
        assertNull(notification(TunnelState.FAILED).actions)
        // A block holds the traffic until it is switched off, so that has to be possible.
        assertEquals("Stop", notification(TunnelState.BLOCKED).actions.single().title)
    }
}
