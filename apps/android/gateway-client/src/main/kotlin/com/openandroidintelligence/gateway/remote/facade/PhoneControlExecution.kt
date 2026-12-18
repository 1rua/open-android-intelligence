package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.ScreenEffectConfirmation
import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.rpc.rethrowRemoteFatalOrCancellation
import java.util.logging.Logger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus.ContentDelivery
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus.RequestWork
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus.Task

private fun ControlOperation.isSmsSend(): Boolean = this is ControlOperation.PluginInvoke &&
    pluginId == "org.openandroidintelligence.sms" && capabilityId == "org.openandroidintelligence.sms.send@1.0.0"
private val ledgerLogger = Logger.getLogger("PhoneControlBus")

internal suspend fun PhoneControlBus.runWork(task: Task, request: ParsedControlRequest, work: RequestWork) {
    runCatching {
        task.queue.withLock {
            runCatching { execute(task, request, work) }.onFailure { failure ->
                work.pendingFailure = failure
                try { settleWorkFailure(task, request, work, failure) }
                finally { failure.rethrowRemoteFatalOrCancellation() }
            }
        }
    }.onFailure { failure ->
        failure.rethrowRemoteFatalOrCancellation()
        settleWorkFailure(task, request, work, work.pendingFailure ?: failure)
    }
}

private fun PhoneControlBus.settleWorkFailure(task: Task, request: ParsedControlRequest, work: RequestWork, failure: Throwable): Boolean {
    if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
    // 单次持久化异常只重试原裁决，不会再次执行请求。
    repeat(2) {
        runCatching { settleFailure(task, request, work, failure) }
            .onSuccess { return true }
            .onFailure(Throwable::rethrowRemoteFatalOrCancellation)
    }
    ledgerLogger.warning("CONTROL_REQUEST_SETTLEMENT_FAILED")
    return false
}

private suspend fun PhoneControlBus.execute(task: Task, request: ParsedControlRequest, work: RequestWork) {
    val access = work.access
    synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        work.requirePresentationCurrent()
        val old = find(access, task.scope.taskSessionId, request.requestId)
        if (old.state.terminal) return
        task.activeRequestId = request.requestId
        event(task, "turn/start", mapOf("turn" to ++task.turn, "request_id" to request.requestId))
    }
    val result = executor.execute(executionContext(task, request, work), request.operation)
    synchronized(lock) { acceptResult(access, task, request, work, result) }
}

private fun PhoneControlBus.executionContext(task: Task, request: ParsedControlRequest, work: RequestWork): PhoneExecutionContext {
    val access = work.access
    val requestScope = ControlRequestScope(task.scope, request.requestId)
    val screenEffectConfirmation = work.screenEffectConfirmation ?: ScreenEffectConfirmation()
    return PhoneExecutionContext(requestScope, access, request.parameterDigest,
        beforeDispatch = { beforeDispatch(access, task, request, work, screenEffectConfirmation) },
        awaitingConfirmation = { waiting -> synchronized(lock) {
            requireOutput(access, deliveryEpoch)
            work.requirePresentationCurrent()
            update(access, task.scope.taskSessionId, request.requestId) { old ->
                old.copy(state = if (waiting) ControlRequestState.AWAITING_CONFIRMATION else ControlRequestState.ACCEPTED)
            }
            publishApproval(task, request.requestId, waiting)
        } },
        consumeSmsSendEffect = { consumeSmsSendEffect(access, task, request, work) },
        confirmScreenEffect = { recordScreenEffect(access, task, request) },
        screenEffectConfirmation = screenEffectConfirmation,
        requirePresentationCurrent = work::requirePresentationCurrent)
}

private fun PhoneControlBus.beforeDispatch(
    access: ControlAccessBinding, task: Task, request: ParsedControlRequest, work: RequestWork,
    screenEffectConfirmation: ScreenEffectConfirmation,
) {
    synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        work.requirePresentationCurrent()
        if (task.frozen) fail("CONTROL_TASK_CANCELLED")
        ledger.transaction { rows ->
            val old = rows.getValue("${access.principal.storageKey}:${request.requestId}")
            if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
            if (old.screenEffectConfirmed || screenEffectConfirmation.isConfirmed) fail("SCREEN_EFFECT_ALREADY_CONFIRMED")
            rows[old.key] = old.copy(state = ControlRequestState.RUNNING, executionFence = true)
        }
        changed()
    }
}

