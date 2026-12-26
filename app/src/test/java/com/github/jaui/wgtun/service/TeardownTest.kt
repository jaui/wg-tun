package com.github.jaui.wgtun.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeardownTest {

    private val teardown =
        Teardown(CoroutineScope(SupervisorJob() + Dispatchers.Default), patienceMs = 50)

    @Test
    fun `a teardown that hangs does not hold up the main thread, and is still finished`() {
        val gate = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()

        // Would never return if it waited for the end.
        teardown.run {
            gate.await()
            done.complete(Unit)
        }
        assertTrue(!done.isCompleted)

        gate.complete(Unit)
        runBlocking { withTimeout(5_000) { done.await() } }
    }

    @Test
    fun `the next start waits for the last teardown`() = runBlocking {
        teardown.await()

        val gate = CompletableDeferred<Unit>()
        teardown.run { gate.await() }
        val next = async(Dispatchers.Default) { teardown.await() }
        assertNull(withTimeoutOrNull(100) { next.await() })

        gate.complete(Unit)
        withTimeout(5_000) { next.await() }
    }

    @Test
    fun `a later teardown does not make the next start forget an earlier one`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        teardown.run { gate.await() }
        teardown.run { }
        val next = async(Dispatchers.Default) { teardown.await() }
        assertNull(withTimeoutOrNull(100) { next.await() })

        gate.complete(Unit)
        withTimeout(5_000) { next.await() }
    }
}
