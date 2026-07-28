package com.github.jaui.wgtun.tunnel

import android.content.Context
import com.github.jaui.wgtun.data.Profile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end check of the phase 1 transport against a wstunnel server started on the device
 * itself, so no real server and no shared secret are needed.
 *
 * This is the test that actually proves the parts that cannot be checked on the JVM:
 * that the binary survives packaging, that it is executable from `nativeLibraryDir`, and
 * that [WstunnelProcess.READY_MARKER] still matches what this wstunnel build prints.
 */
@RunWith(AndroidJUnit4::class)
class WstunnelProcessTest {

    private companion object {
        const val SERVER_PORT = 18080
        const val LOCAL_UDP_PORT = 51899
        const val STARTUP_TIMEOUT_MS = 30_000L
    }

    private lateinit var context: Context
    private var server: Process? = null
    private var client: WstunnelProcess? = null

    private val binary: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libwstunnel.so")

    private fun config() = Profile(
        serverUrl = "ws://127.0.0.1:$SERVER_PORT",
        pathPrefix = "instrumentation-test",
        localPort = LOCAL_UDP_PORT,
        remoteHost = "127.0.0.1",
        remotePort = 51820,
        udpTimeoutSec = 0,
        rustLog = "info",
    )

    @Before
    fun startServer() {
        context = InstrumentationRegistry.getInstrumentation().targetContext

        val listening = CountDownLatch(1)
        val process = ProcessBuilder(
            binary.absolutePath,
            "server",
            "ws://0.0.0.0:$SERVER_PORT",
        ).redirectErrorStream(true).start()
        server = process

        Thread {
            // Tearing the server down closes this stream mid-read. An uncaught exception on
            // any thread takes the whole instrumentation process with it, so swallow it.
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.contains("Starting wstunnel server listening")) listening.countDown()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        assertTrue(
            "the test's own wstunnel server never came up",
            listening.await(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS),
        )
    }

    @After
    fun stopEverything() {
        client?.stop()
        server?.destroyForcibly()
        LogBuffer.clear()
    }

    @Test
    fun binaryIsShippedAndExecutable() {
        // Guards the two packaging settings that fail silently: the lib*.so name and
        // useLegacyPackaging. If either regresses, the file is missing or not executable.
        assertTrue("libwstunnel.so is missing from ${binary.parent}", binary.exists())
        assertTrue("libwstunnel.so is not executable", binary.canExecute())
    }

    @Test
    fun binaryRunsOnThisAbi() {
        val process = ProcessBuilder(binary.absolutePath, "--version")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        process.waitFor(10, TimeUnit.SECONDS)

        assertTrue("unexpected --version output: '$output'", output.contains("wstunnel"))
    }

    @Test
    fun clientReportsItsUdpListener() = runBlocking {
        val process = WstunnelProcess(context)
        client = process

        process.start(config()) { _, _ -> }

        val ready = withTimeoutOrNull(STARTUP_TIMEOUT_MS) {
            runCatching { process.ready.await() }.isSuccess
        }

        assertEquals(
            "READY_MARKER never matched. wstunnel's output was:\n" + LogBuffer.asText(),
            true,
            ready,
        )
        assertTrue("process died right after reporting ready", process.isRunning)
    }

    @Test
    fun stopTerminatesTheProcess() = runBlocking {
        val process = WstunnelProcess(context)
        client = process

        process.start(config()) { _, _ -> }
        withTimeoutOrNull(STARTUP_TIMEOUT_MS) { runCatching { process.ready.await() }.isSuccess }
        assertTrue(process.isRunning)

        process.stop()

        assertFalse("wstunnel survived stop()", process.isRunning)
    }

    @Test
    fun killOrphansReapsALeftoverProcess() {
        // Spawn a client outside of WstunnelProcess so nothing holds a handle to it -- the
        // situation after the app is killed and Android leaves the child behind.
        val orphan = ProcessBuilder(
            listOf(binary.absolutePath) + config().toArguments(),
        ).redirectErrorStream(true).start()

        try {
            assertTrue("the orphan did not start", orphan.isAlive)

            val killed = WstunnelProcess(context).killOrphans()

            assertTrue("killOrphans() found nothing to kill", killed >= 1)
            assertTrue(
                "the orphan is still alive after killOrphans()",
                orphan.waitFor(10, TimeUnit.SECONDS),
            )
        } finally {
            orphan.destroyForcibly()
        }
    }
}