private fun PhoneControlBus.consumeSmsSendEffect(
    access: ControlAccessBinding, task: Task, request: ParsedControlRequest, work: RequestWork,
) {
    synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        work.requirePresentationCurrent()
        if (task.frozen) fail("CONTROL_TASK_CANCELLED")
        if (!request.operation.isSmsSend()) fail("SMS_EXECUTION_SCOPE_REQUIRED")
        ledger.transaction { rows ->
            val old = rows.getValue("${access.principal.storageKey}:${request.requestId}")
            if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
            // 栅栏本身就是持久消费事实；第二次回调不能把 RUNNING 再解释成新许可。
            if (old.executionFence) fail("SMS_EFFECT_ALREADY_CONSUMED")
            rows[old.key] = old.copy(state = ControlRequestState.RUNNING, executionFence = true)
        }
        changed()
    }
}

/** 在总线锁内复核请求和权限，再发布结果。 */
private fun PhoneControlBus.acceptResult(
    access: ControlAccessBinding, task: Task, request: ParsedControlRequest, work: RequestWork, result: PhoneControlResult,
) {
    val old = find(access, task.scope.taskSessionId, request.requestId)
    if (old.state.terminal) {
        result.artifacts.forEach { it.bytes.fill(0) }
        return
    }
    requireOutput(access, deliveryEpoch)
    work.requirePresentationCurrent()
    if (!old.executionFence) fail("CONTROL_EXECUTION_FENCE_REQUIRED")
    if (result.completion == PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN) {
        val operation = request.operation as? ControlOperation.PluginInvoke
        if (operation?.pluginId != "org.openandroidintelligence.sms" ||
            operation.capabilityId.substringBefore('@') != "org.openandroidintelligence.sms.send") {
            fail("SMS_EXECUTION_SCOPE_REQUIRED")
        }
        // 仅保留已消费的执行事实，不发布正文、产物或成功终态，也不返还发送许可。
        update(access, task.scope.taskSessionId, request.requestId) { it.copy(
            state = ControlRequestState.OUTCOME_UNKNOWN, execution = ControlExecutionStatus.UNKNOWN,
            errorCode = "SMS_SEND_OUTCOME_UNKNOWN") }
        finish(access, task, request.requestId)
        return
    }
    val delivery = contentDelivery(request.operation, result)
    try {
        delivery?.verify?.invoke(access)
    } catch (failure: ControlRequestException) {
        result.artifacts.forEach { it.bytes.fill(0) }
        if (delivery?.unavailable == null) throw failure
        requireOutput(access, deliveryEpoch)
        // 首次交付失权也只保留降级路径，后续每次读取仍须复核元数据许可。
        delivery.verify = null
        task.contentChecks[request.requestId] = delivery
        update(access, task.scope.taskSessionId, request.requestId) {
            it.copy(state = ControlRequestState.COMPLETED, execution = ControlExecutionStatus.SUCCEEDED)
        }
        finish(access, task, request.requestId)
        return
    }
    publishResult(access, task, request, result, delivery)
}

private fun PhoneControlBus.publishResult(
    access: ControlAccessBinding, task: Task, request: ParsedControlRequest, result: PhoneControlResult, delivery: ContentDelivery?,
) {
    val seenArtifactIds = mutableSetOf<String>()
    // 整批通过校验后才写入，冲突时保留原产物及其请求归属。
    result.artifacts.forEach { artifact ->
        if (!Regex("[A-Za-z0-9_-]+").matches(artifact.id) || artifact.id.startsWith(RESULT_ARTIFACT_PREFIX)) {
            fail("CONTROL_ARTIFACT_INVALID")
        }
        if (!seenArtifactIds.add(artifact.id) || artifact.id in task.publishedArtifactIds) {
            fail("CONTROL_ARTIFACT_CONFLICT")
        }
    }
    task.publishedArtifactIds.addAll(seenArtifactIds)
    if (delivery != null) task.contentChecks[request.requestId] = delivery
    val artifacts = result.artifacts.map { artifact ->
        task.artifacts[artifact.id] = request.requestId to artifact.copy(bytes = artifact.bytes.copyOf())
        mapOf("artifactId" to artifact.id, "path" to "artifacts/${artifact.id}", "mimeType" to artifact.mimeType,
            "bytes" to artifact.bytes.size, "version" to artifact.version)
    }
    update(access, task.scope.taskSessionId, request.requestId) { it.copy(state = ControlRequestState.COMPLETED, execution = ControlExecutionStatus.SUCCEEDED) }
    task.results[request.requestId] = Json.of(mapOf("result" to controlJson(result.result), "artifacts" to artifacts) +
        (result.ui?.let { mapOf("ui" to controlJson(it)) } ?: emptyMap()))
    finish(access, task, request.requestId)
}

