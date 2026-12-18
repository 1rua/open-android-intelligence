package com.openandroidintelligence.calls

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLogQuiescenceTest {
    @Test
    fun `quiescence and run share one mutex in both directions`() = runBlocking {
        val captureEntered = CompletableDeferred<Unit>()
        val releaseCapture = CompletableDeferred<Unit>()
        val runCoordinator = coordinator(
            provider = provider(flow {
                captureEntered.complete(Unit)
                releaseCapture.await()
            }),
        )
        val running = async { runCoordinator.runOnce(subscription()) }
        captureEntered.await()
        var quiesced = false
        val waitingQuiescence = async { runCoordinator.withSyncQuiesced { quiesced = true } }
        yield()
        assertFalse(quiesced)
        releaseCapture.complete(Unit)
        running.await()
        waitingQuiescence.await()
        assertTrue(quiesced)

        val quiescenceEntered = CompletableDeferred<Unit>()
        val releaseQuiescence = CompletableDeferred<Unit>()
        var captureStarted = false
        val quiescedCoordinator = coordinator(provider = provider(flow { captureStarted = true }))
        val holding = async {
            quiescedCoordinator.withSyncQuiesced {
                quiescenceEntered.complete(Unit)
                releaseQuiescence.await()
            }
        }
        quiescenceEntered.await()
        val waitingRun = async { quiescedCoordinator.runOnce(subscription()) }
        yield()
        assertFalse(captureStarted)
        releaseQuiescence.complete(Unit)
        holding.await()
        waitingRun.await()
        assertTrue(captureStarted)
    }
}
