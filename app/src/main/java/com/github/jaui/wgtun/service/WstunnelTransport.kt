package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.Transport
import com.github.jaui.wgtun.tunnel.WstunnelProcess
import kotlinx.coroutines.Dispatchers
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

    override val isRunning: Boolean
        get() = process.isRunning

    override suspend fun killOrphans(): Int = withContext(Dispatchers.IO) { process.killOrphans() }

    override suspend fun start(
        profile: Profile,
        onExit: (exitCode: Int, requested: Boolean) -> Unit,
    ) = withContext(Dispatchers.IO) { process.start(profile, onExit) }

    /**
     * A timeout here is not an error the caller has to distinguish: whether the process is still
     * starting or already gone is answered by [isRunning], which reads the real state rather than
     * a guess.
     */
    override suspend fun awaitReady(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { runCatching { process.ready.await() }.isSuccess } == true

    override suspend fun stop() = withContext(Dispatchers.IO) { process.stop() }
}
