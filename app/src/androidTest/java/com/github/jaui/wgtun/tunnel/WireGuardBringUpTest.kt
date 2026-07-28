package com.github.jaui.wgtun.tunnel

import android.content.Context
import com.github.jaui.wgtun.data.Profile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Brings a real WireGuard tunnel up through a real wstunnel transport, both running on the
 * device, and takes it down again in the documented order.
 *
 * No handshake is expected — there is no peer behind the transport. What this proves is the
 * part that only fails on a device: that `GoBackend` can create the TUN interface, that
 * wireguard-go accepts the transformed config, and that the teardown order holds.
 *
 * Requires VPN consent, which cannot be clicked from a test. Grant it before running:
 * ```
 * adb shell appops set com.github.jaui.wgtun.debug ACTIVATE_VPN allow
 * ```
 * Without it the test skips rather than fails, so the suite stays green on a fresh device.
 */
@RunWith(AndroidJUnit4::class)
class WireGuardBringUpTest {

    private companion object {
        const val SERVER_PORT = 18082
        const val LOCAL_UDP_PORT = 51898
        const val STARTUP_TIMEOUT_MS = 30_000L
    }

    private lateinit var context: Context
    private var server: Process? = null
    private var transport: WstunnelProcess? = null
    private var backend: GoBackend? = null
    private val wgTunnel = WgTunnel("itest")

    private val binary: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libwstunnel.so")

    /** A self-contained config: throwaway keys, endpoint pointed at the local transport. */
    private fun exportedConfig(): String {
        val us = KeyPair()
        val them = KeyPair()
        return """
            [Interface]
            PrivateKey = ${us.privateKey.toBase64()}
            Address = 10.10.10.2/32

            [Peer]
            PublicKey = ${them.publicKey.toBase64()}
            AllowedIPs = 10.10.10.0/24
            Endpoint = example.invalid:51820
        """.trimIndent()
    }

    @Before
    fun startTransport() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("VPN consent not granted - see the KDoc", android.net.VpnService.prepare(context) == null)

        val listening = CountDownLatch(1)
        val process = ProcessBuilder(binary.absolutePath, "server", "ws://0.0.0.0:$SERVER_PORT")
            .redirectErrorStream(true).start()
        server = process
        Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.contains("Starting wstunnel server listening")) listening.countDown()
                    }
                }
            }
        }.apply { isDaemon = true }.start()
        assertTrue(listening.await(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @After
    fun tearDown() {
        // Reverse order, the same as TunnelService: WireGuard first, transport underneath.
        runCatching { backend?.setState(wgTunnel, Tunnel.State.DOWN, null) }
        transport?.stop()
        server?.destroyForcibly()
        LogBuffer.clear()
    }

    @Test
    fun wireGuardComesUpOnTopOfTheTransport() = runBlocking {
        val Profile = Profile(
            serverUrl = "ws://127.0.0.1:$SERVER_PORT",
            pathPrefix = "",
            localPort = LOCAL_UDP_PORT,
            remoteHost = "127.0.0.1",
            remotePort = 51820,
            udpTimeoutSec = 0,
            rustLog = "info",
        )

        val process = WstunnelProcess(context)
        transport = process
        process.start(Profile) { _, _ -> }

        val ready = withTimeoutOrNull(STARTUP_TIMEOUT_MS) {
            runCatching { process.ready.await() }.isSuccess
        }
        assertEquals("transport never reported its listener", true, ready)

        val tunnelled = WgConfigTransformer.tunnelled(
            original = exportedConfig(),
            localPort = LOCAL_UDP_PORT,
            ownPackage = context.packageName,
        )

        val goBackend = GoBackend(context)
        backend = goBackend

        val state = goBackend.setState(wgTunnel, Tunnel.State.UP, tunnelled)

        assertEquals(Tunnel.State.UP, state)
        assertTrue(
            "wireguard-go did not report the tunnel as running",
            goBackend.runningTunnelNames.contains(wgTunnel.name),
        )

        // And down again, so the reverse order is exercised too.
        assertEquals(Tunnel.State.DOWN, goBackend.setState(wgTunnel, Tunnel.State.DOWN, null))
    }
}
