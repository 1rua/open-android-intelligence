package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.ScreenEffectConfirmation
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.rpc.closeRemoteConnectionResources
import com.openandroidintelligence.gateway.remote.rpc.rethrowRemoteFatalOrCancellation
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure

/** 回执溢出产物保留前缀；普通执行器产物不得占用以免发生静默覆盖。 */
internal const val RESULT_ARTIFACT_PREFIX = "result-"

/** 当前进程唯一手机执行总线。Session 门面与 MCP 最终进入同一账本和内核执行器。 */
class PhoneControlBus(
    private val coroutineScope: CoroutineScope,
    internal val ledger: ControlMetadataLedger,
    internal val executor: PhoneControlExecutor,
    val strings: PhoneFacadeStrings,
    val processEpoch: String = UUID.randomUUID().toString(),
    internal val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    internal class ContentDelivery(
        var verify: ((ControlAccessBinding) -> Unit)?,
        val unavailable: JsonValue?,
        val verifyUnavailable: ((ControlAccessBinding) -> Unit)? = null,
    )

    internal class RequestWork(
        val access: ControlAccessBinding,
        val supervisor: CompletableJob,
        val screenEffectConfirmation: ScreenEffectConfirmation?,
    ) {
        lateinit var job: Job
        private val presentation = AtomicBoolean(true)
        var pendingFailure: Throwable? = null

        fun retirePresentation() {
            presentation.set(false)
        }

        fun requirePresentationCurrent() {
            access.requirePresentationCurrent()
            if (!presentation.get() || !job.isActive) throw ControlRequestException("CONTROL_REQUEST_CANCELLED")
        }
    }

    internal class Task(val scope: ControlTaskScope, val createdAt: Long) {
        val queue = Mutex()
        var frozen = false
        var turn = 0
        var activeRequestId: String? = null
        val records = mutableListOf<JsonValue>()
        val results = mutableMapOf<String, JsonValue>()
        val requests = mutableMapOf<String, RequestWork>()
        val artifacts = mutableMapOf<String, Pair<String, ControlArtifact>>()
        // 正文撤权后也保留已分配的标识，避免旧回执的路径指向新请求。
        val publishedArtifactIds = mutableSetOf<String>()
        val contentChecks = mutableMapOf<String, ContentDelivery>()
        var revision = 0L
    }
    private class Directory(val authorizationEpoch: Long, val sessions: List<JsonValue>, val projections: JsonValue)

    internal val lock = Any()
    private val tasks = linkedMapOf<String, Task>()
    private var projectionSnapshot: Map<String, ControlRequestMetadata>? = null
    private var pendingByOwner: Map<String, Map<String, List<ControlRequestMetadata>>> = emptyMap()
    private val directories = mutableMapOf<String, Directory>()
    internal var stopped = false
    internal var deliveryEpoch = 0L
    private val version = MutableStateFlow(0L)
    val workspaceCreatedAt: Long = currentTimeMillis()
    val changes: StateFlow<Long> get() = version

    fun create(access: ControlAccessBinding, taskId: String = UUID.randomUUID().toString()): String = synchronized(lock) {
        requireCurrentAccess(access)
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
        directories.remove(task.scope.principal.storageKey)
        changed(); taskId
    }

    fun sessions(access: ControlAccessBinding): List<JsonValue> = synchronized(lock) {
        directory(access).sessions
    }

    fun capabilities(access: ControlAccessBinding): JsonValue = synchronized(lock) {
        requireOutput(access, deliveryEpoch)
        controlJson(executor.capabilities(access))
    }

    /** 官方 SessionControl 的目录投影按会话标识索引，每项携带自身日志切点。 */
    fun controlProjections(access: ControlAccessBinding): JsonValue = synchronized(lock) {
        directory(access).projections
    }

    private fun directory(access: ControlAccessBinding): Directory {
        requireCurrentAccess(access)
        bus(access)
        val owner = access.principal.storageKey
        val rowsByTask = pendingRowsByTask(owner)
        directories[owner]?.takeIf { it.authorizationEpoch == access.authorizationEpoch }?.let { return it }
        val sessions = mutableListOf<JsonValue>()
        val projectionsByTask = linkedMapOf<String, Any>()
        for (task in tasks.values) {
            if (!task.scope.permits(access, processEpoch)) continue
            val taskId = task.scope.taskSessionId
            val pending = rowsByTask[taskId].orEmpty()
            val values = Json.of(projections(pending))
            sessions += Json.of(mapOf("sessionId" to taskId, "title" to if (taskId == "control-bus") strings.busTitle else strings.taskTitle,
                "running" to pending.isNotEmpty(), "blank" to task.records.isEmpty(), "updatedAt" to task.createdAt,
                "projections" to mapOf("values" to values)))
            projectionsByTask[taskId] = mapOf("asOfSeq" to task.records.size - 1, "values" to values)
        }
        return Directory(access.authorizationEpoch, sessions.toList(), Json.of(projectionsByTask)).also { directories[owner] = it }
    }

    /** 两类目录和单任务投影共享同一份待执行记录，已结束的长历史无需反复分类。 */
    private fun pendingRowsByTask(owner: String): Map<String, List<ControlRequestMetadata>> = ledger.read { rows ->
        if (projectionSnapshot !== rows) {
            val grouped = mutableMapOf<String, MutableMap<String, MutableList<ControlRequestMetadata>>>()
            for (row in rows.values) {
                if (row.state.terminal) continue
                grouped.getOrPut(row.ownerKey) { mutableMapOf() }
                    .getOrPut(row.taskSessionId) { mutableListOf() }.add(row)
            }
            projectionSnapshot = rows
            directories.keys.removeAll { key -> grouped[key] != pendingByOwner[key] }
            pendingByOwner = grouped
        }
        pendingByOwner[owner].orEmpty()
    }

    /** 排队的输出绑定本机交付代次；急停前已排队的数据不能转移到急停后的观察流。 */
    fun outputEpoch(access: ControlAccessBinding): Long = synchronized(lock) { requireCurrentAccess(access); deliveryEpoch }

    fun requireOutput(access: ControlAccessBinding, expectedEpoch: Long, metadataOnly: Boolean = false) = synchronized(lock) {
        requireCurrentAccess(access)
        if (deliveryEpoch != expectedEpoch || stopped && !metadataOnly) fail("LOCAL_EMERGENCY_STOP")
    }

    internal fun requireCurrentAccess(access: ControlAccessBinding) {
        access.requirePresentationCurrent()
        executor.requireCurrentAccess(access)
    }

    fun submit(access: ControlAccessBinding, taskId: String, request: ParsedControlRequest): JsonValue = synchronized(lock) {
        requireCurrentAccess(access)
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
        val work = RequestWork(access, SupervisorJob(coroutineScope.coroutineContext[Job]),
            if (request.operation is ControlOperation.Screen) ScreenEffectConfirmation() else null)
        work.job = CoroutineScope(coroutineScope.coroutineContext + work.supervisor).async(start = CoroutineStart.LAZY) {
            runWork(task, request, work)
        }
        task.requests[request.requestId] = work
        work.job.invokeOnCompletion { cause -> completeWork(task, request, work, cause) }
        work.job.start()
        changed()
        receipt(access, taskId, request.requestId)
    }

    /** 在总线锁内结算中断时，合并同一任务的进程内确认。已有终态保持有效。 */
    internal fun Task.withScreenEffectConfirmation(row: ControlRequestMetadata): ControlRequestMetadata {
        if (row.state.terminal || !row.executionFence || row.screenEffectConfirmed) return row
        return if (requests[row.requestId]?.screenEffectConfirmation?.isConfirmed == true) row.copy(screenEffectConfirmed = true) else row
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
            val work = task.requests[op.targetRequestId]
            work?.retirePresentation()
            closeRemoteConnectionResources(
                { executor.cancel(ControlRequestScope(task.scope, op.targetRequestId)) },
                { work?.job?.cancel(); Unit },
                { finish(access, task, op.targetRequestId) },
            )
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
        requireCurrentAccess(access)
        if (taskId == "control-bus") fail("CONTROL_BUS_CANNOT_CANCEL")
        val task = task(access, taskId)
        task.frozen = true
        task.requests.values.forEach(RequestWork::retirePresentation)
        val pending = ledger.transaction { rows -> rows.values.filter { it.ownerKey == access.principal.storageKey && it.taskSessionId == taskId && !it.state.terminal }.map { old ->
            task.withScreenEffectConfirmation(old).settleInterrupted("CONTROL_TASK_CANCELLED").also { rows[it.key] = it }
        } }
        closeRemoteConnectionResources(*pending.map { item ->
            val work = task.requests[item.requestId]
            { closeRemoteConnectionResources(
                { executor.cancel(ControlRequestScope(task.scope, item.requestId)) },
                { work?.job?.cancel(); Unit },
                { finish(access, task, item.requestId) },
            ) }
        }.toTypedArray())
        Json.of(mapOf("accepted" to true))
    }

    /** 本机急停不依赖远端连接仍有效，先冻结全部任务并阻止尚未进入端口的请求。 */
    fun emergencyStop() = synchronized(lock) {
        if (stopped) return@synchronized
        stopped = true
        deliveryEpoch++
        val inFlight = tasks.values.flatMap { task ->
            task.frozen = true
            task.requests.values.forEach(RequestWork::retirePresentation)
            task.requests.map { (id, work) -> ControlRequestScope(task.scope, id) to work }
        }
        closeRemoteConnectionResources(
            { ledger.transaction { rows -> rows.values.filter { !it.state.terminal }.forEach { old ->
                val task = tasks["${old.ownerKey}:${old.taskSessionId}"]
                rows[old.key] = (task?.withScreenEffectConfirmation(old) ?: old).settleInterrupted("LOCAL_EMERGENCY_STOP")
            } } },
            { tasks.values.forEach { task ->
                task.artifacts.values.forEach { it.second.bytes.fill(0) }
                task.artifacts.clear()
                task.publishedArtifactIds.clear()
                task.results.clear()
                task.records.clear()
                task.contentChecks.clear()
                task.activeRequestId = null
                task.revision++
            } },
            *inFlight.map { (requestScope, work) ->
                { closeRemoteConnectionResources({ executor.cancel(requestScope) }, { work.job.cancel() }) }
            }.toTypedArray(),
            { directories.clear(); changed() },
        )
    }

    /** 断开只结束该连接代际自己的在途请求，并为后继同授权代次留下可读的完整轮次历史。 */
    fun connectionClosed(access: ControlAccessBinding) {
        access.retirePresentation()
        synchronized(lock) {
            val cleanup = tasks.values.flatMap { task ->
                val pending = task.requests.entries.filter { it.value.access == access }
                    .sortedBy { it.key != task.activeRequestId }.map { it.key to it.value }
                pending.map { (id, work) ->
                    work.retirePresentation()
                    val settle: () -> Unit = {
                        var alreadySucceeded = false
                        var settled = false
                        closeRemoteConnectionResources(
                            {
                                alreadySucceeded = try { closeRequestForConnection(access, task, id) }
                                catch (failure: IllegalStateException) {
                                    failure.rethrowRemoteFatalOrCancellation()
                                    recordRemoteFailure("CONTROL_CLOSE_RETRY", failure)
                                    closeRequestForConnection(access, task, id)
                                }
                                settled = true
                            },
                            { if (!alreadySucceeded) executor.cancel(ControlRequestScope(task.scope, id)) },
                            { if (!alreadySucceeded) work.job.cancel() },
                            {
                                if (settled) task.requests.remove(id, work)
                                if (task.activeRequestId == id) task.activeRequestId = null
                            },
                        )
                    }
                    settle
                }
            }
            closeRemoteConnectionResources(*cleanup.toTypedArray(), { changed() })
        }
    }


    fun receipt(access: ControlAccessBinding, taskId: String, requestId: String): JsonValue = synchronized(lock) {
        requireCurrentAccess(access)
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
            "projections" to mapOf("asOfSeq" to cursor, "values" to projections(pendingRowsByTask(access.principal.storageKey)[taskId].orEmpty()))))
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
                "value" to executionProjection(pendingRowsByTask(access.principal.storageKey)[taskId].orEmpty())))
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
    internal fun key(access: ControlAccessBinding, id: String) = "${access.principal.storageKey}:$id"
    private fun metadata(access: ControlAccessBinding, id: String, request: ParsedControlRequest) = ControlRequestMetadata(
        access.principal.storageKey, request.requestId, id, request.operation.wireName, request.parameterDigest,
        ControlRequestState.ACCEPTED, ControlExecutionStatus.NOT_STARTED)
    private fun conflict(old: ControlRequestMetadata, new: ControlRequestMetadata) {
        if (old.taskSessionId != new.taskSessionId || old.parameterDigest != new.parameterDigest || old.operation != new.operation) fail("REQUEST_ID_CONFLICT")
    }
    internal fun find(access: ControlAccessBinding, taskId: String, requestId: String): ControlRequestMetadata = ledger.read { rows ->
        val old = rows["${access.principal.storageKey}:$requestId"] ?: fail("CONTROL_REQUEST_NOT_FOUND")
        if (old.taskSessionId != taskId) fail("CONTROL_REQUEST_NOT_FOUND")
        old
    }
    internal fun update(access: ControlAccessBinding, taskId: String, requestId: String, change: (ControlRequestMetadata) -> ControlRequestMetadata) {
        ledger.transaction { rows -> val old = rows.getValue("${access.principal.storageKey}:$requestId")
            if (old.taskSessionId != taskId) fail("CONTROL_REQUEST_NOT_FOUND")
            if (!old.state.terminal) rows[old.key] = change(old)
        }; changed()
    }
    internal fun finish(access: ControlAccessBinding, task: Task, id: String) {
        if (stopped || runCatching { requireCurrentAccess(access) }.isFailure) return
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

    internal fun event(task: Task, type: String, data: Map<String, Any?>): JsonValue.JObject {
        val record = Json.of(mapOf("type" to "event", "event" to mapOf(
            "seq" to task.records.size, "time" to currentTimeMillis(), "type" to type, "data" to data,
        ))) as JsonValue.JObject
        publish(task, record)
        return record
    }

    internal fun publish(task: Task, record: JsonValue.JObject) {
        directories.remove(task.scope.principal.storageKey)
        task.records += record
        task.revision++
        changed()
    }

    internal fun changed() { version.value += 1 }
    private fun executionProjection(rows: List<ControlRequestMetadata>): Map<String, Any> = mapOf(
        "status" to if (rows.any { it.state == ControlRequestState.AWAITING_CONFIRMATION }) "needs_user_input" else if (rows.any { !it.state.terminal }) "running" else "idle")
    private fun projections(rows: List<ControlRequestMetadata>): Map<String, Any> = mapOf(
        "execution" to executionProjection(rows), "inbox" to mapOf("next-turn" to rows.filter { it.state == ControlRequestState.ACCEPTED }.map { mapOf("id" to it.requestId) },
            "next-step" to emptyList<Any>()))
    internal fun minimal(row: ControlRequestMetadata, available: Boolean): Map<String, Any?> = mapOf(
        "request_id" to row.requestId, "taskSessionId" to row.taskSessionId, "state" to row.state.wire,
        "execution" to mapOf("status" to row.execution.wire), "resultAvailable" to available,
        "error" to row.errorCode?.let { mapOf("code" to it, "message" to strings.requestFailed) })
    internal fun fail(code: String): Nothing = throw ControlRequestException(code)

}

internal fun controlJson(value: ControlValue): JsonValue = when (value) {
    ControlValue.Null -> JsonValue.JNull
    is ControlValue.Text -> JsonValue.JString(value.value)
    is ControlValue.Number -> JsonValue.JNumber(value.value)
    is ControlValue.Boolean -> JsonValue.JBool(value.value)
    is ControlValue.Object -> JsonValue.JObject(value.values.map { it.key to controlJson(it.value) })
    is ControlValue.Array -> JsonValue.JArray(value.values.map(::controlJson))
}
