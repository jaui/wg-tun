package com.github.jaui.wgtun.tunnel

import android.content.Context
import com.github.jaui.wgtun.data.Profile
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Connects to a real wstunnel server and checks that a WireGuard handshake actually completes.
 *
 * This is the only test that proves the whole chain end to end. Everything else stops at "the
 * pieces start"; this one waits for wireguard-go to report a handshake and non-zero received
 * bytes, which cannot happen unless the transport, the config rewrite and the ordering are all
 * correct.
 *
 * Skips unless the server and config are supplied, so it never runs in a normal suite. Nothing
 * is persisted: the config is used in memory and written neither to Room nor to DataStore, so no
 * key material is left on the device.
 *
 * Config and server come in as instrumentation arguments, so no secret appears in the source:
 *
 * ```
 * adb shell am instrument -w \
 *   -e class com.github.jaui.wgtun.tunnel.RealServerE2ETest \
 *   -e serverUrl 'wss://host:443' -e wgConfigB64 '<base64>' \
 *   com.github.jaui.wgtun.debug.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class RealServerE2ETest {

    private companion object {
        const val TAG = "E2E"
        const val LOCAL_PORT = 51820
        const val READY_TIMEOUT_MS = 30_000L
        const val HANDSHAKE_TIMEOUT_MS = 45_000L
    }

    private lateinit var context: Context
    private var transport: WstunnelProcess? = null
    private var backend: GoBackend? = null
    private val wgTunnel = WgTunnel("e2e")

    @After
    fun tearDown() {
        runCatching { backend?.setState(wgTunnel, Tunnel.State.DOWN, null) }
        transport?.stop()
    }

    @Test
    fun handshakeCompletesThroughTheRealServer() = runBlocking {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()

        val serverUrl = args.getString("serverUrl").orEmpty()
        val wgConfigB64 = args.getString("wgConfigB64").orEmpty()
        val mtu = args.getString("mtu")?.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU
        assumeTrue("serverUrl / wgConfigB64 not supplied", serverUrl.isNotBlank() && wgConfigB64.isNotBlank())
        assumeTrue("VPN consent not granted", android.net.VpnService.prepare(context) == null)

        val wgConfigText = String(Base64.decode(wgConfigB64, Base64.DEFAULT))

        val Profile = Profile(
            serverUrl = serverUrl,
            pathPrefix = args.getString("pathPrefix").orEmpty(),
            localPort = LOCAL_PORT,
            remoteHost = "127.0.0.1",
            remotePort = 51820,
            udpTimeoutSec = 0,
            rustLog = "info",
        )

        // 1. transport
        val process = WstunnelProcess(context)
        transport = process
        process.killOrphans()
        process.start(Profile) { code, requested ->
            Log.i(TAG, "wstunnel exited code=$code requested=$requested")
        }
        val ready = withTimeoutOrNull(READY_TIMEOUT_MS) {
            runCatching { process.ready.await() }.isSuccess
        }
        assertEquals("transport never reported its listener:\n${LogBuffer.asText()}", true, ready)
        Log.i(TAG, "transport up against $serverUrl")

        // 2. WireGuard on top
        val tunnelled = WgConfigTransformer.tunnelled(
            original = wgConfigText,
            localPort = LOCAL_PORT,
            ownPackage = context.packageName,
            mtu = mtu,
        )
        val goBackend = GoBackend(context)
        backend = goBackend
        assertEquals(Tunnel.State.UP, goBackend.setState(wgTunnel, Tunnel.State.UP, tunnelled))
        Log.i(TAG, "WireGuard up with MTU $mtu, waiting for handshake")

        // 3. the actual proof: a completed handshake, reported by wireguard-go itself
        val peerKey = tunnelled.peers.single().publicKey
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        var handshakeAt = 0L
        var rx = 0L
        var tx = 0L
        while (System.currentTimeMillis() < deadline) {
            val stats = goBackend.getStatistics(wgTunnel).peer(peerKey)
            if (stats != null) {
                handshakeAt = stats.latestHandshakeEpochMillis
                rx = stats.rxBytes
                tx = stats.txBytes
                if (handshakeAt > 0L) break
            }
            Thread.sleep(1000)
        }

        Log.i(TAG, "handshakeEpochMillis=$handshakeAt rx=$rx tx=$tx")
        Log.i(TAG, "wstunnel log:\n${LogBuffer.asText()}")

        // Dump for the operator; nothing secret, only counters.
        File(context.getExternalFilesDir(null), "e2e-result.txt").writeText(
            "handshake=$handshakeAt rx=$rx tx=$tx mtu=$mtu\n\n${LogBuffer.asText()}"
        )

        assertTrue(
            "no WireGuard handshake within ${HANDSHAKE_TIMEOUT_MS / 1000}s " +
                "(tx=$tx rx=$rx). wstunnel log:\n${LogBuffer.asText()}",
            handshakeAt > 0L,
        )
        assertTrue("handshake reported but nothing was received", rx > 0L)

        // 4. optionally hold the tunnel open so a throughput run can be driven from outside.
        //
        // The measurement cannot happen inside this process: the app excludes its own package
        // from the VPN to break the routing loop, so any socket it opens bypasses the tunnel it
        // just built. Measuring has to come from another UID -- adb shell, for instance.
        val holdSeconds = args.getString("holdSeconds")?.toIntOrNull() ?: 0
        if (holdSeconds > 0) {
            Log.i(TAG, "holding the tunnel up for ${holdSeconds}s (mtu=$mtu) - measure now")
            repeat(holdSeconds) {
                Thread.sleep(1000)
                if (it % 10 == 0) {
                    val s = goBackend.getStatistics(wgTunnel).peer(peerKey)
                    Log.i(TAG, "hold t=${it}s rx=${s?.rxBytes} tx=${s?.txBytes}")
                }
            }
            val end = goBackend.getStatistics(wgTunnel).peer(peerKey)
            Log.i(TAG, "hold finished rx=${end?.rxBytes} tx=${end?.txBytes}")
        }
    }
}
