package com.openandroidintelligence.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class IndependentConnectionDiscoveryTest {
    @Test fun oneAccountTimeoutOrFailureDoesNotDiscardOtherSuccessfulDiscoveries() = runBlocking {
        val unavailable = mutableSetOf<String>()
        val found = independentConnectionDiscovery(listOf("slow", "failed", "replaced", "healthy"), timeoutMillis = 40,
            discover = { id -> when (id) {
                "slow" -> awaitCancellation()
                "failed" -> error("synthetic network failure")
                "replaced" -> throw CancellationException("profile replaced")
                else -> id
            } }, unavailable = { unavailable += it }).toList()
        assertEquals(listOf("healthy"), found)
        assertEquals(setOf("slow", "failed", "replaced"), unavailable)
    }

    @Test fun parentCancellationStopsEveryPendingDiscovery() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var stopped = 0
        var unavailable = 0
        val job = launch {
            independentConnectionDiscovery(listOf("a", "b"), discover = { id ->
                try {
                    if (id == "b") started.complete(Unit)
                    awaitCancellation()
                } finally { stopped++ }
            }, unavailable = { unavailable++ }).collect { _: Nothing -> error("No account completed") }
        }
        withTimeout(2_000) { started.await() }
        job.cancelAndJoin()
        assertEquals(2, stopped)
        assertEquals("Parent cancellation must not become an individual connection failure", 0, unavailable)
    }
}
