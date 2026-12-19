package com.openandroidintelligence.screen

import android.app.KeyguardManager
import android.content.Context
import android.graphics.*
import android.os.Build
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.os.SystemClock

/** Android 原生屏幕执行器，本机快照、SoM 与动作都共用同一真实 backend。 */
class NativePhoneScreen internal constructor(
    private val context: Context,
    private val backend: ScreenBackend,
    private val frameSource: SomFrameSource,
    private val nextLayoutFrame: suspend () -> Unit = { kotlinx.coroutines.android.awaitFrame(); Unit },
    private val readDisplaySom: ((ScreenReadQuery, LocalUiCaptureProtection) -> ScreenSnapshot)? = null,
) {
    constructor(context: Context, backend: ScreenBackend = AndroidScreenBackend(context)) :
        this(context, backend, AndroidSomFrameSource(context))
    private data class SnapshotReference(val owner: String, val id: String, val revision: String, val foregroundRevision: String?, val packageName: String?)
    private val latest = java.util.concurrent.atomic.AtomicReference<SnapshotReference?>()
    private val somQuery = ScreenReadQuery(maxNodes = ScreenTreeReader.MAX_NODES, maxDepth = ScreenTreeReader.MAX_DEPTH)
    @Volatile private var stopped = false
    internal fun snapshotPackage(owner: String, id: String): String {
        val saved = reference(owner, id)
        return saved.packageName ?: throw ControlRequestException("SCREEN_WINDOW_UNAVAILABLE")
    }

    private fun reference(owner: String, id: String): SnapshotReference {
        latest.get()?.takeIf { it.owner == owner && it.id == id }?.let { return it }
        ScreenRejection.REFERENCE.trace()
        throw ControlRequestException("SNAPSHOT_STALE")
    }

    fun availability(): String? = when {
        stopped -> "REMOTE_EMERGENCY_STOPPED"
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false -> "SCREEN_DEVICE_LOCKED"
        else -> backend.availability()
    }
    private fun guard(revalidate: () -> Unit) { availability()?.let { throw ControlRequestException(it) }; revalidate() }
    suspend fun execute(context: ScreenRequest, operation: ScreenCommand, revalidate: () -> Unit,
        effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): ScreenResponse {
        guard(revalidate)
        return try {
            when (operation) {
                is ScreenCommand.DumpTree -> readTree(context, operation.query, revalidate)
                is ScreenCommand.CaptureSom -> captureSom(context, operation.annotate, revalidate)
                is ScreenCommand.Screen -> control(context, operation, revalidate, effectAuthority, mayRead)
            }
        } catch (failure: ScreenEffectNotStartedException) {
            throw ScreenEffectNotStartedException(wireCode(failure.code)).apply { initCause(failure) }
        } catch (failure: ScreenOperationException) {
            throw ControlRequestException(wireCode(failure.code)).apply { initCause(failure) }
        }
    }

    private fun wireCode(code: String) = if (code == "SCREEN_STALE_REFERENCE") "SNAPSHOT_STALE" else code

    private suspend fun readTree(context: ScreenRequest, query: ScreenReadQuery, revalidate: () -> Unit): ScreenResponse {
        val snapshot = withContext(Dispatchers.Main.immediate) { backend.read(query) }
        guard(revalidate)
        return ScreenResponse(snapshotMap(context.owner, snapshot))
    }

    private suspend fun control(context: ScreenRequest, operation: ScreenCommand.Screen, revalidate: () -> Unit,
        effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): ScreenResponse {
        val saved = reference(context.owner, operation.snapshotId)
        var started = false
        return ScreenHostRegistry.controlLeases.withLease(
            requestId = "remote:${context.requestId}",
            expiresAtEpochMs = System.currentTimeMillis() + 5 * 60_000,
            revalidate = { guard(revalidate) },
            recordDispatch = {
                if (!started) {
                    if (!latest.compareAndSet(saved, null)) {
                        ScreenRejection.FINAL_REFERENCE.trace()
                        throw ControlRequestException("SNAPSHOT_STALE")
                    }
                    context.beforeDispatch()
                    started = true
                }
            },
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

    private suspend fun observeControlResult(context: ScreenRequest, performed: Boolean,
        revalidate: () -> Unit, mayRead: () -> Boolean): ScreenResponse {
        val settled = ScreenQuietWait(ScreenAccessibilityConnection.layoutEvents).await()
        if (!performed) guard(revalidate)
        val readAllowed = mayRead()
        val snapshot = if (readAllowed) readControlObservation(mayRead) else null
        if (!performed) guard(revalidate)
        val canDeliver = readAllowed && mayRead()
        val observed = availableObservation(snapshot, canDeliver)
        val data = observed?.let { snapshotMap(context.owner, it) }
            ?: mapOf("snapshotId" to null, "foregroundPackage" to null, "nodes" to emptyList<Any>())
        val error = when {
            !canDeliver -> "SCREEN_READ_PERMISSION_REQUIRED"
            observed == null -> "SCREEN_STATE_UNAVAILABLE"
            else -> null
        }
        val ui = data + mapOf("settled" to settled.settled, "reason" to settled.reason,
            "packageName" to observed?.foregroundPackage, "observationError" to error)
        return ScreenResponse(mapOf("performed" to performed), ui = ui)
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
        protection: LocalUiCaptureProtection?): SomObservation = withContext(Dispatchers.Main.immediate) {
        val android = backend as? AndroidScreenBackend
        if (!captureDisplay) return@withContext android?.readForSom() ?: SomObservation(backend.read(somQuery))
        if (localUi == null || protection?.ready != true)
            throw ControlRequestException("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED")
        val observation = android?.readForSom(protection) ?: readDisplaySom?.invoke(somQuery, protection)?.let { SomObservation(it) }
            ?: throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
        if (PhoneLocalControlUiRegistry.current !== localUi || localUi.captureProtection() != protection)
            throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
        observation
    }

    private fun requireFreshFrame(frame: SomFrame, requestedAt: Long, protection: LocalUiCaptureProtection?) {
        if (frame.capturedAtUptimeMs < requestedAt || frame.capturedAtUptimeMs > SystemClock.uptimeMillis())
            throw ControlRequestException("SCREEN_CAPTURE_STALE_FRAME")
        if (!frame.overlayExcluded && (protection?.ready != true || frame.capturedAtUptimeMs < protection.changedAtUptimeMs))
            throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
    }

    private suspend fun captureSom(request: ScreenRequest, annotate: Boolean, revalidate: () -> Unit): ScreenResponse {
        val captureDisplay = Build.VERSION.SDK_INT < 34
        val localUi = PhoneLocalControlUiRegistry.current
        val protection = withContext(Dispatchers.Main.immediate) {
            if (captureDisplay) localUi?.awaitCaptureProtection(request.requestId)
            else localUi?.captureProtection()
        }
        currentCoroutineContext().ensureActive(); guard(revalidate)
        val baseline = readSomSnapshot(captureDisplay, localUi, protection)
        val snapshot = baseline.snapshot
        if (captureDisplay && protection?.display != snapshot.display)
            throw ControlRequestException("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED")
        suspend fun finalGuard() {
            currentCoroutineContext().ensureActive()
            guard(revalidate)
            val current = readSomSnapshot(captureDisplay, localUi, protection)
            if (!baseline.sameFrame(current)) {
                ScreenRejection.FRAME_CHANGE.trace()
                throw ControlRequestException("SNAPSHOT_STALE")
            }
        }
        guard(revalidate)
        val requestedAt = SystemClock.uptimeMillis()
        val frame = frameSource.capture(snapshot)
        return frame.use {
            finalGuard()
            requireFreshFrame(frame, requestedAt, protection)
            publishFrame(request, baseline, frame, protection, annotate, ::finalGuard, revalidate)
        }
    }

    private suspend fun publishFrame(
        request: ScreenRequest, baseline: SomObservation, frame: SomFrame, protection: LocalUiCaptureProtection?,
        annotate: Boolean, finalGuard: suspend () -> Unit, revalidate: () -> Unit,
    ): ScreenResponse {
        val pendingEncoding = java.util.concurrent.atomic.AtomicReference<SomRenderedImage?>()
        var published = false
        return try {
            val rendered = withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()
                SomImageRenderer.render(context, baseline, frame, if (frame.overlayExcluded) emptyList() else requireNotNull(protection).maskedRegions, annotate)
                    .also { pendingEncoding.set(it) }
            }
            val snapshot = baseline.exportable()
            val exported = ScreenTreeReader().select(snapshot, somQuery)
            finalGuard()
            val result = ScreenResponse(snapshotMap(request.owner, exported) + mapOf(
                "annotated" to annotate, "mapping" to rendered.mapping, "semanticNodeCount" to snapshot.nodes.size,
                "markedNodeCount" to rendered.mapping.size,
                "coverage" to if (rendered.mapping.isEmpty()) "no_nodes" else "partial",
                "imageOffsetX" to frame.capturedBounds.left, "imageOffsetY" to frame.capturedBounds.top),
                rendered.bytes)
            currentCoroutineContext().ensureActive()
            guard(revalidate)
            published = true
            result
        } finally { pendingEncoding.getAndSet(null)?.let { if (!published) it.bytes.fill(0) } }
    }

    private fun snapshotMap(owner: String, screen: ScreenSnapshot): Map<String, Any?> {
        val id = UUID.randomUUID().toString()
        latest.set(SnapshotReference(owner, id, screen.revision, screen.foregroundRevision, screen.foregroundPackage))
        return screen.toMap() + ("snapshotId" to id)
    }
    fun stop() { stopped = true; latest.set(null); ScreenHostRegistry.controlLeases.revokeAll() }
}
