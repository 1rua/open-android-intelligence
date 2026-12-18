package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RemoteScreenRuntimeTest {
    @Test fun screenReadCaptureControlAvailabilityDoesNotRequireLegacyConnectionRegistration() {
        val backend = ScreenTestBackend()
        val source = ScreenTestCapture()
        val runtime = RemoteScreenRuntime(backend, source)
        val byPermission = mapOf(
            ScreenPermission.READ to runtime.providers.single { it.primitiveId == "kernel.screen.read" },
            ScreenPermission.CAPTURE to runtime.providers.single { it.primitiveId == "kernel.screen.capture" },
            ScreenPermission.CONTROL to runtime.providers.single { it.primitiveId == "kernel.screen.control" },
        )
        // 未调用旧架构 registerConnection / connect 时，只要本机无障碍与截图源就绪，三项均不再报 SCREEN_CONNECTION_REQUIRED。
        assertNull(byPermission.getValue(ScreenPermission.READ).availability())
        assertNull(byPermission.getValue(ScreenPermission.CAPTURE).availability())
        assertNull(byPermission.getValue(ScreenPermission.CONTROL).availability())

        // 无障碍断连与截图未授权时，如实暴露具体系统就绪阻塞码。
        backend.denial = "ACCESSIBILITY_SERVICE_UNAVAILABLE"
        source.active = false
        assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", byPermission.getValue(ScreenPermission.READ).availability())
        assertEquals("SCREEN_CAPTURE_AUTHORIZATION_REQUIRED", byPermission.getValue(ScreenPermission.CAPTURE).availability())
        assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", byPermission.getValue(ScreenPermission.CONTROL).availability())
    }

    @Test fun readyProvidersAreDiscoverableWithoutLegacySessionButInvocationRequiresDriverDecision() = runTest {
        val fixture = RemoteScreenFixture()
        assertNull(fixture.provider(ScreenPermission.READ).availability())
        assertNull(fixture.provider(ScreenPermission.CAPTURE).availability())
        assertNull(fixture.provider(ScreenPermission.CONTROL).availability())
        for (permission in ScreenPermission.entries) {
            assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(permission) })
        }
        assertEquals(0, fixture.backend.reads)
        assertEquals(0, fixture.backend.actions)
        assertEquals(0, fixture.source.captures)
    }

    @Test fun legacySessionAloneCannotAuthorizeAnyRemotePrimitive() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.runtime.authorization.start(fixture.runtime.binding()!!, setOf(ScreenPermission.READ), ttlMillis = 60_000)
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.READ) })
        assertEquals(0, fixture.backend.reads)
    }

    @Test fun globalReadDecisionWorksWithoutOpeningAnOaiScreenSession() = runTest {
        val fixture = RemoteScreenFixture()
        val result = fixture.call(ScreenPermission.READ, """{"operation":"snapshot","maxNodes":5}""")
        assertEquals("revision", JsonFields.string(result, "revision"))
        assertEquals(5, fixture.backend.query!!.maxNodes)
        assertNull(fixture.runtime.authorization.status(fixture.runtime.binding()!!).session)
    }

    @Test fun eachRequestPermissionIsIndependentAndNeverExpandsToOtherScreenCapabilities() = runTest {
        val fixture = RemoteScreenFixture()
        for (allowed in ScreenPermission.entries) {
            val id = "request-$allowed"
            fixture.grant(id, allowed, controlInput)
            for (denied in ScreenPermission.entries.filter { it != allowed }) {
                assertEquals("SCREEN_PERMISSION_REQUIRED", screenFailureCode { fixture.invoke(denied, controlInput, id) })
            }
            fixture.runtime.finishRequest(id, fixture.runtime.binding()!!)
        }
        assertEquals(0, fixture.backend.reads)
        assertEquals(0, fixture.backend.actions)
        assertEquals(0, fixture.source.captures)
    }

    @Test fun controlCompatibilityApiUsesOnlyControlAndDoesNotRequireLegacyConfirmation() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.runtime.installControlAuthorization("request", Json.sha256(Json.parse(controlInput)), 61_000) {}
        val result = fixture.invoke(ScreenPermission.CONTROL, controlInput)
        assertEquals(true, JsonFields.bool(result, "performed"))
        assertEquals(JsonValue.JNull, JsonFields.field(result, "screen"))
        assertEquals("SCREEN_READ_PERMISSION_REQUIRED", JsonFields.string(result, "stateError"))
        assertTrue(fixture.backend.sawLease)
        assertEquals(1, fixture.backend.actions)
        assertEquals(0, fixture.backend.reads)
        assertNull(fixture.runtime.authorization.status(fixture.runtime.binding()!!).session)
        fixture.runtime.finishRequest("request", fixture.runtime.binding()!!)
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput) })
    }

    @Test fun 兼容操控仍返回独立读取权限覆盖的动作后屏幕树() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.runtime.installRequestAuthorization("request", setOf(ScreenPermission.CONTROL, ScreenPermission.READ),
            61_000, Json.sha256(Json.parse(controlInput))) {}

        val result = fixture.invoke(ScreenPermission.CONTROL, controlInput)
        val screen = JsonFields.obj(JsonFields.field(result, "screen"))
        assertEquals("revision", JsonFields.string(screen, "revision"))
        assertEquals(JsonValue.JNull, JsonFields.field(result, "stateError"))
        assertEquals(true, JsonFields.bool(result, "performed"))
        assertEquals(1, fixture.backend.actions)
        assertEquals(1, fixture.backend.reads)
        fixture.runtime.finishRequest("request", fixture.runtime.binding()!!)
    }

    @Test fun oldSessionExpiryAndReplacementCannotVetoCurrentGlobalPolicyDecision() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.runtime.authorization.start(fixture.runtime.binding()!!, setOf(ScreenPermission.READ), ttlMillis = 1)
        fixture.grant("request", ScreenPermission.CONTROL, controlInput)
        fixture.now += 2
        assertNull(fixture.runtime.status().local!!.session)
        fixture.runtime.authorization.start(fixture.runtime.binding()!!, setOf(ScreenPermission.CAPTURE), ttlMillis = 60_000)
        assertEquals(true, JsonFields.bool(fixture.invoke(ScreenPermission.CONTROL, controlInput), "performed"))
        assertEquals(0, fixture.released)
    }

    @Test fun switchingChatPreservesOtherAuthenticatedConnectionRequestsWithoutNewOaiSession() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.grant("old", ScreenPermission.READ)
        fixture.runtime.connect("other-account", "other-core-pairing", 2) { fixture.revision }
        fixture.runtime.connectionChanged(true)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "old"), "revision"))
        fixture.grant("new", ScreenPermission.READ)
        val result = fixture.invoke(ScreenPermission.READ, id = "new", accountId = "other-account", pairingId = "other-core-pairing")
        assertEquals("revision", JsonFields.string(result, "revision"))
        assertNull(fixture.runtime.authorization.status(fixture.runtime.binding()!!).session)
        assertEquals(true, JsonFields.bool(fixture.call(ScreenPermission.CONTROL, controlInput,
            accountId = "other-account", pairingId = "other-core-pairing"), "performed"))
    }

    @Test fun identityAndParametersAreCheckedAgainstTheTrustedRequestDecision() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.grant("request", ScreenPermission.CONTROL, controlInput)
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, accountId = "other") })
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, pairingId = "other") })
        assertEquals("SCREEN_CONFIRMATION_MISMATCH", screenFailureCode {
            fixture.invoke(ScreenPermission.CONTROL, controlInput.replace("back", "home"))
        })
        assertEquals(0, fixture.backend.actions)
    }

    @Test fun currentGlobalCallbackIsCheckedBeforeReadAndBeforeReturningData() = runTest {
        val fixture = RemoteScreenFixture()
        var allowed = true
        fixture.grant("request", ScreenPermission.READ) {
            if (!allowed) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
        }
        fixture.backend.onRead = { allowed = false }
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", screenFailureCode { fixture.invoke(ScreenPermission.READ) })
        assertEquals(1, fixture.backend.reads)
    }

    @Test fun policyRevisionExpiryAndDisconnectPreventExecutingOldRequest() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.grant("request", ScreenPermission.CONTROL, controlInput)
        fixture.revision++
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput) })
        fixture.runtime.finishRequest("request", fixture.runtime.binding()!!)
        fixture.grant("expired", ScreenPermission.CONTROL, controlInput, expiresAt = fixture.now + 1)
        fixture.now++
        assertEquals("SCREEN_REQUEST_EXPIRED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "expired") })
        fixture.runtime.connectionChanged(false)
        assertNull("A stream outage does not erase the authenticated relationship", fixture.provider(ScreenPermission.CONTROL).availability())
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "expired") })
        fixture.runtime.disconnectConnection(fixture.runtime.binding()!!)
        // 断开旧连接登记不影响本机无障碍服务就绪态，但旧 binding 绝不能再安装或执行任何请求。
        assertNull(fixture.provider(ScreenPermission.CONTROL).availability())
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "expired") })
        assertEquals(0, fixture.backend.actions)
    }

    @Test fun eventStreamReconnectKeepsAuthenticatedDriverHandleButNeverRevivesAnOldApproval() = runTest {
        val fixture = RemoteScreenFixture()
        val owner = fixture.runtime.binding()!!
        fixture.grant("old-request", ScreenPermission.READ, binding = owner)
        fixture.runtime.connectionChanged(false)
        fixture.runtime.connectionChanged(true)
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode {
            fixture.invoke(ScreenPermission.READ, id = "old-request")
        })
        // Runtime's selected driver holds this exact authenticated registration across SSE reconnect.
        fixture.grant("new-request", ScreenPermission.READ, binding = owner)
        assertEquals("revision", JsonFields.string(fixture.invoke(ScreenPermission.READ, id = "new-request"), "revision"))
        fixture.runtime.disconnectConnection(owner)
        assertEquals("SCREEN_SESSION_BINDING_CHANGED", screenFailureCode {
            fixture.grant("after-logout", ScreenPermission.READ, binding = owner)
        })
    }

    @Test fun globalPermissionNeverReplacesAccessibilityLockScreenOrMediaProjectionChecks() = runTest {
        val fixture = RemoteScreenFixture()
        fixture.backend.denial = "ACCESSIBILITY_SERVICE_UNAVAILABLE"
        assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", screenFailureCode { fixture.call(ScreenPermission.READ) })
        assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", screenFailureCode { fixture.call(ScreenPermission.CONTROL, controlInput) })
        fixture.backend.denial = "SCREEN_DEVICE_LOCKED"
        assertEquals("SCREEN_DEVICE_LOCKED", screenFailureCode { fixture.call(ScreenPermission.CONTROL, controlInput) })
        fixture.captureError = "SCREEN_DEVICE_LOCKED"
        assertEquals("SCREEN_DEVICE_LOCKED", screenFailureCode { fixture.call(ScreenPermission.CAPTURE) })
        fixture.captureError = null
        fixture.source.active = false
        assertEquals("SCREEN_CAPTURE_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.call(ScreenPermission.CAPTURE) })
        assertEquals(0, fixture.backend.actions)
        assertEquals(0, fixture.source.captures)
    }

    @Test fun screenshotChunksUseFreshCaptureDecisionsAndSurviveFinishingCaptureRequest() = runTest {
        val fixture = RemoteScreenFixture()
        val image = fixture.call(ScreenPermission.CAPTURE)
        val id = JsonFields.string(image, "imageId")!!
        val first = fixture.call(ScreenPermission.CAPTURE, """{"operation":"read","imageId":"$id","offset":0}""")
        assertEquals(32_768, JsonFields.string(first, "data")!!.length)
        assertEquals(false, JsonFields.bool(first, "eof"))
        val second = fixture.call(ScreenPermission.CAPTURE, """{"operation":"read","imageId":"$id","offset":24576}""")
        assertEquals(true, JsonFields.bool(second, "eof"))
        val released = fixture.call(ScreenPermission.CAPTURE, """{"operation":"release","imageId":"$id"}""")
        assertEquals(true, JsonFields.bool(released, "released"))
        assertEquals("SCREEN_IMAGE_UNAVAILABLE", screenFailureCode {
            fixture.call(ScreenPermission.CAPTURE, """{"operation":"read","imageId":"$id","offset":0}""")
        })
        assertEquals(1, fixture.source.captures)
    }

    @Test fun readOnlyDecisionCannotDownloadAnExistingScreenshot() = runTest {
        val fixture = RemoteScreenFixture()
        val id = JsonFields.string(fixture.call(ScreenPermission.CAPTURE), "imageId")!!
        val input = """{"operation":"read","imageId":"$id","offset":0}"""
        fixture.grant("reader", ScreenPermission.READ, input)
        assertEquals("SCREEN_PERMISSION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.CAPTURE, input, "reader") })
    }

    @Test fun connectionSwitchCannotReadOldCaptureHandlesEvenWithNewCapturePermission() = runTest {
        val fixture = RemoteScreenFixture()
        val id = JsonFields.string(fixture.call(ScreenPermission.CAPTURE), "imageId")!!
        fixture.runtime.disconnectConnection(fixture.runtime.binding()!!)
        fixture.runtime.connect("account", "pairing", 2) { fixture.revision }
        fixture.runtime.connectionChanged(true)
        fixture.source.active = true // Simulate an independently granted system projection.
        assertEquals("SCREEN_IMAGE_UNAVAILABLE", screenFailureCode {
            fixture.call(ScreenPermission.CAPTURE, """{"operation":"read","imageId":"$id","offset":0}""")
        })
    }

    @Test fun systemProjectionRevocationClearsCapturedBytesBeforeAnotherRequestCanReadThem() = runTest {
        val fixture = RemoteScreenFixture()
        val id = JsonFields.string(fixture.call(ScreenPermission.CAPTURE), "imageId")!!
        fixture.runtime.captureStopped()
        fixture.source.active = true
        assertEquals("SCREEN_IMAGE_UNAVAILABLE", screenFailureCode {
            fixture.call(ScreenPermission.CAPTURE, """{"operation":"read","imageId":"$id","offset":0}""")
        })
    }

    @Test fun screenshotPolicyRevocationDuringCapturePreventsPublishingAnImage() = runTest {
        val fixture = RemoteScreenFixture()
        var allowed = true
        fixture.source.onCapture = { allowed = false }
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", screenFailureCode {
            fixture.call(ScreenPermission.CAPTURE, revalidate = {
                if (!allowed) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
            })
        })
        assertEquals(1, fixture.source.captures)
    }

    @Test fun controlFifoUsesFreshGlobalDecisionsAndReadsDoNotAcquireControlLock() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val blocked = CompletableDeferred<Unit>()
        fixture.backend.actionBlock = { if (fixture.backend.actions == 0) blocked.await() }
        val order = mutableListOf<String>()
        for (id in listOf("first", "second", "third")) fixture.grant(id, ScreenPermission.CONTROL, controlInput)
        val first = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "first"); order += "first" }
        runCurrent()
        val second = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "second"); order += "second" }
        runCurrent()
        val third = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "third"); order += "third" }
        runCurrent()
        assertEquals("revision", JsonFields.string(fixture.call(ScreenPermission.READ), "revision"))
        assertFalse(second.isCompleted)
        blocked.complete(Unit)
        first.await(); second.await(); third.await()
        assertEquals(listOf("first", "second", "third"), order)
        assertEquals(3, fixture.backend.actions)
    }

    @Test fun queuedControlRechecksGlobalPolicyBeforeItsFirstSystemEffect() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val blocked = CompletableDeferred<Unit>()
        fixture.backend.actionBlock = { if (fixture.backend.actions == 0) blocked.await() }
        fixture.grant("first", ScreenPermission.CONTROL, controlInput)
        var allowed = true
        fixture.grant("second", ScreenPermission.CONTROL, controlInput) {
            if (!allowed) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
        }
        val first = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "first") }
        runCurrent()
        val second = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "second") } }
        runCurrent()
        allowed = false
        blocked.complete(Unit); first.await()
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", second.await())
        assertEquals(1, fixture.backend.actions)
    }

    @Test fun finalNativeGuardRejectsRevokedGlobalPolicyWithoutLegacySession() = runTest {
        val fixture = RemoteScreenFixture()
        var allowed = true
        fixture.backend.onDispatch = { allowed = false }
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", screenFailureCode {
            fixture.call(ScreenPermission.CONTROL, controlInput, revalidate = {
                if (!allowed) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
            })
        })
        assertEquals(0, fixture.backend.actions)
    }

    @Test fun controlAlreadyDispatchedNeverReportsDenialWhenResultAuthorizationChanges() = runTest {
        val fixture = RemoteScreenFixture()
        var allowed = true
        fixture.backend.onResult = { allowed = false }
        assertEquals("SCREEN_ACTION_OUTCOME_UNKNOWN", screenFailureCode {
            fixture.call(ScreenPermission.CONTROL, controlInput, revalidate = {
                if (!allowed) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
            })
        })
        assertEquals(1, fixture.backend.actions)
    }

    @Test fun emergencyStopAndConnectionLossCancelOwnerAndAllPendingControlRequests() = runTest {
        for (connectionLoss in listOf(false, true)) {
            val fixture = RemoteScreenFixture(testScheduler.timeSource)
            fixture.backend.actionBlock = { awaitCancellation() }
            fixture.grant("first", ScreenPermission.CONTROL, controlInput)
            fixture.grant("second", ScreenPermission.CONTROL, controlInput)
            val first = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "first") } }
            runCurrent()
            val second = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "second") } }
            runCurrent()
            if (connectionLoss) fixture.runtime.connectionChanged(false) else fixture.runtime.revoke()
            val expected = if (connectionLoss) "SCREEN_CONNECTION_TIMED_OUT" else "SCREEN_CONTROL_REVOKED"
            assertEquals(expected, first.await()); assertEquals(expected, second.await())
            assertEquals(0, fixture.backend.actions)
        }
    }

    @Test fun finishedQueuedControlAndExpiredControlNeverExecute() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        val blocked = CompletableDeferred<Unit>()
        fixture.backend.actionBlock = { if (fixture.backend.actions == 0) blocked.await() }
        fixture.grant("first", ScreenPermission.CONTROL, controlInput)
        fixture.grant("second", ScreenPermission.CONTROL, controlInput)
        fixture.grant("expired", ScreenPermission.CONTROL, controlInput, expiresAt = 1_100)
        val first = async { fixture.invoke(ScreenPermission.CONTROL, controlInput, "first") }
        runCurrent()
        val second = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "second") } }
        runCurrent()
        val expired = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput, "expired") } }
        runCurrent()
        fixture.runtime.finishRequest("second", fixture.runtime.binding()!!)
        assertEquals("SCREEN_CONTROL_CANCELLED", second.await())
        advanceTimeBy(100); fixture.now += 100; runCurrent()
        assertEquals("SCREEN_REQUEST_EXPIRED", expired.await())
        blocked.complete(Unit); first.await()
        assertEquals(1, fixture.backend.actions)
    }

    @Test fun explicitHeartbeatRenewsOnlyExistingLeaseAndDoesNotRunAutomatically() = runTest {
        val fixture = RemoteScreenFixture(testScheduler.timeSource)
        fixture.backend.actionBlock = { awaitCancellation() }
        fixture.grant("request", ScreenPermission.CONTROL, controlInput, expiresAt = 601_000)
        val request = async { screenFailureCode { fixture.invoke(ScreenPermission.CONTROL, controlInput) } }
        runCurrent()
        advanceTimeBy(29_000); fixture.now += 29_000; runCurrent()
        assertEquals(30_000L, fixture.runtime.heartbeatControl("request", fixture.runtime.binding()!!))
        advanceTimeBy(2_000); fixture.now += 2_000; runCurrent()
        assertFalse(request.isCompleted)
        fixture.runtime.finishRequest("request", fixture.runtime.binding()!!)
        assertEquals("SCREEN_CONTROL_CANCELLED", request.await())
        assertEquals("SCREEN_CONTROL_LEASE_INACTIVE", screenFailureCode { fixture.runtime.heartbeatControl("request", fixture.runtime.binding()!!) })
    }

    @Test fun revocationDuringPolicyAdmissionCannotPublishALateAllowedRequest() = runTest {
        val fixture = RemoteScreenFixture()
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REVOKED", screenFailureCode {
            fixture.grant("request", ScreenPermission.READ) { fixture.runtime.revoke() }
        })
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.READ) })
        assertEquals(0, fixture.backend.reads)
    }

    @Test fun cancellingBlockedCaptureNeverProducesASecondCapture() = runTest {
        val fixture = RemoteScreenFixture()
        val entered = CompletableDeferred<Unit>()
        fixture.source.onCaptureSuspend = { entered.complete(Unit); awaitCancellation() }
        fixture.grant("request", ScreenPermission.CAPTURE)
        val request = launch { fixture.invoke(ScreenPermission.CAPTURE) }
        entered.await()
        fixture.runtime.cancelRequest("request", fixture.runtime.binding()!!)
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(1, fixture.source.captures)
    }

    @Test fun 控制动作完成后取消仍向上传递而且不重复执行() = runTest {
        val fixture = RemoteScreenFixture()
        val cancelled = CancellationException("cancelled")
        val failure = runCatching {
            fixture.call(ScreenPermission.CONTROL, controlInput, revalidate = {
                if (fixture.backend.actions > 0) throw cancelled
            })
        }.exceptionOrNull()
        // 跨协程恢复堆栈时允许复制异常，取消原因仍须可追溯到策略回调。
        assertTrue(failure is CancellationException)
        assertTrue(generateSequence(failure) { it.cause }.any { it === cancelled })
        assertEquals(1, fixture.backend.actions)
    }

    @Test fun 截图交付前最后一次复核被拒绝会及时释放像素配额() = runTest {
        val fixture = RemoteScreenFixture()
        var checkedFrame = false
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", screenFailureCode {
            fixture.call(ScreenPermission.CAPTURE, revalidate = {
                if (checkedFrame) throw ScreenAuthorizationException("LOCAL_AUTHORIZATION_CHANGED")
                if (fixture.source.captures > 0) checkedFrame = true
            })
        })
        repeat(ScreenImageStore.MAX_IMAGES) {
            assertNotNull(JsonFields.string(fixture.call(ScreenPermission.CAPTURE), "imageId"))
        }
        assertEquals("SCREEN_IMAGE_LIMIT_REACHED", screenFailureCode { fixture.call(ScreenPermission.CAPTURE) })
    }

    @Test fun 登记期间策略取消会释放请求号且不遗留授权() = runTest {
        val fixture = RemoteScreenFixture()
        val cancelled = CancellationException("cancelled")
        var checks = 0
        val failure = runCatching {
            fixture.grant("request", ScreenPermission.READ) {
                if (++checks == 2) throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertEquals("SCREEN_REQUEST_AUTHORIZATION_REQUIRED", screenFailureCode { fixture.invoke(ScreenPermission.READ) })
        assertEquals("revision", JsonFields.string(fixture.call(ScreenPermission.READ, id = "request"), "revision"))
    }
}
