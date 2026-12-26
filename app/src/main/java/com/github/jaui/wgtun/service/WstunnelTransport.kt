package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.LocalPort
import com.github.jaui.wgtun.tunnel.Transport
import com.github.jaui.wgtun.tunnel.WstunnelProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adapts [WstunnelProcess] to the orchestrator's [Transport].
 *
 * An adapter rather than letting [WstunnelProcess] implement the interface directly: the process
 * class is covered by device tests that call it synchronously, and bending its signatures into
 * `suspend` shape would rewrite those tests to buy nothing. The blocking calls are moved onto
 * [Dispatchers.IO] here, which is where the constraint actually belongs.
 */
internal class WstunnelTransport(private val process: WstunnelProcess) : Transport {

    private companion object {
        /** How long a process that was just killed may take to give its port back. */
        const val PORT_RELEASE_MS = 2_000L
        const val PORT_POLL_MS = 100L

        /** Between wstunnel announcing its listener and either having it or being dead. */
        const val BIND_SETTLE_MS = 250L
    }

    override val isRunning: Boolean
        get() = process.isRunning

    override suspend fun killOrphans(): Int = withContext(Dispatchers.IO) { process.killOrphans() }

    override suspend fun start(
        profile: Profile,
        onProblem: (message: String?) -> Unit,
        onRefused: (message: String) -> Unit,
        onExit: (exitCode: Int, requested: Boolean) -> Unit,
    ) = withContext(Dispatchers.IO) {
        awaitFreePort(profile)
        process.start(profile, onProblem, onRefused, onExit)
    }

    private suspend fun awaitFreePort(profile: Profile) {
        var waited = 0L
        while (!LocalPort.isFree(profile)) {
            check(waited < PORT_RELEASE_MS) {
                "Local port ${profile.localPort} is already in use by another app. Close that " +
                    "app or choose a different local port in this profile."
            }
            delay(PORT_POLL_MS)
            waited += PORT_POLL_MS
        }
    }

    /**
     * The announcement alone does not count: wstunnel prints it before it binds the socket and
     * exits if that fails, so the process has to survive it as well.
     *
     * A timeout here is not an error the caller has to distinguish: whether the process is still
     * starting or already gone is answered by [isRunning], which reads the real state rather than
     * a guess.
     */
    override suspend fun awaitReady(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            try {
                process.ready.await()
                delay(BIND_SETTLE_MS)
                process.isRunning
            } catch (e: IllegalStateException) {
                // Also what a cancellation is, and that one must not be mistaken for an answer.
                if (e is CancellationException) throw e
                false
            }
        } == true

    override suspend fun stop() = withContext(Dispatchers.IO) { process.stop() }
}
