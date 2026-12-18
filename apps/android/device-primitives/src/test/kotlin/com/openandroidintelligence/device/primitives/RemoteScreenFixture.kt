package com.openandroidintelligence.device.primitives

import android.content.Intent
import com.openandroidintelligence.capability.*
import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.LocalGrantContext
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.*

internal const val controlInput = """{"action":"global","globalAction":"back","expectedRevision":"revision"}"""

internal suspend fun screenFailureCode(action: suspend () -> Unit): String? = try {
    action(); null
} catch (failure: ScreenAuthorizationException) { failure.code }
catch (failure: ScreenOperationException) { failure.code }

internal class RemoteScreenFixture(timeSource: TimeSource = TimeSource.Monotonic) {
    var now = 1_000L
    var revision = 1L
    var released = 0
    var captureError: String? = null
    val backend = ScreenTestBackend()
    val source = ScreenTestCapture()
    val runtime = RemoteScreenRuntime(backend, source, stopProjection = { released++; source.release() },
        captureReadiness = { captureError }, clock = { now },
        controlLeases = ScreenControlLeaseManager({ now }, timeSource))
    init {
        runtime.connect("account", "pairing", 1) { revision }
        runtime.connectionChanged(true)
        released = 0
        source.active = true
    }
    fun provider(permission: ScreenPermission) = runtime.providers.single {
        it.primitiveId == "kernel.screen.${permission.name.lowercase()}"
    }
    fun grant(id: String, permission: ScreenPermission, json: String = "{}", expiresAt: Long = now + 60_000,
        binding: ScreenAuthorizationBinding = runtime.binding()!!,
        revalidate: () -> Unit = {}) = runtime.installRequestAuthorization(id, setOf(permission), expiresAt,
            Json.sha256(Json.parse(json)), binding, revalidate)
    suspend fun invoke(permission: ScreenPermission, json: String = "{}", id: String = "request",
        accountId: String = "account", pairingId: String = "pairing"): JsonValue.JObject = supervisorScope {
        async {
            JsonFields.obj(Json.parse(provider(permission).invoke(
                LocalGrantContext("verified.plugin", accountId, pairingId, id), json.encodeToByteArray()).decodeToString()))!!
        }.await()
    }
    suspend fun call(permission: ScreenPermission, json: String = "{}", id: String = UUID.randomUUID().toString(),
        accountId: String = "account", pairingId: String = "pairing", revalidate: () -> Unit = {}): JsonValue.JObject {
        val binding = runtime.binding()!!
        grant(id, permission, json, binding = binding, revalidate = revalidate)
        return try { invoke(permission, json, id, accountId, pairingId) }
        finally { runtime.finishRequest(id, binding) }
    }
}

internal class ScreenTestBackend : ScreenBackend {
    var reads = 0; var actions = 0; var query: ScreenReadQuery? = null
    var onRead: () -> Unit = {}; var onDispatch: () -> Unit = {}; var onResult: () -> Unit = {}
    var actionBlock: suspend () -> Unit = {}
    var denial: String? = null
    var sawLease = false
    override fun availability(): String? = denial
    override fun read(query: ScreenReadQuery): ScreenSnapshot {
        reads++; this.query = query; onRead()
        return ScreenSnapshot("revision", "hash", null, ScreenDisplay(100, 200, 0), "com.example.app", 1,
            listOf(ScreenWindow(1, 1, 1, true, true, ScreenBounds(0, 0, 100, 200))), emptyList(), false)
    }
    override suspend fun execute(
        expectedRevision: String, action: ScreenAction, observeAfterAction: Boolean, beforeDispatch: () -> Unit,
    ): ScreenActionResult {
        sawLease = currentCoroutineContext()[ScreenControlLease] != null
        actionBlock()
        onDispatch(); beforeDispatch()
        val lease = currentCoroutineContext()[ScreenControlLease]
        if (lease == null) actions++ else lease.dispatchSystemEffect { actions++; true }
        val result = ScreenActionResult(true, if (observeAfterAction) read(ScreenReadQuery()) else null)
        onResult()
        return result
    }
}

internal class ScreenTestCapture : ScreenCaptureSource {
    var active = true; var captures = 0
    var onCapture: () -> Unit = {}
    var onCaptureSuspend: (suspend () -> Unit)? = null
    override val isAvailable get() = active
    override fun createAuthorizationIntent(): Intent? = null
    override fun onAuthorizationResult(resultCode: Int, resultData: Intent?): Boolean = false
    override suspend fun capture(): ScreenCapture {
        captures++; onCapture(); onCaptureSuspend?.invoke()
        return ScreenCapture.copyOf(ByteArray(30_000) { 42 }, 100, 200)
    }
    override fun release() { active = false }
}
