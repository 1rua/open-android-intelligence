package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** 仅测试进程的 stdin/stdout 桥：运行真实门面和总线，平台采集器由隔离提供者替代。 */
object PhoneVirtualHostProbe {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val rows = linkedMapOf<String, ControlRequestMetadata>()
        val ledger = object : ControlMetadataLedger {
            @Synchronized override fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T {
                val next = rows.toMutableMap(); val result = change(next); rows.clear(); rows.putAll(next); return result
            }
        }
        val executor = object : PhoneControlExecutor {
            override fun requireCurrentAccess(access: ControlAccessBinding) {
                check(access.principal.accountId == "isolated-account")
            }
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                if (operation is ControlOperation.DumpTree && operation.query.text == "local-approval-probe") {
                    context.awaitingConfirmation(true)
                    awaitCancellation()
                }
                context.beforeDispatch()
                if (operation is ControlOperation.DumpTree && operation.query.text == "oversized-receipt-probe") {
                    return PhoneControlResult(ControlValue.Object(mapOf(
                        "snapshotId" to ControlValue.Text("probe-oversized-snapshot"),
                        "payload" to ControlValue.Text("x".repeat(20_000)),
                    )))
                }
                if (operation is ControlOperation.PluginInvoke &&
                    operation.pluginId == "org.openandroidintelligence.probe" &&
                    operation.capabilityId == "org.openandroidintelligence.probe.receipt@1.0.0" &&
                    operation.method == "oversized") {
                    val repeat = ((operation.params.values["repeat"] as? ControlValue.Number)?.value?.toIntOrNull() ?: 18_000)
                        .coerceIn(1, 64_000)
                    return PhoneControlResult(ControlValue.Object(mapOf(
                        "snapshotId" to ControlValue.Text("probe-oversized"),
                        "payload" to ControlValue.Text("x".repeat(repeat)),
                    )))
                }
                return PhoneControlResult(ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("probe-snapshot"),
                    "nodes" to ControlValue.Array(emptyList()))),
                    listOf(ControlArtifact("probe-artifact", "application/json", "probe-version", "手机隔离探针".toByteArray())))
            }
            override fun cancel(scope: ControlRequestScope) {}
            override fun capabilities(access: ControlAccessBinding) = ControlValue.Object(emptyMap())
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val router = PhoneVirtualHostRouter(PhoneControlBus(scope, ledger, executor, phoneFacadeTestStrings))
        val access = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://probe.invalid"), "isolated-account", "probe-controller",
            "probe-phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "probe-connection", 1)
        val rpcScope = RemoteRpcConnectionScope("https://probe.invalid", "isolated-account", "probe-phone", "probe-controller", "probe-connection", 1)
        val handler = PhoneRemoteRpcHostHandler(scope, router) { access }
        val outputLock = Any()
        fun write(value: JsonValue) = synchronized(outputLock) { println(Json.canonical(value)) }
        val events = scope.launch(start = CoroutineStart.UNDISPATCHED) { handler.events(rpcScope).collect {
            write(Json.of(mapOf("event" to it.event, "data" to it.data)))
        } }
        try {
            generateSequence(::readLine).forEach { line ->
                val request = JsonFields.obj(Json.parse(line)) ?: error("PROBE_INVALID")
                val method = JsonFields.string(request, "method") ?: error("PROBE_INVALID")
                val params = JsonFields.field(request, "params") ?: Json.of(emptyMap<String, Any>())
                val result = com.openandroidintelligence.gateway.remote.rpc.remoteOperation {
                    handler.invoke(rpcScope, method, params as? JsonValue.JObject ?: error("PROBE_FAILURE"))
                }.getOrElse { failure ->
                    val code = (failure as? ControlRequestException)?.code ?: "PROBE_FAILURE"
                    Json.of(mapOf("ok" to false, "error" to mapOf("code" to code)))
                }
                write(Json.of(mapOf("response" to result)))
            }
        } finally { events.cancel(); handler.close(); scope.cancel() }
    }
}
