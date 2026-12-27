package com.github.jaui.wgtun.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

@RunWith(AndroidJUnit4::class)
class NetworkWatchTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
    private val wifi: Network = ShadowNetwork.newInstance(1)
    private val mobile: Network = ShadowNetwork.newInstance(2)

    @Test
    fun `reports every change once, and whether a network is left`() {
        val reports = mutableListOf<Boolean>()
        val watch = NetworkWatch(context) { reports += it }

        watch.onAvailable(wifi)
        watch.onAvailable(wifi)
        assertEquals(listOf(true), reports)

        // From Wi-Fi to mobile data, first with both and then with neither for a moment.
        watch.onAvailable(mobile)
        watch.onLost(wifi)
        assertEquals(listOf(true, true, true), reports)
        watch.onLost(mobile)
        watch.onLost(mobile)
        assertEquals(listOf(true, true, true, false), reports)
    }

    @Test
    fun `listens from start to stop`() {
        val watch = NetworkWatch(context) { }
        watch.stop()

        watch.start()
        assertTrue(watch in connectivity.networkCallbacks)
        watch.stop()
        assertTrue(watch !in connectivity.networkCallbacks)
    }
}
