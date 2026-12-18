package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RemoteScreenConnectionTest {
    @Test fun explicitBackgroundBindingDoesNotDependOnSelectedChatAccount() = runTest {
        val fixture = RemoteScreenFixture()
        val foreground = fixture.runtime.binding()!!
        val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 7L }
        fixture.grant("background-read", ScreenPermission.READ, binding = background)
        fixture.runtime.selectConnection(foreground)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "background-read",
            accountId = "background", pairingId = "core-b-pairing"), "revision"))
        assertEquals(foreground, fixture.runtime.binding())
        assertNull(fixture.runtime.authorization.status(foreground).session)
    }

    @Test fun multipleConnectionsRejectImplicitBindingInsteadOfGuessingSelectedChat() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
        assertEquals("SCREEN_CONNECTION_BINDING_REQUIRED", screenFailureCode {
            fixture.runtime.installRequestAuthorization("ambiguous", setOf(ScreenPermission.READ), 61_000,
                Json.sha256(Json.parse("{}"))) {}
        })
        assertEquals(0, fixture.backend.reads)
    }

    @Test fun scopedDisconnectCancelsOnlyItsOwnerAndLetsOtherConnectionLeaveFifoQueue() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val foreground = fixture.runtime.binding()!!
        val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
        var starts = 0
        fixture.backend.actionBlock = { if (++starts == 1) awaitCancellation() }
        fixture.grant("foreground", ScreenPermission.CONTROL, controlInput, binding = foreground)
        fixture.grant("background", ScreenPermission.CONTROL, controlInput, binding = background)
        val first = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "foreground") } }
        runCurrent()
        val queued = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "background", "background", "core-b-pairing") }
        runCurrent()
        assertFalse(queued.isCompleted)
        fixture.runtime.disconnectConnection(foreground)
        assertEquals("SCREEN_CONNECTION_TIMED_OUT", first.await())
        assertEquals(true, JsonFields.bool(queued.await(), "performed"))
        assertEquals(1, fixture.backend.actions)
        assertTrue(fixture.source.active)
        assertEquals(0, fixture.released)
    }

    @Test fun selectedConnectionDisconnectCannotCancelBackgroundControlOrItsQueuedRead() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val foreground = fixture.runtime.binding()!!
        val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
        val release = CompletableDeferred<Unit>()
        fixture.backend.actionBlock = { release.await() }
        fixture.grant("background-control", ScreenPermission.CONTROL, controlInput, binding = background)
        val control = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "background-control", "background", "core-b-pairing") }
        runCurrent()
        fixture.runtime.selectConnection(foreground)
        fixture.runtime.disconnect()
        fixture.grant("background-read", ScreenPermission.READ, binding = background)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "background-read",
            accountId = "background", pairingId = "core-b-pairing"), "revision"))
        assertFalse(control.isCompleted)
        release.complete(Unit)
        assertEquals(true, JsonFields.bool(control.await(), "performed"))
        assertNull(fixture.runtime.binding())
        assertNull(fixture.provider(ScreenPermission.CONTROL).availability())
    }

    @Test fun sameAccountAndPairingOnDifferentCoresHaveIndependentOpaqueBindingsAndPixels() = runTest {
        val fixture = RemoteScreenFixture()
        val coreA = fixture.runtime.binding()!!
        val coreB = fixture.runtime.registerConnection("account", "pairing", 1) { fixture.revision }
        assertNotEquals(coreA.revision.connectionGeneration, coreB.revision.connectionGeneration)
        fixture.grant("capture-a", ScreenPermission.CAPTURE, binding = coreA)
        val imageA = JsonFields.string(fixture.invoke(ScreenPermission.CAPTURE, id = "capture-a"), "imageId")!!
        fixture.runtime.finishRequest("capture-a", coreA)
        val readA = """{"operation":"read","imageId":"$imageA","offset":0}"""
        fixture.grant("read-a-as-b", ScreenPermission.CAPTURE, readA, binding = coreB)
        assertEquals("SCREEN_IMAGE_UNAVAILABLE", screenFailureCode { fixture.invoke(ScreenPermission.CAPTURE, readA, "read-a-as-b") })
        fixture.runtime.finishRequest("read-a-as-b", coreB)
        fixture.grant("capture-b", ScreenPermission.CAPTURE, binding = coreB)
        val imageB = JsonFields.string(fixture.invoke(ScreenPermission.CAPTURE, id = "capture-b"), "imageId")!!
        fixture.runtime.finishRequest("capture-b", coreB)
        fixture.runtime.disconnectConnection(coreA)
        val readB = """{"operation":"read","imageId":"$imageB","offset":0}"""
        fixture.grant("read-b", ScreenPermission.CAPTURE, readB, binding = coreB)
        assertEquals(32_768, JsonFields.string(fixture.invoke(ScreenPermission.CAPTURE, readB, "read-b"), "data")!!.length)
        assertEquals(0, fixture.released)
    }

    @Test fun policyRevisionChangesInvalidateOldRequestsButSameConnectionCanInstallFreshDecision() = runTest {
        val fixture = RemoteScreenFixture()
        val registered = fixture.runtime.binding()!!
        fixture.grant("old", ScreenPermission.READ, binding = registered)
        fixture.revision++
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.invoke(ScreenPermission.READ, id = "old") })
        fixture.grant("fresh", ScreenPermission.READ, binding = registered)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "fresh"), "revision"))
        fixture.runtime.disconnectConnection(registered)
        assertNull(fixture.provider(ScreenPermission.READ).availability())
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.grant("after-disconnect", ScreenPermission.READ, binding = registered) })
    }

    @Test fun globalEmergencyStopAndDisconnectAllInvalidateEveryRegisteredConnectionRequest() = runTest {
        for (logout in listOf(false, true)) {
            val fixture = RemoteScreenFixture(testScheduler.timeSource)
            val foreground = fixture.runtime.binding()!!
            val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
            fixture.backend.actionBlock = { awaitCancellation() }
            fixture.grant("first", ScreenPermission.CONTROL, controlInput, binding = foreground)
            fixture.grant("second", ScreenPermission.CONTROL, controlInput, binding = background)
            val first = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "first") } }
            runCurrent()
            val second = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "second", "background", "core-b-pairing") } }
            runCurrent()
            if (logout) fixture.runtime.disconnectAll() else fixture.runtime.revoke()
            val expected = if (logout) "SCREEN_CONNECTION_TIMED_OUT" else "SCREEN_CONTROL_REVOKED"
            assertEquals(expected, first.await()); assertEquals(expected, second.await())
            assertEquals(0, fixture.backend.actions)
            if (logout) {
                assertNull(fixture.provider(ScreenPermission.READ).availability())
                assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.grant("after-logout", ScreenPermission.READ, binding = foreground) })
            }
        }
    }

    @Test fun disconnectingOneConnectionDuringAdmissionDoesNotInvalidateOthersDecision() = runTest {
        val fixture = RemoteScreenFixture()
        val foreground = fixture.runtime.binding()!!
        val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode {
            fixture.grant("revoked", ScreenPermission.READ, binding = foreground) { fixture.runtime.disconnectConnection(foreground) }
        })
        fixture.grant("valid", ScreenPermission.READ, binding = background)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "valid",
            accountId = "background", pairingId = "core-b-pairing"), "revision"))
    }

    @Test fun cancellingOneRequestCannotClearAnotherConnectionsCapture() = runTest {
        val fixture = RemoteScreenFixture()
        val foreground = fixture.runtime.binding()!!
        val background = fixture.runtime.registerConnection("background", "core-b-pairing", 3) { 1L }
        fixture.grant("capture-background", ScreenPermission.CAPTURE, binding = background)
        val image = JsonFields.string(fixture.invoke(ScreenPermission.CAPTURE, id = "capture-background",
            accountId = "background", pairingId = "core-b-pairing"), "imageId")!!
        fixture.runtime.finishRequest("capture-background", background)
        fixture.grant("cancel-foreground", ScreenPermission.READ, binding = foreground)
        fixture.runtime.cancelRequest("cancel-foreground", foreground)
        val input = """{"operation":"read","imageId":"$image","offset":0}"""
        fixture.grant("read-background", ScreenPermission.CAPTURE, input, binding = background)
        assertEquals(32_768, JsonFields.string(fixture.invoke(ScreenPermission.CAPTURE, input, "read-background",
            "background", "core-b-pairing"), "data")!!.length)
    }

    @Test fun sameRawIdFromAnotherCoreIsRejectedAtomicallyWithoutReplacingOriginalApproval() = runTest {
        for (sameIdentity in listOf(false, true)) {
            val fixture = RemoteScreenFixture()
            val coreA = fixture.runtime.binding()!!
            val coreB = fixture.runtime.registerConnection(if (sameIdentity) "account" else "other",
                if (sameIdentity) "pairing" else "other-pairing", 1) { fixture.revision }
            fixture.grant("shared-id", ScreenPermission.READ, binding = coreA)
            assertEquals("SCREEN_REQUEST_ID_COLLISION", screenFailureCode {
                fixture.grant("shared-id", ScreenPermission.READ, binding = coreB)
            })
            fixture.runtime.finishRequest("shared-id", coreB)
            fixture.runtime.cancelRequest("shared-id", coreB)
            assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "shared-id"), "revision"))
            fixture.runtime.finishRequest("shared-id", coreA)
            fixture.grant("shared-id", ScreenPermission.READ, binding = coreB)
            assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "shared-id",
                accountId = coreB.accountId, pairingId = coreB.pairingId), "revision"))
        }
    }

    @Test fun lateOldOwnerCleanupCannotCancelNewOwnersSameRawIdOrRenewItsLease() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val coreA = fixture.runtime.binding()!!
        val coreB = fixture.runtime.registerConnection("account", "pairing", 1) { fixture.revision }
        fixture.grant("reused-id", ScreenPermission.READ, binding = coreA)
        fixture.invoke(ScreenPermission.READ, id = "reused-id")
        fixture.runtime.finishRequest("reused-id", coreA)
        fixture.runtime.disconnectConnection(coreA)
        fixture.backend.actionBlock = { awaitCancellation() }
        fixture.grant("reused-id", ScreenPermission.CONTROL, controlInput, binding = coreB)
        val executing = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "reused-id") } }
        runCurrent()
        fixture.runtime.finishRequest("reused-id", coreA)
        fixture.runtime.cancelRequest("reused-id", coreA)
        assertEquals("SCREEN_CONTROL_LEASE_INACTIVE", screenFailureCode { fixture.runtime.heartbeatControl("reused-id", coreA) })
        // Even copying the current generation cannot override a mismatched owner tuple.
        fixture.runtime.cancelRequest("reused-id", coreB.copy(accountId = "wrong-account"))
        assertFalse(executing.isCompleted)
        fixture.runtime.finishRequest("reused-id", coreB)
        assertEquals("SCREEN_CONTROL_CANCELLED", executing.await())
        assertEquals(0, fixture.backend.actions)
    }

    @Test fun rawLifecycleEntryPointsAlwaysRejectInsteadOfGuessingRequestOwner() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.grant("request", ScreenPermission.READ)
        assertEquals("SCREEN_CONNECTION_BINDING_REQUIRED", screenFailureCode { fixture.runtime.finishRequest("request") })
        assertEquals("SCREEN_CONNECTION_BINDING_REQUIRED", screenFailureCode { fixture.runtime.cancelRequest("request") })
        assertEquals("SCREEN_CONNECTION_BINDING_REQUIRED", screenFailureCode { fixture.runtime.heartbeatControl("request") })
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ), "revision"))
    }

    @Test fun rawIdReservationSurvivesCancellationUntilTheOldExecutionActuallyExits() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val coreA = fixture.runtime.binding()!!
        val coreB = fixture.runtime.registerConnection("other", "core-b", 1) { fixture.revision }
        val cleanup = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        fixture.backend.actionBlock = {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanupEntered.complete(Unit); cleanup.await() } }
        }
        fixture.grant("same", ScreenPermission.CONTROL, controlInput, binding = coreA)
        val executing = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "same") } }
        runCurrent()
        fixture.runtime.finishRequest("same", coreA)
        runCurrent()
        cleanupEntered.await()
        assertEquals("SCREEN_REQUEST_ID_COLLISION", screenFailureCode { fixture.grant("same", ScreenPermission.READ, binding = coreB) })
        cleanup.complete(Unit)
        assertEquals("SCREEN_CONTROL_CANCELLED", executing.await())
        fixture.grant("same", ScreenPermission.READ, binding = coreB)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "same",
            accountId = "other", pairingId = "core-b"), "revision"))
    }

    @Test fun simultaneousCrossCoreAdmissionHasOneOwnerAndOneTypedCollision() = runTest {
        val fixture = RemoteScreenFixture()
        val coreA = fixture.runtime.binding()!!
        val coreB = fixture.runtime.registerConnection("account", "pairing", 1) { fixture.revision }
        val results = listOf(coreA, coreB).map { owner ->
            async(Dispatchers.Default) { screenFailureCode { fixture.grant("concurrent", ScreenPermission.READ, binding = owner) } }
        }.awaitAll()
        assertEquals(1, results.count { it == null })
        assertEquals(1, results.count { it == "SCREEN_REQUEST_ID_COLLISION" })
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "concurrent"), "revision"))
    }
}
