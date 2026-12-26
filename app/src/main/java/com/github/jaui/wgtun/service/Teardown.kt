package com.github.jaui.wgtun.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finishes taking a tunnel down after the service that ran it is gone.
 *
 * It has to be finished, because Android does not reap the child process, and an interface nobody
 * owns stays up. But it can take seconds, and ending the VPN service even needs the main thread
 * that `onDestroy` runs on. So it goes on in a scope of its own, and only gets a moment of the
 * main thread's time: that is usually enough, and long before Android calls the app hung.
 */
internal class Teardown(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val patienceMs: Long = 1_000L,
) {

    @Volatile
    private var pending: Job? = null

    /** Runs [action] to its end, but does not wait longer than [patienceMs] for it. */
    fun run(action: suspend () -> Unit) {
        val previous = pending
        val job = scope.launch {
            action()
            // So that the latest one stands for all of them.
            previous?.join()
        }
        pending = job
        runBlocking { withTimeoutOrNull(patienceMs) { job.join() } }
    }

    /** To be called before the next tunnel is started: both want the same port and interface. */
    suspend fun await() {
        pending?.join()
    }
}
