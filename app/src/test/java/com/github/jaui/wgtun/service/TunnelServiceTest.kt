package com.github.jaui.wgtun.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** What the service leaves behind. There is no profile here, so every start fails at once. */
@RunWith(AndroidJUnit4::class)
class TunnelServiceTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private fun notification(): Notification? =
        shadowOf(notifications).getNotification(TunnelNotification.NOTIFICATION_ID)

    private fun intent(action: String) =
        Intent(context, TunnelService::class.java).setAction(action)

    /** Runs what the service posts to the main thread until [done], which its own threads cause. */
    private fun await(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    @Test
    fun `a failed start leaves its reason behind, and a stop takes it away`() {
        val failing = Robolectric.buildService(TunnelService::class.java, intent(TunnelService.ACTION_START))
            .create().startCommand(0, 1)
        await { shadowOf(failing.get()).isStoppedBySelf }
        failing.destroy()

        assertEquals(TunnelState.FAILED, TunnelService.state.value)
        val left = notification()!!
        val reason = TunnelService.lastError.value
        assertNotNull(reason)
        assertEquals(reason, left.extras.getString(Notification.EXTRA_TEXT))
        assertNull("there is nothing left to stop", left.actions)

        // From the tile or the app. This service has never been in the foreground.
        val stopping = Robolectric.buildService(TunnelService::class.java, intent(TunnelService.ACTION_STOP))
            .create().startCommand(0, 1)
        await { shadowOf(stopping.get()).isStoppedBySelf }
        stopping.destroy()

        assertNull(notification())
        assertEquals(TunnelState.IDLE, TunnelService.state.value)
    }

    @Test
    fun `swiping the app away stops the service without waiting for it`() {
        val service = Robolectric.buildService(TunnelService::class.java, intent(TunnelService.ACTION_START))
            .create().startCommand(0, 1)
        service.get().onTaskRemoved(null)

        await { shadowOf(service.get()).isStoppedBySelf }
        service.destroy()
        await { !TunnelService.state.value.isActive }
    }
}
