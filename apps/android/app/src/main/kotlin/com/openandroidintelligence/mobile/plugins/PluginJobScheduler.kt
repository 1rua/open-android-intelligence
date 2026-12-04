package com.openandroidintelligence.mobile.plugins

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.util.Log
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogCode
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.plugin.pkg.PluginIdentity
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*

internal data class StoredJobReadScope(val decisionRevision: Long, val notificationRevision: ULong?) {
    fun encode(): JsonValue = Json.of(mapOf("decisionRevision" to decisionRevision, "notificationRevision" to notificationRevision?.toString()))

    companion object {
        fun decode(value: JsonValue): StoredJobReadScope? {
            val record = JsonFields.obj(value) ?: return null
            val decision = JsonFields.long(record, "decisionRevision")?.takeIf { it >= 0 } ?: return null
            val notification = when (val revision = JsonFields.field(record, "notificationRevision")) {
                JsonValue.JNull -> null
                is JsonValue.JString -> revision.value.toULongOrNull() ?: return null
                else -> return null
            }
            return StoredJobReadScope(decision, notification)
        }
    }
}

/** 参数只进入本机加密存储；系统调度只保存不可读正文的 jobId。 */
object PluginJobScheduler {
    internal data class CompletedRead(val body: JsonValue, val scope: StoredJobReadScope)
    private const val RETENTION_MILLIS = 900_000L
    private const val TRACE = "OAI-Plugin-Timer"
    private val pendingStates = setOf("scheduled", "authorization_unavailable")
    private fun documents(context: Context) = EncryptedDocuments(context,"plugin-jobs-v1")

