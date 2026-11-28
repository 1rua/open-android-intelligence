package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.ScreenEffectConfirmation
import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.rpc.closeRemoteConnectionResources
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Session V3 单条历史记录的 UTF-16 JSON 预算；回执正文不能占据整页预算。 */
private const val HISTORY_RECORD_BUDGET = 16_000
/** 回执溢出产物保留前缀；普通执行器产物不得占用以免发生静默覆盖。 */
private const val RESULT_ARTIFACT_PREFIX = "result-"

/** 当前进程唯一手机执行总线。Session 门面与 MCP 最终进入同一账本和内核执行器。 */
class PhoneControlBus(
    private val coroutineScope: CoroutineScope,
    private val ledger: ControlMetadataLedger,
    private val executor: PhoneControlExecutor,
    val strings: PhoneFacadeStrings,
    val processEpoch: String = UUID.randomUUID().toString(),
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    private class ContentDelivery(
        var verify: ((ControlAccessBinding) -> Unit)?,
        val unavailable: JsonValue?,
        val verifyUnavailable: ((ControlAccessBinding) -> Unit)? = null,
    )

    private class Task(val scope: ControlTaskScope, val createdAt: Long) {
        val queue = Mutex()
        var frozen = false
        var turn = 0
        var activeRequestId: String? = null
        val records = mutableListOf<JsonValue>()
        val results = mutableMapOf<String, JsonValue>()
        val jobs = mutableMapOf<String, Job>()
        val access = mutableMapOf<String, ControlAccessBinding>()
        val screenEffectConfirmations = mutableMapOf<String, ScreenEffectConfirmation>()
        val artifacts = mutableMapOf<String, Pair<String, ControlArtifact>>()
        // 正文撤权后也保留已分配的标识，避免旧回执的路径指向新请求。
        val publishedArtifactIds = mutableSetOf<String>()
        val contentChecks = mutableMapOf<String, ContentDelivery>()
        var revision = 0L
    }
    private val lock = Any()
    private val tasks = linkedMapOf<String, Task>()
    private var stopped = false
    private var deliveryEpoch = 0L
    private val version = MutableStateFlow(0L)
    val workspaceCreatedAt: Long = currentTimeMillis()
    val changes: StateFlow<Long> get() = version

    fun create(access: ControlAccessBinding, taskId: String = UUID.randomUUID().toString()): String = synchronized(lock) {
        executor.requireCurrentAccess(access)
        if (stopped) fail("LOCAL_EMERGENCY_STOP")
        require(taskId != "control-bus") { "CONTROL_TASK_INVALID" }
        val task = Task(ControlTaskScope(access.principal, taskId, access.authorizationEpoch, processEpoch), currentTimeMillis())
        // 持久墓碑只绑定拥有者与任务标识；进程重启不能以旧 ID 重新建立可执行任务。
        ledger.transaction { rows ->
            val tombstone = ControlRequestMetadata(access.principal.storageKey, "task:$taskId", taskId,
                "session.create", "sha256:" + "0".repeat(64), ControlRequestState.COMPLETED, ControlExecutionStatus.SUCCEEDED)
            if (rows.containsKey(tombstone.key)) fail("CONTROL_TASK_CONFLICT")
            rows[tombstone.key] = tombstone
        }
        check(tasks.putIfAbsent(key(access, taskId), task) == null) { "CONTROL_TASK_CONFLICT" }
        changed(); taskId
    }

    fun sessions(access: ControlAccessBinding): List<JsonValue> = synchronized(lock) {
        executor.requireCurrentAccess(access)
        bus(access)
        tasks.values.filter { it.scope.permits(access, processEpoch) }.map { task ->
            val metadata = ledger.transaction { rows -> rows.values.filter { it.ownerKey == access.principal.storageKey && it.taskSessionId == task.scope.taskSessionId } }
            Json.of(mapOf("sessionId" to task.scope.taskSessionId, "title" to if (task.scope.taskSessionId == "control-bus") strings.busTitle else strings.taskTitle,
                "running" to metadata.any { !it.state.terminal }, "blank" to task.records.isEmpty(), "updatedAt" to task.createdAt,
                "projections" to mapOf("values" to projections(metadata))))
        }
    }

    fun capabilities(access: ControlAccessBinding): JsonValue = synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        controlJson(executor.capabilities(access))
    }

    /** 官方 SessionControl 的目录投影按会话标识索引，每项携带自身日志切点。 */
    fun controlProjections(access: ControlAccessBinding): JsonValue = synchronized(lock) {
        executor.requireCurrentAccess(access)
        bus(access)
        Json.of(tasks.values.filter { it.scope.permits(access, processEpoch) }.associate { task ->
            val metadata = ledger.transaction { rows -> rows.values.filter { it.ownerKey == access.principal.storageKey && it.taskSessionId == task.scope.taskSessionId } }
            task.scope.taskSessionId to mapOf("asOfSeq" to task.records.size - 1, "values" to projections(metadata))
        })
    }

    /** 排队的输出绑定本机交付代次；急停前已排队的数据不能转移到急停后的观察流。 */
    fun outputEpoch(access: ControlAccessBinding): Long = synchronized(lock) { executor.requireCurrentAccess(access); deliveryEpoch }

    fun requireOutput(access: ControlAccessBinding, expectedEpoch: Long, metadataOnly: Boolean = false) = synchronized(lock) {
        executor.requireCurrentAccess(access)
        if (deliveryEpoch != expectedEpoch || stopped && !metadataOnly) fail("LOCAL_EMERGENCY_STOP")
    }

    fun submit(access: ControlAccessBinding, taskId: String, request: ParsedControlRequest): JsonValue = synchronized(lock) {
        executor.requireCurrentAccess(access)
        val task = task(access, taskId)
        if (request.operation == ControlOperation.Capabilities) {
            val result = Json.of(mapOf("request_id" to request.requestId, "taskSessionId" to taskId, "state" to "completed",
                "execution" to mapOf("status" to "succeeded"), "result" to capabilities(access)))
            event(task, "assistant/message", mapOf("request_id" to request.requestId,
                "message" to mapOf("id" to request.requestId, "role" to "assistant", "content" to listOf(mapOf("type" to "text", "text" to Json.canonical(result)))),
                "stream" to listOf(mapOf("type" to "chunk", "time" to currentTimeMillis(), "chunk" to mapOf("type" to "text-delta", "index" to 0, "text" to Json.canonical(result))))))
            return@synchronized result
        }
        if (request.operation is ControlOperation.Status) return@synchronized status(access, task, request)
        // 管理取消绕过动作队列和手机审批；原子校验拥有者、任务及原请求。
        if (request.operation is ControlOperation.Cancel) return@synchronized cancelRequest(access, task, request)
        if (stopped) fail("LOCAL_EMERGENCY_STOP")
        if (task.frozen) fail("CONTROL_TASK_CANCELLED")
        val row = metadata(access, taskId, request)
        val accepted = ledger.transaction { rows ->
            val old = rows[row.key]
            if (old != null) { conflict(old, row); false } else { rows[row.key] = row; true }
        }
        if (!accepted) return@synchronized receipt(access, taskId, request.requestId)
        val job = coroutineScope.launch(start = CoroutineStart.LAZY) {
            task.queue.withLock { execute(access, task, request) }
        }
        task.jobs[request.requestId] = job
        task.access[request.requestId] = access
        job.start()
        receipt(access, taskId, request.requestId)
    }

    private suspend fun execute(access: ControlAccessBinding, task: Task, request: ParsedControlRequest) {
        val requestScope = ControlRequestScope(task.scope, request.requestId)
        val screenEffectConfirmation = ScreenEffectConfirmation()
        try {
            synchronized(lock) {
                requireOutput(access, deliveryEpoch)
                val old = find(access, task.scope.taskSessionId, request.requestId)
                if (old.state.terminal) return
                if (request.operation is ControlOperation.Screen) {
                    task.screenEffectConfirmations[request.requestId] = screenEffectConfirmation
                }
                task.activeRequestId = request.requestId
                event(task, "turn/start", mapOf("turn" to ++task.turn, "request_id" to request.requestId))
            }
            val result = executor.execute(PhoneExecutionContext(requestScope, access, request.parameterDigest,
                beforeDispatch = {
                    synchronized(lock) {
                        requireOutput(access, deliveryEpoch)
                        if (task.frozen) fail("CONTROL_TASK_CANCELLED")
                        ledger.transaction { rows ->
                            val old = rows.getValue("${access.principal.storageKey}:${request.requestId}")
                            if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
                            if (old.screenEffectConfirmed || screenEffectConfirmation.isConfirmed) fail("SCREEN_EFFECT_ALREADY_CONFIRMED")
                            rows[old.key] = old.copy(state = ControlRequestState.RUNNING, executionFence = true)
                        }
                        changed()
                    }
                }, awaitingConfirmation = { waiting -> synchronized(lock) {
                    update(access, task.scope.taskSessionId, request.requestId) { old ->
                        old.copy(state = if (waiting) ControlRequestState.AWAITING_CONFIRMATION else ControlRequestState.ACCEPTED)
                    }
                    publishApproval(task, request.requestId, waiting)
                } }, consumeSmsSendEffect = {
                    synchronized(lock) {
                        requireOutput(access, deliveryEpoch)
                        if (task.frozen) fail("CONTROL_TASK_CANCELLED")
                        val operation = request.operation as? ControlOperation.PluginInvoke
                        if (operation?.pluginId != "org.openandroidintelligence.sms" ||
                            operation.capabilityId != "org.openandroidintelligence.sms.send@1.0.0") {
                            fail("SMS_EXECUTION_SCOPE_REQUIRED")
                        }
                        ledger.transaction { rows ->
                            val old = rows.getValue("${access.principal.storageKey}:${request.requestId}")
                            if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
                            // 栅栏本身就是持久消费事实；第二次回调不能把 RUNNING 再解释成新许可。
                            if (old.executionFence) fail("SMS_EFFECT_ALREADY_CONSUMED")
                            rows[old.key] = old.copy(state = ControlRequestState.RUNNING, executionFence = true)
                        }
                        changed()
                    }
                }, confirmScreenEffect = { recordScreenEffect(access, task, request) },
                screenEffectConfirmation = screenEffectConfirmation), request.operation)
            synchronized(lock) {
                val old = find(access, task.scope.taskSessionId, request.requestId)
                if (old.state.terminal) {
                    result.artifacts.forEach { it.bytes.fill(0) }
                    return
                }
                requireOutput(access, deliveryEpoch)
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
        } catch (failure: Exception) {
            synchronized(lock) {
                val old = find(access, task.scope.taskSessionId, request.requestId)
                if (!old.state.terminal) {
                    // 派发标记保留。只有本进程可信屏幕端口能证明首个系统调用尚未发生。
                    val notStarted = (failure as? ScreenEffectNotStartedException)?.takeIf { request.operation is ControlOperation.Screen }
                    val code = notStarted?.code ?: (failure as? ControlRequestException)?.code ?: "CONTROL_EXECUTION_FAILED"
                    update(access, task.scope.taskSessionId, request.requestId) { saved ->
                        val row = task.withScreenEffectConfirmation(saved)
                        val interrupted = notStarted == null && (row.executionFence || failure is CancellationException)
                        if (row.screenEffectConfirmed || interrupted) row.settleInterrupted(code)
                        else row.copy(state = ControlRequestState.DENIED,
                            execution = ControlExecutionStatus.NOT_STARTED, errorCode = code)
                    }
                    if (old.state == ControlRequestState.AWAITING_CONFIRMATION && failure is ControlRequestException && code == "LOCAL_USER_REJECTED") {
                        publishApproval(task, request.requestId, waiting = false)
                    }
                    finish(access, task, request.requestId)
                }
            }
        } finally { synchronized(lock) {
            task.jobs.remove(request.requestId)
            task.screenEffectConfirmations.remove(request.requestId)
            // 连接失权时保留最小归属，直到 connectionClosed 补齐历史闭合；正常、取消和急停仍即时释放。
            if (stopped || task.frozen || runCatching { executor.requireCurrentAccess(access) }.isSuccess) {
                task.access.remove(request.requestId)
            }
        } }
    }

    private fun recordScreenEffect(access: ControlAccessBinding, task: Task, request: ParsedControlRequest) = synchronized(lock) {
        if (request.operation !is ControlOperation.Screen) fail("SCREEN_EXECUTION_SCOPE_REQUIRED")
        val id = request.requestId
        ledger.transaction { rows ->
            val old = rows["${access.principal.storageKey}:$id"] ?: fail("CONTROL_REQUEST_NOT_FOUND")
            if (old.taskSessionId != task.scope.taskSessionId) fail("CONTROL_REQUEST_NOT_FOUND")
            if (old.state.terminal) fail("CONTROL_REQUEST_CANCELLED")
            if (!task.scope.permits(access, processEpoch) || task.access[id] != access || task.activeRequestId != id) {
                fail("SCREEN_EXECUTION_SCOPE_REQUIRED")
            }
            if (!old.executionFence || old.state != ControlRequestState.RUNNING) fail("CONTROL_EXECUTION_FENCE_REQUIRED")
            // 此处只持久化已发生的事实。若断线先落账，由断线清理读取租约信号。
            rows[old.key] = old.copy(screenEffectConfirmed = true)
        }
    }

    /** 在总线锁内结算中断时，合并同一任务的进程内确认。已有终态保持有效。 */
    private fun Task.withScreenEffectConfirmation(row: ControlRequestMetadata): ControlRequestMetadata {
        if (row.state.terminal || !row.executionFence || row.screenEffectConfirmed) return row
        return if (screenEffectConfirmations[row.requestId]?.isConfirmed == true) row.copy(screenEffectConfirmed = true) else row
    }

    private fun publishApproval(task: Task, requestId: String, waiting: Boolean) {
        event(task, if (waiting) "approval/asked" else "approval/decided", mapOf(
            "id" to "local-$requestId", "request_id" to requestId, "localOnly" to true,
        ))
    }

    private fun cancelRequest(access: ControlAccessBinding, task: Task, request: ParsedControlRequest): JsonValue {
        val op = request.operation as ControlOperation.Cancel
        val row = metadata(access, task.scope.taskSessionId, request).copy(cancellationTarget = op.targetRequestId)
        var cancelled = false
        val target = ledger.transaction { rows ->
            rows[row.key]?.let { conflict(it, row); return@transaction rows["${row.ownerKey}:${op.targetRequestId}"] ?: fail("CONTROL_REQUEST_NOT_FOUND") }
            val target = rows["${row.ownerKey}:${op.targetRequestId}"] ?: fail("CONTROL_REQUEST_NOT_FOUND")
            if (target.taskSessionId != task.scope.taskSessionId) fail("CONTROL_REQUEST_NOT_FOUND")
            val next = task.withScreenEffectConfirmation(target).settleInterrupted("CONTROL_REQUEST_CANCELLED")
            cancelled = next != target
            rows[next.key] = next
            rows[row.key] = row.copy(state = ControlRequestState.COMPLETED, execution = ControlExecutionStatus.SUCCEEDED)
            next
        }
        if (cancelled) {
            executor.cancel(ControlRequestScope(task.scope, op.targetRequestId))
            task.jobs[op.targetRequestId]?.cancel()
            finish(access, task, op.targetRequestId)
        }
        task.results[request.requestId] = Json.of(mapOf("result" to minimal(target, resultAvailable(access, task, target.requestId))))
        finish(access, task, request.requestId)
        return receipt(access, task.scope.taskSessionId, request.requestId)
    }

    private fun status(access: ControlAccessBinding, task: Task, request: ParsedControlRequest): JsonValue {
        if (task.scope.taskSessionId != "control-bus") fail("CONTROL_STATUS_REQUIRES_BUS")
        val op = request.operation as ControlOperation.Status
        val old = find(access, op.targetTaskSessionId, op.targetRequestId)
        val active = tasks[key(access, op.targetTaskSessionId)]
        val result = Json.of(mapOf("request_id" to request.requestId, "taskSessionId" to "control-bus", "state" to "completed",
            "execution" to mapOf("status" to "succeeded"), "result" to minimal(old, resultAvailable(access, active, old.requestId))))
        // 查询自身不再递归写持久历史，但须可由原生 Session 读取该结构化答案。
        event(task, "assistant/message", mapOf("request_id" to request.requestId,
            "message" to mapOf("id" to request.requestId, "role" to "assistant", "content" to listOf(mapOf("type" to "text", "text" to Json.canonical(result)))),
            "stream" to listOf(mapOf("type" to "text", "text" to Json.canonical(result)))))
        return result
    }

    fun cancelTask(access: ControlAccessBinding, taskId: String): JsonValue = synchronized(lock) {
        executor.requireCurrentAccess(access)
        if (taskId == "control-bus") fail("CONTROL_BUS_CANNOT_CANCEL")
        val task = task(access, taskId)
        task.frozen = true
        val pending = ledger.transaction { rows -> rows.values.filter { it.ownerKey == access.principal.storageKey && it.taskSessionId == taskId && !it.state.terminal }.map { old ->
            task.withScreenEffectConfirmation(old).settleInterrupted("CONTROL_TASK_CANCELLED").also { rows[it.key] = it }
        } }
        pending.forEach { item -> executor.cancel(ControlRequestScope(task.scope, item.requestId)); task.jobs[item.requestId]?.cancel(); finish(access, task, item.requestId) }
        Json.of(mapOf("accepted" to true))
    }

    /** 本机急停不依赖远端连接仍有效，先冻结全部任务并阻止尚未进入端口的请求。 */
    fun emergencyStop() = synchronized(lock) {
        if (stopped) return@synchronized
        stopped = true
        deliveryEpoch++
        val pending = ledger.transaction { rows -> rows.values.filter { !it.state.terminal }.map { old ->
            val task = tasks["${old.ownerKey}:${old.taskSessionId}"]
            (task?.withScreenEffectConfirmation(old) ?: old).settleInterrupted("LOCAL_EMERGENCY_STOP").also { rows[it.key] = it }
        } }
        tasks.values.forEach { task ->
            task.frozen = true
            task.artifacts.values.forEach { it.second.bytes.fill(0) }
            task.artifacts.clear()
            task.publishedArtifactIds.clear()
            task.results.clear()
            task.records.clear()
            task.activeRequestId = null
            task.revision++
            pending.filter { it.ownerKey == task.scope.principal.storageKey && it.taskSessionId == task.scope.taskSessionId }.forEach { row ->
                executor.cancel(ControlRequestScope(task.scope, row.requestId)); task.jobs[row.requestId]?.cancel()
            }
        }
        changed()
    }

    /** 断开只结束该连接代际自己的在途请求，并为后继同授权代次留下可读的完整轮次历史。 */
    fun connectionClosed(access: ControlAccessBinding) = synchronized(lock) {
        val cleanup = tasks.values.flatMap { task ->
            val ids = task.access.filterValues { it == access }.keys.toList().sortedBy { it != task.activeRequestId }
            ids.map { id ->
                {
                    var alreadySucceeded = false
                    closeRemoteConnectionResources(
                        { alreadySucceeded = closeRequestForConnection(access, task, id) },
                        { if (!alreadySucceeded) executor.cancel(ControlRequestScope(task.scope, id)) },
                        { task.jobs.remove(id)?.let { if (!alreadySucceeded) it.cancel() }; Unit },
                        { task.access.remove(id); if (task.activeRequestId == id) task.activeRequestId = null },
                    )
                }
            }
        }
        closeRemoteConnectionResources(*cleanup.toTypedArray(), { changed() })
    }

    /** 补齐断线请求的最小终态记录；已有正文和终态绝不因连接关闭被重写或重复发布。 */
    private fun closeRequestForConnection(access: ControlAccessBinding, task: Task, requestId: String): Boolean {
        var alreadySucceeded = false
        val row = ledger.transaction { rows ->
            val key = "${access.principal.storageKey}:$requestId"
            val old = rows[key] ?: return@transaction null
            if (old.taskSessionId != task.scope.taskSessionId) fail("CONTROL_REQUEST_NOT_FOUND")
            // 断线前已结算的成功无需再取消。由断线结算为成功时，仍须停止等待观察的工作。
            alreadySucceeded = old.state == ControlRequestState.COMPLETED && old.execution == ControlExecutionStatus.SUCCEEDED
            task.withScreenEffectConfirmation(old).settleInterrupted("REMOTE_CONNECTION_CLOSED").also { rows[key] = it }
        } ?: return false
        if (task.records.any { requestEventId(it) == requestId && requestEventType(it) == "assistant/message" }) return alreadySucceeded
        // 成功已落账但正文交付前连接失权时，同一拥有者仍能读到成功回执，正文沿原交付边界丢弃。
        task.results.remove(requestId)
        task.contentChecks.remove(requestId)
        task.artifacts.entries.filter { it.value.first == requestId }.forEach { (artifactId, artifact) ->
            artifact.second.bytes.fill(0); task.artifacts.remove(artifactId)
        }
        publishClosedTurn(task, row)
        return alreadySucceeded
    }

    private fun publishClosedTurn(task: Task, row: ControlRequestMetadata) {
        val id = row.requestId
        val related = task.records.filter { requestEventId(it) == id }
        val start = related.lastOrNull { requestEventType(it) == "turn/start" }
        val turn = start?.let(::requestEventTurn) ?: run {
            val next = ++task.turn
            event(task, "turn/start", mapOf("turn" to next, "request_id" to id))
            next
        }
        if (related.none { requestEventType(it) == "assistant/message" }) {
            val receipt = Json.canonical(Json.of(minimal(row, false)))
            publish(task, assistantMessage(task, id, turn, receipt))
        }
        if (related.none { requestEventType(it) == "turn/end" }) {
            event(task, "turn/end", mapOf("turn" to turn, "request_id" to id))
        }
        if (task.activeRequestId == id) task.activeRequestId = null
    }

    private fun requestEvent(record: JsonValue): JsonValue.JObject? =
        JsonFields.obj(JsonFields.field(record as? JsonValue.JObject, "event"))
    private fun requestEventType(record: JsonValue): String? = JsonFields.string(requestEvent(record), "type")
    private fun requestEventId(record: JsonValue): String? =
        JsonFields.string(JsonFields.obj(JsonFields.field(requestEvent(record), "data")), "request_id")
    private fun requestEventTurn(record: JsonValue): Int? =
        JsonFields.int(JsonFields.obj(JsonFields.field(requestEvent(record), "data")), "turn")

    fun receipt(access: ControlAccessBinding, taskId: String, requestId: String): JsonValue = synchronized(lock) {
        executor.requireCurrentAccess(access)
        val row = find(access, taskId, requestId)
        val result = deliveryResult(access, tasks[key(access, taskId)], requestId) as? JsonValue.JObject
        val fields = minimal(row, result != null).toMutableMap()
        result?.fields?.forEach { fields[it.first] = it.second }
        Json.of(fields)
    }

    fun history(access: ControlAccessBinding, taskId: String, beforeSeq: Long? = null, throughSeq: Long? = null, maxMessages: Int = 50): JsonValue = synchronized(lock) {
        // 急停后只有新 control-bus 的只读状态答案可见；旧正文已清除，原任务历史继续拒绝。
        requireOutput(access, deliveryEpoch, metadataOnly = taskId == "control-bus")
        val task = task(access, taskId)
        require(maxMessages in 1..50) { "CONTROL_PAGE_LIMIT_INVALID" }
        val cursor = task.records.size.toLong() - 1
        val through = throughSeq ?: cursor
        require(through in -1..cursor && (beforeSeq == null || beforeSeq in 0..(through + 1))) { "CONTROL_CURSOR_INVALID" }
        val matching = task.records.take((through + 1).toInt()).filter { record ->
            val seq = ((record as JsonValue.JObject).fields.first { it.first == "event" }.second as JsonValue.JObject).fields.first { it.first == "seq" }.second as JsonValue.JNumber
            beforeSeq == null || seq.raw.toLong() < beforeSeq
        }
        Json.of(mapOf("type" to "snapshot", "header" to mapOf("version" to 3, "id" to taskId, "createdAt" to task.createdAt,
            "cwd" to "phone-capabilities", "isSeeded" to false), "cursor" to through, "nextTurn" to task.turn + 1, "records" to matching.takeLast(maxMessages).map { sanitizeRecord(access,task,it) },
            "hasMore" to (matching.size > maxMessages), "assistantStream" to mapOf("revision" to task.revision),
            "projections" to mapOf("asOfSeq" to cursor, "values" to projections(ledger.transaction { rows -> rows.values.filter { it.ownerKey == access.principal.storageKey && it.taskSessionId == taskId } }))))
    }

    fun artifact(access: ControlAccessBinding, taskId: String, artifactId: String): ControlArtifact = synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        val task = task(access, taskId)
        val (requestId,found) = task.artifacts[artifactId] ?: fail("CONTROL_ARTIFACT_UNAVAILABLE")
        if (!contentCurrent(access,task,requestId)) fail("CONTROL_ARTIFACT_UNAVAILABLE")
        found.copy(bytes = found.bytes.copyOf())
    }

    fun eventsSince(access: ControlAccessBinding, taskId: String, seq: Long): List<JsonValue> = synchronized(lock) {
        requireOutput(access, deliveryEpoch, metadataOnly = taskId == "control-bus")
        val task = task(access, taskId)
        if (seq !in -1 until task.records.size.toLong()) fail("CONTROL_CURSOR_INVALID")
        task.records.drop((seq + 1).toInt()).map { sanitizeRecord(access,task,it) }
    }

    private fun resultAvailable(access: ControlAccessBinding, task: Task?, id: String): Boolean =
        deliveryResult(access, task, id) != null

    private fun deliveryResult(access: ControlAccessBinding, task: Task?, id: String): JsonValue? {
        if (stopped || task == null || !task.scope.permits(access, processEpoch)) return null
        if (contentCurrent(access, task, id)) return task.results[id]
        val delivery = task.contentChecks[id] ?: return null
        val fallback = delivery.unavailable ?: return null
        val verify = delivery.verifyUnavailable ?: return fallback
        val allowed = runCatching { verify(access) }.isSuccess
        executor.requireCurrentAccess(access)
        return fallback.takeIf { allowed }
    }

    private fun contentDelivery(operation: ControlOperation, result: PhoneControlResult): ContentDelivery? {
        val verify = result.requireContentAccess ?: return null
        if (operation is ControlOperation.Screen) return ContentDelivery(verify, screenContentUnavailable(result))
        val verifyUnavailable = result.requireContentUnavailableAccess
        val fallback = result.contentUnavailableResult
        if (verifyUnavailable == null || fallback == null) return ContentDelivery(verify, null)
        return ContentDelivery(verify, Json.of(mapOf("result" to controlJson(fallback), "artifacts" to emptyList<Any>())), verifyUnavailable)
    }

    private fun screenContentUnavailable(result: PhoneControlResult): JsonValue? {
        val performed = result.result.values["performed"] as? ControlValue.Boolean ?: return null
        val ui = mutableMapOf<String, Any?>(
            "snapshotId" to null, "nodes" to emptyList<Any>(), "packageName" to null, "foregroundPackage" to null,
            "observationError" to "LOCAL_AUTHORIZATION_CHANGED",
        )
        (result.ui?.values?.get("settled") as? ControlValue.Boolean)?.let { ui["settled"] = it.value }
        (result.ui?.values?.get("reason") as? ControlValue.Text)?.value?.takeIf { it == "quiet" || it == "timeout" }
            ?.let { ui["reason"] = it }
        return Json.of(mapOf("result" to mapOf("performed" to performed.value), "ui" to ui, "artifacts" to emptyList<Any>()))
    }

    /** 正文失权后保留独立的降级检查，清除正文与产物的交付入口。 */
    private fun contentCurrent(access: ControlAccessBinding,task: Task,id: String): Boolean {
        val delivery = task.contentChecks[id] ?: return true
        val verify = delivery.verify ?: return false
        if (runCatching { verify(access) }.isSuccess) return true
        // 旧连接在回读期间失效时，断开这次交付，同一拥有者重连后仍可重新复核本机许可。
        executor.requireCurrentAccess(access)
        delivery.verify = null
        task.results.remove(id)
        task.artifacts.entries.filter { it.value.first == id }.forEach { (artifactId,artifact) ->
            artifact.second.bytes.fill(0);task.artifacts.remove(artifactId)
        }
        return false
    }

    private fun sanitizeRecord(access: ControlAccessBinding,task: Task,record: JsonValue): JsonValue {
        val root=record as? JsonValue.JObject ?: return record
        val event=JsonFields.obj(JsonFields.field(root,"event")) ?: return record
        if (JsonFields.string(event, "type") != "assistant/message") return record
        val data=JsonFields.obj(JsonFields.field(event,"data")) ?: return record
        val id=JsonFields.string(data,"request_id") ?: return record
        if (contentCurrent(access,task,id)) return record
        val text = Json.canonical(receipt(access, task.scope.taskSessionId, id))
        return assistantMessage(task, id, JsonFields.int(data, "turn") ?: 0, text,
            seq = JsonFields.int(event, "seq") ?: 0, time = JsonFields.long(event, "time") ?: currentTimeMillis())
    }

    /** 组装后和缓冲出队时再次逐条脱敏，不能依赖组装入口时的旧许可。 */
    fun sanitizeContent(access: ControlAccessBinding,taskId: String,value: JsonValue): JsonValue = synchronized(lock) {
        val task=task(access,taskId)
        val objectValue=value as? JsonValue.JObject ?: return@synchronized value
        val records=JsonFields.array(JsonFields.field(objectValue,"records"))
        if (records != null) return@synchronized JsonValue.JObject(objectValue.fields.map { (key,item) ->
            key to if (key == "records") JsonValue.JArray(records.items.map { sanitizeRecord(access,task,it) }) else item
        })
        val id=JsonFields.string(objectValue,"request_id")
        if (id != null && !contentCurrent(access,task,id)) {
            // 流式块不再携带旧text；后续新的projection、ACK与能力结果照常可达。
            return@synchronized Json.of(mapOf("type" to "projection","key" to "execution",
                "value" to executionProjection(ledger.transaction { rows -> rows.values.filter {
                    it.ownerKey == access.principal.storageKey && it.taskSessionId == taskId
                } })))
        }
        sanitizeRecord(access,task,value)
    }

    fun requireArtifactContent(access: ControlAccessBinding,taskId: String,artifactId: String) = synchronized(lock) {
        val task=task(access,taskId)
        val requestId=task.artifacts[artifactId]?.first ?: fail("CONTROL_ARTIFACT_UNAVAILABLE")
        if (!contentCurrent(access,task,requestId)) fail("CONTROL_ARTIFACT_UNAVAILABLE")
    }

    private fun task(access: ControlAccessBinding, id: String): Task {
        if (id == "control-bus") return bus(access)
        val task = tasks[key(access, id)] ?: fail("CONTROL_TASK_NOT_FOUND")
        if (!task.scope.permits(access, processEpoch)) fail("CONTROL_TASK_NOT_FOUND")
        return task
    }
    private fun bus(access: ControlAccessBinding): Task {
        val key = key(access, "control-bus")
        val old = tasks[key]
        if (old != null && old.scope.permits(access, processEpoch)) return old
        return Task(ControlTaskScope(access.principal, "control-bus", access.authorizationEpoch, processEpoch), currentTimeMillis()).also { tasks[key] = it }
    }
    private fun key(access: ControlAccessBinding, id: String) = "${access.principal.storageKey}:$id"
    private fun metadata(access: ControlAccessBinding, id: String, request: ParsedControlRequest) = ControlRequestMetadata(
        access.principal.storageKey, request.requestId, id, request.operation.wireName, request.parameterDigest,
        ControlRequestState.ACCEPTED, ControlExecutionStatus.NOT_STARTED)
    private fun conflict(old: ControlRequestMetadata, new: ControlRequestMetadata) {
        if (old.taskSessionId != new.taskSessionId || old.parameterDigest != new.parameterDigest || old.operation != new.operation) fail("REQUEST_ID_CONFLICT")
    }
    private fun find(access: ControlAccessBinding, taskId: String, requestId: String): ControlRequestMetadata = ledger.transaction { rows ->
        val old = rows["${access.principal.storageKey}:$requestId"] ?: fail("CONTROL_REQUEST_NOT_FOUND")
        if (old.taskSessionId != taskId) fail("CONTROL_REQUEST_NOT_FOUND")
        old
    }
    private fun update(access: ControlAccessBinding, taskId: String, requestId: String, change: (ControlRequestMetadata) -> ControlRequestMetadata) {
        ledger.transaction { rows -> val old = rows.getValue("${access.principal.storageKey}:$requestId")
            if (old.taskSessionId != taskId) fail("CONTROL_REQUEST_NOT_FOUND")
            if (!old.state.terminal) rows[old.key] = change(old)
        }; changed()
    }
    private fun finish(access: ControlAccessBinding, task: Task, id: String) {
        if (stopped || runCatching { executor.requireCurrentAccess(access) }.isFailure) return
        val complete = receipt(access, task.scope.taskSessionId, id)
        val fullText = Json.canonical(complete)
        val seq = task.records.size
        val time = currentTimeMillis()
        val record = assistantMessage(task, id, task.turn, fullText, seq, time)
        val published = if (Json.canonical(record).length <= HISTORY_RECORD_BUDGET) record else {
            val artifact = resultArtifact(task, id, fullText)
            assistantMessage(task, id, task.turn, artifactSummary(access, task, id, artifact), seq, time)
        }
        publish(task, published)
        if (task.activeRequestId == id) {
            event(task, "turn/end", mapOf("turn" to task.turn, "request_id" to id))
            task.activeRequestId = null
        }
    }

    private fun assistantMessage(task: Task, id: String, turn: Int, text: String,
                                 seq: Int = task.records.size, time: Long = currentTimeMillis()): JsonValue.JObject {
        val stream = listOf(
            mapOf("type" to "block-start", "index" to 0, "blockType" to "text"),
            mapOf("type" to "text-delta", "index" to 0, "text" to text),
            mapOf("type" to "block-end", "index" to 0, "block" to mapOf("type" to "text", "text" to text)),
            mapOf("type" to "finish", "reason" to mapOf("kind" to "stop")),
        ).map { mapOf("type" to "chunk", "time" to time, "chunk" to it) }
        return Json.of(mapOf("type" to "event", "event" to mapOf(
            "seq" to seq, "time" to time, "type" to "assistant/message", "data" to mapOf(
                "turn" to turn, "step" to 1, "message" to message(id, text), "stream" to stream, "request_id" to id,
            ),
        ))) as JsonValue.JObject
    }

    private fun message(id: String, text: String): Map<String, Any?> = mapOf(
        "id" to id, "role" to "assistant", "content" to listOf(mapOf("type" to "text", "text" to text)),
        "source" to mapOf("kind" to "tool", "callId" to id),
    )

    private fun artifactSummary(access: ControlAccessBinding, task: Task, id: String, artifact: ControlArtifact): String =
        Json.canonical(Json.of(minimal(find(access, task.scope.taskSessionId, id), true) + mapOf("resultArtifact" to mapOf(
            "artifactId" to artifact.id, "path" to "artifacts/${artifact.id}", "mimeType" to artifact.mimeType,
            "bytes" to artifact.bytes.size, "version" to artifact.version,
        ))))

    private fun resultArtifact(task: Task, id: String, text: String): ControlArtifact {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val artifactId = "$RESULT_ARTIFACT_PREFIX$id"
        val version = "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val artifact = ControlArtifact(artifactId, "application/json", version, bytes)
        task.artifacts[artifactId] = id to artifact
        return artifact
    }

    private fun event(task: Task, type: String, data: Map<String, Any?>): JsonValue.JObject {
        val record = Json.of(mapOf("type" to "event", "event" to mapOf(
            "seq" to task.records.size, "time" to currentTimeMillis(), "type" to type, "data" to data,
        ))) as JsonValue.JObject
        publish(task, record)
        return record
    }

    private fun publish(task: Task, record: JsonValue.JObject) {
        task.records += record
        task.revision++
        changed()
    }

    private fun changed() { version.value += 1 }
    private fun executionProjection(rows: List<ControlRequestMetadata>): Map<String, Any> = mapOf(
        "status" to if (rows.any { it.state == ControlRequestState.AWAITING_CONFIRMATION }) "needs_user_input" else if (rows.any { !it.state.terminal }) "running" else "idle")
    private fun projections(rows: List<ControlRequestMetadata>): Map<String, Any> = mapOf(
        "execution" to executionProjection(rows), "inbox" to mapOf("next-turn" to rows.filter { it.state == ControlRequestState.ACCEPTED }.map { mapOf("id" to it.requestId) },
            "next-step" to emptyList<Any>()))
    private fun minimal(row: ControlRequestMetadata, available: Boolean): Map<String, Any?> = mapOf(
        "request_id" to row.requestId, "taskSessionId" to row.taskSessionId, "state" to row.state.wire,
        "execution" to mapOf("status" to row.execution.wire), "resultAvailable" to available,
        "error" to row.errorCode?.let { mapOf("code" to it, "message" to strings.requestFailed) })
    private fun fail(code: String): Nothing = throw ControlRequestException(code)
}

internal fun controlJson(value: ControlValue): JsonValue = when (value) {
    ControlValue.Null -> JsonValue.JNull
    is ControlValue.Text -> JsonValue.JString(value.value)
    is ControlValue.Number -> JsonValue.JNumber(value.value)
    is ControlValue.Boolean -> JsonValue.JBool(value.value)
    is ControlValue.Object -> JsonValue.JObject(value.values.map { it.key to controlJson(it.value) })
    is ControlValue.Array -> JsonValue.JArray(value.values.map(::controlJson))
}
