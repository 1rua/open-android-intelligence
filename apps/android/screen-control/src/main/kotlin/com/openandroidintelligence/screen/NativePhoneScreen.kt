package com.openandroidintelligence.screen

import android.app.KeyguardManager
import android.content.Context
import android.graphics.*
import android.os.Build
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.os.SystemClock

/** Android 原生屏幕执行器，任务快照、SoM 与动作都共用同一真实 backend。 */
class NativePhoneScreen internal constructor(
    private val context: Context,
    private val backend: ScreenBackend,
    private val frameSource: SomFrameSource,
    private val nextLayoutFrame: suspend () -> Unit = { kotlinx.coroutines.android.awaitFrame(); Unit },
    private val readDisplaySom: ((ScreenReadQuery, LocalUiCaptureProtection) -> ScreenSnapshot)? =
        (backend as? AndroidScreenBackend)?.let { it::readForDisplaySom },
) : NativePhoneScreenPort {
    constructor(context: Context, backend: ScreenBackend = AndroidScreenBackend(context)) :
        this(context, backend, AndroidSomFrameSource(context))
    private data class SnapshotReference(val task: ControlTaskScope, val revision: String, val foregroundRevision: String?)
    private val snapshots = ConcurrentHashMap<String, SnapshotReference>()
    @Volatile private var stopped = false
    override fun availability(): String? = when {
        stopped -> "REMOTE_EMERGENCY_STOPPED"
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false -> "SCREEN_DEVICE_LOCKED"
        else -> backend.availability()
    }
    private fun guard(revalidate: () -> Unit) { availability()?.let { throw ControlRequestException(it) }; revalidate() }
    override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation, revalidate: () -> Unit,
        effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult {
        guard(revalidate)
        return try {
            when (operation) {
                is ControlOperation.DumpTree -> readTree(context, operation.query, revalidate)
                ControlOperation.CaptureSom -> captureSom(context, revalidate)
                is ControlOperation.Screen -> control(context, operation, revalidate, effectAuthority, mayRead)
                else -> throw ControlRequestException("CONTROL_OPERATION_UNSUPPORTED")
            }
        } catch (failure: ScreenEffectNotStartedException) {
            throw ScreenEffectNotStartedException(wireCode(failure.code)).apply { initCause(failure) }
        } catch (failure: ScreenOperationException) {
            throw ControlRequestException(wireCode(failure.code)).apply { initCause(failure) }
        }
    }

    private fun wireCode(code: String) = if (code == "SCREEN_STALE_REFERENCE") "SNAPSHOT_STALE" else code

    private suspend fun readTree(context: PhoneExecutionContext, query: ScreenReadQuery, revalidate: () -> Unit): PhoneControlResult {
        context.beforeDispatch()
        val snapshot = withContext(Dispatchers.Main.immediate) { backend.read(query) }
        guard(revalidate)
        return PhoneControlResult(objectValue(snapshotMap(context.scope.task, snapshot)))
    }

    private suspend fun control(context: PhoneExecutionContext, operation: ControlOperation.Screen, revalidate: () -> Unit,
        effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult {
        val saved = snapshots[operation.snapshotId]?.takeIf { it.task == context.scope.task }
            ?: throw ControlRequestException("SNAPSHOT_STALE")
        return ScreenHostRegistry.controlLeases.withLease(
            requestId = "remote:${context.scope.key.storageKey}",
            expiresAtEpochMs = System.currentTimeMillis() + 5 * 60_000,
            revalidate = { guard(revalidate) },
            recordDispatch = context.beforeDispatch,
            effectConfirmation = context.screenEffectConfirmation,
            effectAuthority = ScreenEffectAuthority { submit ->
                effectAuthority.submit {
                    availability()?.let { throw ControlRequestException(it) }
                    submit()
                }
            },
        ) { lease ->
            // 本机批准换成执行浮层，等待窗口布局后才可复核真实目标。
            awaitControlLayout()
            guard(revalidate)
            val result = if (backend is AndroidScreenBackend) {
                backend.executeWithRevision(saved.revision, saved.foregroundRevision, operation.action, observeAfterAction = false) { guard(revalidate) }
            } else backend.execute(saved.revision, operation.action, observeAfterAction = false) { guard(revalidate) }
            if (result.performed) {
                lease.confirmSystemEffect()
                context.confirmScreenEffect()
            }
            observeControlResult(context, result.performed, revalidate, mayRead)
        }
    }

    private suspend fun observeControlResult(context: PhoneExecutionContext, performed: Boolean,
        revalidate: () -> Unit, mayRead: () -> Boolean): PhoneControlResult {
        val settled = ScreenQuietWait(ScreenAccessibilityConnection.layoutEvents).await()
        if (!performed) guard(revalidate)
        val readAllowed = mayRead()
        val snapshot = if (readAllowed) readControlObservation(mayRead) else null
        if (!performed) guard(revalidate)
        val canDeliver = readAllowed && mayRead()
        val observed = availableObservation(snapshot, canDeliver)
        val data = observed?.let { snapshotMap(context.scope.task, it) }
            ?: mapOf("snapshotId" to null, "foregroundPackage" to null, "nodes" to emptyList<Any>())
        val error = when {
            !canDeliver -> "SCREEN_READ_PERMISSION_REQUIRED"
            observed == null -> "SCREEN_STATE_UNAVAILABLE"
            else -> null
        }
        val ui = data + mapOf("settled" to settled.settled, "reason" to settled.reason,
            "packageName" to observed?.foregroundPackage, "observationError" to error)
        return PhoneControlResult(objectValue(mapOf("performed" to performed)), ui = objectValue(ui))
    }

    private fun availableObservation(snapshot: ScreenSnapshot?, authorized: Boolean): ScreenSnapshot? =
        snapshot?.takeIf { authorized && availability() == null }

    private suspend fun readControlObservation(mayRead: () -> Boolean): ScreenSnapshot? = withContext(Dispatchers.Main.immediate) {
        currentCoroutineContext().ensureActive()
        if (availability() != null || !mayRead()) return@withContext null
        screenOr(null) { backend.read() }
    }

    private suspend fun awaitControlLayout() {
        val ui = PhoneLocalControlUiRegistry.current ?: return
        val pending = ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        if (ui.protectedBounds != pending) return
        withContext(Dispatchers.Main.immediate) {
            val ready = kotlinx.coroutines.withTimeoutOrNull(PhoneControlOverlay.CAPTURE_LAYOUT_TIMEOUT_MS) {
                while (ui.protectedBounds == pending) {
                    if (PhoneLocalControlUiRegistry.current !== ui) throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
                    nextLayoutFrame()
                }
                if (PhoneLocalControlUiRegistry.current !== ui || ui.protectedBounds == null) throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
                true
            }
            if (ready == null) throw ControlRequestException("SCREEN_LOCAL_UI_LAYOUT_TIMEOUT")
        }
    }

    private suspend fun readSomSnapshot(captureDisplay: Boolean, localUi: PhoneLocalControlUi?,
        protection: LocalUiCaptureProtection?): Pair<ScreenSnapshot, Long?> = withContext(Dispatchers.Main.immediate) {
        val query = ScreenReadQuery(maxNodes = 512, maxDepth = 32)
        val rawGeneration = (backend as? AndroidScreenBackend)?.captureGeneration()
        if (!captureDisplay) return@withContext backend.read(query) to rawGeneration
        if (localUi == null || protection?.ready != true)
            throw ControlRequestException("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED")
        val read = readDisplaySom ?: throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
        val snapshot = read(query, protection)
        if (PhoneLocalControlUiRegistry.current !== localUi || localUi.captureProtection() != protection)
            throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
        snapshot to rawGeneration
    }

    private fun requireFreshFrame(frame: SomFrame, requestedAt: Long, protection: LocalUiCaptureProtection?) {
        if (frame.capturedAtUptimeMs < requestedAt || frame.capturedAtUptimeMs > SystemClock.uptimeMillis())
            throw ControlRequestException("SCREEN_CAPTURE_STALE_FRAME")
        if (!frame.overlayExcluded && (protection?.ready != true || frame.capturedAtUptimeMs < protection.changedAtUptimeMs))
            throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
    }

    private suspend fun captureSom(request: PhoneExecutionContext, revalidate: () -> Unit): PhoneControlResult {
        val captureDisplay = Build.VERSION.SDK_INT < 34
        val localUi = PhoneLocalControlUiRegistry.current
        val protection = withContext(Dispatchers.Main.immediate) {
            if (captureDisplay) localUi?.awaitCaptureProtection(request.scope.key.storageKey)
            else localUi?.captureProtection()
        }
        currentCoroutineContext().ensureActive(); guard(revalidate)
        val baseline = readSomSnapshot(captureDisplay, localUi, protection)
        val snapshot = baseline.first
        if (snapshot.truncated) throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
        if (captureDisplay && protection?.display != snapshot.display)
            throw ControlRequestException("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED")
        suspend fun finalGuard() {
            currentCoroutineContext().ensureActive()
            guard(revalidate)
            val current = readSomSnapshot(captureDisplay, localUi, protection)
            if (current != baseline) throw ControlRequestException("SNAPSHOT_STALE")
        }
        request.beforeDispatch(); guard(revalidate)
        val requestedAt = SystemClock.uptimeMillis()
        val frame = frameSource.capture(snapshot)
        return frame.use {
            finalGuard()
            requireFreshFrame(frame, requestedAt, protection)
            publishFrame(request, snapshot, frame, protection, ::finalGuard, revalidate)
        }
    }

    private suspend fun publishFrame(
        request: PhoneExecutionContext, snapshot: ScreenSnapshot, frame: SomFrame, protection: LocalUiCaptureProtection?,
        finalGuard: suspend () -> Unit, revalidate: () -> Unit,
    ): PhoneControlResult {
        val pendingEncoding = java.util.concurrent.atomic.AtomicReference<SomRenderedImage?>()
        var published = false
        return try {
            val rendered = withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()
                SomImageRenderer.render(context, snapshot, frame, if (frame.overlayExcluded) emptyList() else requireNotNull(protection).maskedRegions)
                    .also { pendingEncoding.set(it) }
            }
            finalGuard()
            val artifactId = UUID.randomUUID().toString()
            val version = MessageDigest.getInstance("SHA-256").digest(rendered.bytes).joinToString("") { "%02x".format(it) }
            val result = PhoneControlResult(objectValue(snapshotMap(request.scope.task, snapshot) + mapOf(
                "mapping" to rendered.mapping, "semanticNodeCount" to snapshot.nodes.size,
                "markedNodeCount" to rendered.mapping.size,
                "coverage" to if (rendered.mapping.isEmpty()) "no_nodes" else "partial",
                "imageOffsetX" to frame.capturedBounds.left, "imageOffsetY" to frame.capturedBounds.top)),
                listOf(ControlArtifact(artifactId, "image/webp", version, rendered.bytes)))
            currentCoroutineContext().ensureActive()
            guard(revalidate)
            published = true
            result
        } finally { pendingEncoding.getAndSet(null)?.let { if (!published) it.bytes.fill(0) } }
    }

    private fun snapshotMap(task: ControlTaskScope, screen: ScreenSnapshot): Map<String, Any?> {
        val id = UUID.randomUUID().toString()
        snapshots[id] = SnapshotReference(task, screen.revision, screen.foregroundRevision)
        return screen.toMap() + ("snapshotId" to id)
    }
    override fun stop() { stopped = true; snapshots.clear(); ScreenHostRegistry.controlLeases.revokeAll() }
}

private fun objectValue(value: Map<String, Any?>): ControlValue.Object {
    fun convert(item: Any?): ControlValue = when (item) {
        null -> ControlValue.Null
        is String -> ControlValue.Text(item)
        is Boolean -> ControlValue.Boolean(item)
        is Number -> ControlValue.Number(item.toString())
        is Map<*, *> -> ControlValue.Object(item.entries.associate { it.key.toString() to convert(it.value) })
        is List<*> -> ControlValue.Array(item.map(::convert))
        else -> throw ControlRequestException("SCREEN_RESPONSE_INVALID")
    }
    return convert(value) as ControlValue.Object
}