private fun notStartedCode(operation: ControlOperation, failure: Throwable): String? = when (operation) {
    is ControlOperation.Screen -> (failure as? ScreenEffectNotStartedException)?.code
    is ControlOperation.PluginInvoke -> when {
        failure is PluginBackgroundPermissionDeniedBeforeStart -> "BACKGROUND_PERMISSION_REQUIRED"
        failure is SmsSendDeniedBeforeSystemEffect && operation.isSmsSend() -> failure.code
        else -> null
    }
    else -> null
}

private fun PhoneControlBus.settleFailure(task: Task, request: ParsedControlRequest, work: RequestWork, failure: Throwable) = synchronized(lock) {
    val access = work.access
    // 连接先撤销展示后再清理。此间延迟浮窗、执行或取消的异常交由断线结算。
    if (runCatching { access.requirePresentationCurrent() }.isFailure) return@synchronized
    val old = find(access, task.scope.taskSessionId, request.requestId)
    if (old.state.terminal) return@synchronized
    val notStartedCode = notStartedCode(request.operation, failure)
    val code = notStartedCode ?: executionErrorCode(failure)
    update(access, task.scope.taskSessionId, request.requestId) { saved ->
        val row = task.withScreenEffectConfirmation(saved)
        val interrupted = notStartedCode == null && (row.executionFence || failure is CancellationException)
        if (row.screenEffectConfirmed || interrupted) row.settleInterrupted(code)
        else row.copy(state = ControlRequestState.DENIED, execution = ControlExecutionStatus.NOT_STARTED, errorCode = code)
    }
    if (old.state == ControlRequestState.AWAITING_CONFIRMATION && code == "LOCAL_USER_REJECTED") {
        publishApproval(task, request.requestId, waiting = false)
    }
    finish(access, task, request.requestId)
}

private fun executionErrorCode(failure: Throwable) =
    (failure as? ControlRequestException)?.code ?: "CONTROL_EXECUTION_FAILED"

internal fun PhoneControlBus.completeWork(task: Task, request: ParsedControlRequest, work: RequestWork, cause: Throwable?) {
    work.retirePresentation()
    try {
        synchronized(lock) {
            val id = request.requestId
            if (task.requests[id] !== work) return
            // 排队或启动前取消时，执行体可能未进入。完成回调仍负责结算和清理。
            val failure = work.pendingFailure ?: cause
            if (failure is VirtualMachineError || failure is ThreadDeath) return
            val settled = failure == null || settleWorkFailure(task, request, work, failure)
            // 仅在已结算时清掉归属。断线时仍保留用于补齐历史的动作事实。
            if (settled && runCatching { requireCurrentAccess(work.access) }.isSuccess) task.requests.remove(id)
        }
    } finally {
        work.supervisor.complete()
    }
}

private fun PhoneControlBus.recordScreenEffect(access: ControlAccessBinding, task: Task, request: ParsedControlRequest) = synchronized(lock) {
    if (request.operation !is ControlOperation.Screen) fail("SCREEN_EXECUTION_SCOPE_REQUIRED")
    val id = request.requestId
    ledger.transaction { rows ->
        val old = rows["${access.principal.storageKey}:$id"] ?: fail("CONTROL_REQUEST_NOT_FOUND")
        if (old.taskSessionId != task.scope.taskSessionId) fail("CONTROL_REQUEST_NOT_FOUND")
        if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
        if (!task.scope.permits(access, processEpoch) || task.requests[id]?.access != access || task.activeRequestId != id) {
            fail("SCREEN_EXECUTION_SCOPE_REQUIRED")
        }
        if (!old.executionFence || old.state != ControlRequestState.RUNNING) fail("CONTROL_EXECUTION_FENCE_REQUIRED")
        // 此处只持久化已发生的事实。若断线先落账，由断线清理读取租约信号。
        rows[old.key] = old.copy(screenEffectConfirmed = true)
    }
}

private fun PhoneControlBus.publishApproval(task: Task, requestId: String, waiting: Boolean) {
    event(task, if (waiting) "approval/asked" else "approval/decided", mapOf(
        "id" to "local-$requestId", "request_id" to requestId, "localOnly" to true,
    ))
}