    @Synchronized
    fun schedule(context: Context, call: KernelCallContext, args: JsonValue.JObject): Map<String,Any?> {
        maintain(context)
        val app = context.applicationContext as OpenAndroidIntelligenceApplication
        val local = app.pairingGrants.state.value ?: throw CapabilityDenied("BACKGROUND_GRANT_REQUIRED")
        val grant = local.asKernelGrant()
        check(grant.backgroundSync && grant.permits("kernel.background.run") &&
            grant.permits(identityGrantKey(call.identity,"kernel.background.run"))) { "BACKGROUND_GRANT_REQUIRED" }
        val subject = app.pluginHost.remoteBackgroundSubject(call)
        val authority = ProductionRemoteBackgroundAuthority(context)
        requireReady(authority.revalidate(subject))
        val runAt = Instant.parse(JsonFields.string(args,"runAt") ?: error("SCHEMA_INVALID")).toEpochMilli()
        val delay = runAt - System.currentTimeMillis()
        val minimum = app.pluginHost.minimumBackgroundInterval(call.identity.pluginId)*1000L
        require(delay in minimum..30L*24*60*60*1000) { "SCHEDULE_TIME_INVALID" }
        val query = JsonFields.obj(JsonFields.field(args,"query")) ?: error("SCHEMA_INVALID")
        val target = app.pluginHost.scheduledTarget(call,args)
        val jobId = "job_${UUID.randomUUID()}"
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val osId = UUID.randomUUID().hashCode() and Int.MAX_VALUE
        check(scheduler.getPendingJob(osId) == null) { "SCHEDULER_ID_CONFLICT" }
        val record = mapOf("jobId" to jobId,"osId" to osId,"pluginId" to call.identity.pluginId,
            "author" to call.identity.authorKeyFingerprint,"version" to call.identity.version,
            "accountId" to call.accountId,"pairingId" to call.pairingId,"grantRevision" to local.revision,
            "remoteSubject" to subject.encode(), "runAt" to runAt,"expiresAt" to runAt+RETENTION_MILLIS,
            "query" to query,"state" to "scheduled", "capabilityId" to target.id,"capabilityVersion" to target.version,
            "schemaSha256" to Json.sha256(target.schema))
        // 授权或账号在准备期间变化时，不能创建一个已经失效的任务。
        check(app.pairingGrants.state.value?.revision == local.revision) { "LOCAL_AUTHORIZATION_CHANGED" }
        requireReady(authority.revalidate(subject))
        documents(context).write(jobId,Json.canonical(Json.of(record)).toByteArray())
        val extras = PersistableBundle().apply { putString("jobId",jobId) }
        val info = JobInfo.Builder(osId,ComponentName(context,PluginTimerService::class.java)).setMinimumLatency(delay)
            .setPersisted(true).setExtras(extras).build()
        if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS) {
            documents(context).delete(jobId); error("SCHEDULER_UNAVAILABLE")
        }
        return mapOf("jobId" to jobId,"runAt" to Instant.ofEpochMilli(runAt).toString(),"state" to "scheduled")
    }

    @Synchronized
    fun read(context: Context,call: KernelCallContext,args: JsonValue.JObject): Map<String,Any?> {
        maintain(context)
        val app = context.applicationContext as OpenAndroidIntelligenceApplication
        return readStoredJob(app.pluginHost, documents(context), call, args)
    }

    internal fun readStoredJob(host: ProductionPluginHost, docs: EncryptedDocuments, call: KernelCallContext,
        args: JsonValue.JObject): Map<String, Any?> {
        val jobId = JsonFields.string(args,"jobId") ?: error("SCHEMA_INVALID")
        val doc = load(docs, jobId) ?: error("JOB_NOT_FOUND")
        val current = host.remoteBackgroundSubject(call)
        val stored = RemoteBackgroundSubject.decode(JsonFields.field(doc,"remoteSubject"))
        check(JsonFields.string(doc,"pluginId") == call.identity.pluginId && JsonFields.string(doc,"author") == call.identity.authorKeyFingerprint &&
            stored.principal == current.principal && stored.accountEpoch == current.accountEpoch) { "JOB_SCOPE_MISMATCH" }
        val state = JsonFields.string(doc, "state")
        val result = JsonFields.field(doc, "result")
        val metadata = mapOf("jobId" to jobId, "state" to state)
        if (state == "succeeded" && result != null) {
            val target = storedTarget(host, doc)
            val readScope = JsonFields.field(doc, "resultScope")?.let { StoredJobReadScope.decode(it) ?: return metadata }
            // 任务状态批准只覆盖元数据，已保存的正文仍受原查询和系统权限约束。
            if (stored.localGrantRevision != JsonFields.long(doc, "grantRevision") || target == null ||
                !host.permitsStoredJobResult(call, target, stored, readScope)) return metadata
        }
        return metadata + ("result" to result)
    }

    @Synchronized
    fun cancel(context: Context,call: KernelCallContext,args: JsonValue.JObject): Map<String,Any?> {
        read(context,call,args)
        val jobId = JsonFields.string(args,"jobId")!!
        val docs = documents(context)
        val doc = load(docs,jobId) ?: error("JOB_NOT_FOUND")
        if (JsonFields.string(doc,"state") !in pendingStates) error("JOB_ALREADY_EXECUTING")
        context.getSystemService(JobScheduler::class.java).cancel(JsonFields.int(doc,"osId")!!)
        save(docs,jobId,doc,"cancelled")
        return mapOf("jobId" to jobId,"state" to "cancelled")
    }

    /** 返回 true 时继续交由系统调度退避，适用于等待密钥或插件执行名额。 */
    @Synchronized
    fun run(context: Context,jobId: String): Boolean {
        val app = context.applicationContext as OpenAndroidIntelligenceApplication
        return runStoredJob(app.pluginHost, app.pairingGrants, ProductionRemoteBackgroundAuthority(context),
            documents(context), jobId, diagnostics = app.runtimeDiagnostics)
    }

    @Synchronized
    internal fun runStoredJob(host: ProductionPluginHost, grants: PairingGrantStateHolder, authority: RemoteBackgroundAuthority,
        docs: EncryptedDocuments, jobId: String, nowMillis: Long = System.currentTimeMillis(),
        diagnostics: RuntimeDiagnostics? = null): Boolean {
        if (Thread.currentThread().isInterrupted) return true
        val doc = load(docs,jobId) ?: return false
        // executing 已经越过持久栅栏；进程重启后只能报告未知，绝不能再次调用插件。
        if (JsonFields.string(doc,"state") == "executing") { save(docs,jobId,doc,"outcome_unknown",diagnostics = diagnostics); return false }
        if (JsonFields.string(doc,"state") !in pendingStates) return false
        if (invocationExpired(doc,nowMillis)) { save(docs,jobId,doc,"expired",diagnostics = diagnostics); return false }
        val subject = runCatching { RemoteBackgroundSubject.decode(JsonFields.field(doc,"remoteSubject")) }.getOrNull()
        val local = grants.state.value
        if (subject == null || subject.principal.accountId != JsonFields.string(doc,"accountId") ||
            subject.localGrantRevision != JsonFields.long(doc,"grantRevision") || local == null || local.revision != subject.localGrantRevision ||
            !local.asKernelGrant().backgroundSync) {
            save(docs,jobId,doc,"authorization_expired",diagnostics = diagnostics); return false
        }
        val initialAdmission = authority.revalidate(subject)
        // 凭据文件锁被系统抢占中断时，复核可能返回拒绝。先处理线程中断，保留原待执行任务。
        if (Thread.currentThread().isInterrupted) return true
        when (initialAdmission) {
            is RemoteBackgroundAdmission.Waiting -> {
                save(docs,jobId,doc,"authorization_unavailable",Json.of(mapOf("code" to initialAdmission.code)))
                return true
            }
            is RemoteBackgroundAdmission.Denied -> { save(docs,jobId,doc,"authorization_expired",diagnostics = diagnostics); return false }
            RemoteBackgroundAdmission.Ready -> Unit
        }
        val binding = RemoteBackgroundBinding(subject.principal,subject.accountEpoch,subject.localGrantRevision) {
            grants.state.value?.revision == subject.localGrantRevision && authority.revalidate(subject) == RemoteBackgroundAdmission.Ready
        }
        if (Thread.currentThread().isInterrupted) return true
        var retry = false
        fun checkPreDispatchInterrupt() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        }
        try {
            executeStoredInvocation(host,doc,jobId,binding,nowMillis,diagnostics) { state,result ->
                if (state == "executing" || state == "authorization_expired") checkPreDispatchInterrupt()
                val admission = if (state == "authorization_expired") {
                    authority.revalidate(subject).also { checkPreDispatchInterrupt() }
                } else null
                if (admission is RemoteBackgroundAdmission.Waiting) {
                    retry = true
                    save(docs,jobId,doc,"authorization_unavailable",Json.of(mapOf("code" to admission.code)))
                } else {
                    if (state == "scheduled") retry = true
                    save(docs,jobId,doc,state,result?.body,result?.scope,diagnostics)
                }
            }
        } catch (stopped: PluginInvocationInterruptedBeforeStart) {
            check(stopped.correlationId == jobId)
            // 内核确认本次未启动，允许恢复原待执行记录。清除中断只为完成持久化，随后恢复它。
            Thread.interrupted()
            try {
                if (JsonFields.string(load(docs, jobId), "state") == "executing") {
                    docs.write(jobId, Json.canonical(doc).encodeToByteArray())
                }
            } finally { Thread.currentThread().interrupt() }
            return true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return true
        }
        return retry
    }

    internal fun executeStoredInvocation(host: ProductionPluginHost,doc: JsonValue.JObject,jobId: String,
        binding: RemoteBackgroundBinding, nowMillis: Long = System.currentTimeMillis(),
        diagnostics: RuntimeDiagnostics? = null, checkpoint: (String, CompletedRead?) -> Unit) {
        if (invocationExpired(doc,nowMillis)) { checkpoint("expired",null); return }
        val target = storedTarget(host, doc)
        if (target == null) { checkpoint("target_unavailable",null); return }
        if (binding.principal.accountId != JsonFields.string(doc,"accountId") ||
            !host.backgroundInvocationAllowed(target,JsonFields.field(doc,"query")!!,binding)) {
            checkpoint("authorization_expired",null); return
        }
        var executionFenceAttempted = false
        val failure = runCatching {
            val initialScope = host.storedJobReadScope(target)
            val output = host.invokeBackground(target, JsonFields.field(doc, "query")!!, jobId, binding,
                onRuntimeDispatch = {
                    diagnostics?.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CAPABILITY_DISPATCHED, RuntimeLogCode.PLUGIN_INVOKE)
                }) {
                // 占到内核名额后写入加密检查点。此后系统重入或进程崩溃都不得重放。
                executionFenceAttempted = true
                checkpoint("executing", null)
            }
            if (!binding.isCurrent()) checkpoint("outcome_unknown",null)
            else {
                val result = initialScope?.takeIf { it == host.storedJobReadScope(target) }
                    ?.let { CompletedRead(Json.parse(output.decodeToString()), it) }
                checkpoint("succeeded", result)
            }
        }.exceptionOrNull() ?: return
        settleInvocationFailure(failure, jobId, executionFenceAttempted, checkpoint)
    }

    private fun settleInvocationFailure(failure: Throwable, jobId: String, executionFenceAttempted: Boolean,
        checkpoint: (String, CompletedRead?) -> Unit) {
        if (failure !is Exception) throw failure
        if (failure is CancellationException) {
            if (executionFenceAttempted) checkpoint("outcome_unknown", null)
            throw failure
        }
        if (failure is PluginInvocationInterruptedBeforeStart && failure.correlationId == jobId) throw failure
        // 文件锁可能把中断折叠进授权或文件错误。没有内核证明时，落盘以后保留保守终态。
        val interrupted = failure is InterruptedException || Thread.currentThread().isInterrupted
        if (interrupted && !executionFenceAttempted) throw InterruptedException()
        checkpoint(invocationFailureState(failure, executionFenceAttempted), null)
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun invocationFailureState(failure: Exception, executionFenceAttempted: Boolean): String {
        if (executionFenceAttempted) return "outcome_unknown"
        return when (failure) {
            is PluginInvocationSlotBusy -> {
                if (Log.isLoggable(TRACE, Log.DEBUG)) Log.d(TRACE, "PLUGIN_SLOT_BUSY_BEFORE_EXECUTION")
                "scheduled"
            }
            is CapabilityDenied -> "authorization_expired"
            else -> "outcome_unknown"
        }
    }

    private fun storedTarget(host: ProductionPluginHost, doc: JsonValue.JObject): VerifiedCapability? {
        val identity = PluginIdentity(JsonFields.string(doc, "pluginId") ?: return null,
            JsonFields.string(doc, "author") ?: return null, JsonFields.string(doc, "version") ?: return null)
        return host.entries(identity.pluginId).firstOrNull {
            it.identity == identity && it.id == JsonFields.string(doc, "capabilityId") &&
                it.version == JsonFields.string(doc, "capabilityVersion") && Json.sha256(it.schema) == JsonFields.string(doc, "schemaSha256")
        }
    }

    private fun requireReady(admission: RemoteBackgroundAdmission) {
        when (admission) {
            RemoteBackgroundAdmission.Ready -> Unit
            is RemoteBackgroundAdmission.Waiting -> throw CapabilityDenied(admission.code)
            is RemoteBackgroundAdmission.Denied -> throw CapabilityDenied(admission.code)
        }
    }
    private fun invocationExpired(doc: JsonValue.JObject,nowMillis: Long): Boolean = (JsonFields.long(doc,"expiresAt") ?: 0L) <= nowMillis
    private fun load(docs: EncryptedDocuments,id: String): JsonValue.JObject? =
        docs.read(id)?.let { JsonFields.obj(Json.parse(it.decodeToString())) ?: error("JOB_INVALID") }
    private fun save(docs: EncryptedDocuments,id: String,doc: JsonValue.JObject,state: String,result: JsonValue? = null,
        resultScope: StoredJobReadScope? = null, diagnostics: RuntimeDiagnostics? = null) {
        val fields = doc.fields.toMap().toMutableMap(); fields["state"] = JsonValue.JString(state)
        fields.remove("result")
        fields.remove("resultScope")
        if (state !in pendingStates && state != "executing") {
            fields["expiresAt"] = Json.of(System.currentTimeMillis()+RETENTION_MILLIS); fields.remove("query")
        }
        if (result != null) fields["result"] = result
        if (resultScope != null) fields["resultScope"] = resultScope.encode()
        docs.write(id,Json.canonical(JsonValue.JObject(fields.toList())).toByteArray())
        diagnostics?.recordScheduledResult(state)
    }

    // 只投影已经持久化的终态。等待授权和执行名额的任务由系统重试。
    private fun RuntimeDiagnostics.recordScheduledResult(state: String) {
        val (level, code) = when (state) {
            "succeeded" -> RuntimeLogLevel.INFO to RuntimeLogCode.SUCCESS
            "authorization_expired" -> RuntimeLogLevel.WARN to RuntimeLogCode.DENIED
            "expired" -> RuntimeLogLevel.WARN to RuntimeLogCode.TIMEOUT
            "target_unavailable" -> RuntimeLogLevel.WARN to RuntimeLogCode.FAILED
            "outcome_unknown" -> RuntimeLogLevel.WARN to RuntimeLogCode.UNKNOWN
            else -> return
        }
        record(level, RuntimeLogEvent.CAPABILITY_RESULT, code)
    }

    fun maintain(context: Context) = maintain(context, documents(context), RuntimeDiagnostics.from(context))

    @Synchronized
    internal fun maintain(
        context: Context,
        docs: EncryptedDocuments,
        diagnostics: RuntimeDiagnostics?,
        nowMillis: () -> Long = System::currentTimeMillis,
    ) {
        docs.keys().forEach { id ->
            val doc = load(docs, id) ?: return@forEach
            val state = JsonFields.string(doc, "state")
            if (state == "executing") {
                save(docs, id, doc, "outcome_unknown", diagnostics = diagnostics)
            } else if (invocationExpired(doc, nowMillis())) {
                val osId = JsonFields.int(doc, "osId") ?: return@forEach
                context.getSystemService(JobScheduler::class.java).cancel(osId)
                docs.delete(id)
                // 维护首次清理待执行的过期任务时，补记超时终态。
                if (state in pendingStates) diagnostics?.recordScheduledResult("expired")
            }
        }
    }
    fun eraseAccount(context: Context,account: String,pairing: String) = eraseMatching(context) {
        JsonFields.string(it,"accountId") == account && JsonFields.string(it,"pairingId") == pairing
    }
    fun erasePlugin(context: Context,pluginId: String) = eraseMatching(context) { JsonFields.string(it,"pluginId") == pluginId }
    @Synchronized
    private fun eraseMatching(context: Context,predicate: (JsonValue.JObject) -> Boolean) {
        val docs=documents(context)
        docs.keys().forEach { id -> val doc=load(docs,id) ?: return@forEach
            if (predicate(doc)) { context.getSystemService(JobScheduler::class.java).cancel(JsonFields.int(doc,"osId")!!); docs.delete(id) }
        }
    }
}

class PluginTimerService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("jobId") ?: return false
        if (jobs.containsKey(params.jobId)) return false
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                retry = runInterruptible(Dispatchers.IO) { PluginJobScheduler.run(this@PluginTimerService, id) }
            } finally {
                // 停止已交由系统处理，旧协程不得发送结束回执或清除新一轮登记。
                if (jobs[params.jobId] === coroutineContext.job) {
                    jobs.remove(params.jobId)
                    jobFinished(params, retry)
                }
            }
        }
        jobs[params.jobId] = task
        task.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        jobs.remove(params.jobId)?.cancel()
        // 系统停止与完成回调可能交错。下次只处理仍可执行的持久任务，已开始的任务依原有状态结算。
        return params.extras.getString("jobId") != null && params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP &&
            params.stopReason != JobParameters.STOP_REASON_USER
    }

    override fun onDestroy() {
        jobs.clear()
        scope.cancel()
        super.onDestroy()
    }
}
