package com.openandroidintelligence.mobile.plugins

import android.content.Context
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.facade.*
import com.openandroidintelligence.gateway.remote.rpc.closeRemoteConnectionResources
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.diagnostics.DiagnosticPhoneControlExecutor
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*

/** 真实手机装配：安装策略、已验证 WASM 和 Android 提供者仍由既有内核执行。 */
class RemotePhoneControlComposition(
    private val context: Context,
    scope: CoroutineScope,
    private val pluginHost: ProductionPluginHost,
    private val grants: PairingGrantStateHolder,
    private val confirmLocally: (suspend (String, String, String) -> Boolean)? = null,
    metadataKeyProvider: AesGcmKeyProvider? = null,
) : PhoneControlExecutor, AutoCloseable {
    private data class Connection(val binding: RemoteCapabilityBinding, val registration: AutoCloseable)

    /** 只清理实际参与本请求的窗口，服务重建后的新窗口由自己的请求负责。 */
    private inner class LocalConfirmation(private val request: PhoneExecutionContext) {
        var ui: PhoneLocalControlUi? = null
            private set

        suspend fun ask(capability: String, parameters: String): Boolean {
            request.requirePresentationCurrent()
            val requestId = request.scope.key.storageKey
            val owner = PhoneLocalControlUiRegistry.current
            ui = owner
            val allowed = if (confirmLocally != null) confirmLocally.invoke(requestId, capability, parameters)
            else (owner ?: fail("LOCAL_CONFIRMATION_UI_UNAVAILABLE"))
                .confirm(requestId, capability, parameters, request.requirePresentationCurrent)
            currentCoroutineContext().ensureActive()
            request.requirePresentationCurrent()
            return allowed
        }

        suspend fun finish() { ui?.finish(request.scope.key.storageKey) }
    }

    private val connections = ConcurrentHashMap<ControlAccessBinding, Connection>()
    private val activeRequests = ConcurrentHashMap<ControlRequestScope, Pair<String, Connection>>()
    private val nativeContexts = ConcurrentHashMap<ControlRequestScope, PhoneExecutionContext>()
    @Volatile private var stopped = false
    private val nativeKernel = NativePhoneControlKernel(grants, grants.authorization, { pluginHost.hostCapabilities },
        { pluginHost.phoneCapabilities }, pluginHost::nativePhonePolicy, { stopped || pluginHost.remoteEmergencyStopped() })
    private val pushKernel = NativePushDeliveryKernel(grants) { stopped || pluginHost.remoteEmergencyStopped() }
    private val metadataFile = File(context.noBackupFilesDir, "remote-control-metadata-v1.enc")
    private val metadataKeys = AndroidKeystoreOutboxKeyProvider("oai_remote_control_metadata_v1")
    private val ledger = ControlMetadataStore(AesGcmEncryptedBlobStore(FileEncryptedOutboxPersistence(metadataFile),
        metadataKeyProvider?.getOrCreate() ?: if (metadataFile.exists()) metadataKeys.existing() ?: error("CONTROL_LEDGER_KEY_UNAVAILABLE") else metadataKeys.getOrCreate()))
    private val executor = RuntimeDiagnostics.from(context)?.let { DiagnosticPhoneControlExecutor(this, it) } ?: this
    val bus = PhoneControlBus(scope, ledger, executor, PhoneFacadeStrings.from(context))
    val router = PhoneVirtualHostRouter(bus)
    private val stopObserver = PhoneLocalControlUiRegistry.observeEmergencyStop {
        stopPhone()
        pluginHost.emergencyStopFromPhone()
    }
    private val kernelStopObserver = pluginHost.observeEmergencyStop { if (it) stopPhone() }

    private fun stopPhone() {
        stopped = true
        grants.revokeTemporaryApprovals()
        NativePhoneScreenRegistry.current?.stop()
        bus.emergencyStop()
    }

    /** 只能由认证网络持有者注册；失去授权、断线和代际变更通过 current 即时拒绝。 */
    fun register(access: ControlAccessBinding, current: () -> Boolean): AutoCloseable {
        val binding = RemoteCapabilityBinding(access, current)
        val registration = grants.attachRemoteConnection(binding)
        val connection = Connection(binding, registration)
        check(connections.putIfAbsent(access, connection) == null) { "REMOTE_CONNECTION_ALREADY_REGISTERED" }
        return AutoCloseable { closeConnection(access, connection) }
    }

    private fun closeConnection(access: ControlAccessBinding, connection: Connection) {
        if (!connections.remove(access, connection)) return
        connection.binding.access.retirePresentation()
        closeRemoteConnectionResources(
            { connection.registration.close() },
            *activeRequests.filterValues { it.second === connection }.keys.map { request -> { cancel(request) } }.toTypedArray(),
            *nativeContexts.values.filter { it.access == access }.map { native -> { nativeKernel.cancel(native, connection.binding) } }.toTypedArray(),
            { bus.connectionClosed(access) },
        )
    }

    override fun capabilities(access: ControlAccessBinding): ControlValue.Object {
        connection(access)
        return value(Json.of(mapOf("inventory" to pluginHost.capabilitySnapshot().inventory,
            "inventoryComplete" to pluginHost.capabilitySnapshot().inventoryComplete,
            "nativeScreen" to mapOf("available" to (NativePhoneScreenRegistry.current != null && NativePhoneScreenRegistry.current?.availability() == null),
                "reason" to (NativePhoneScreenRegistry.current?.availability() ?: if (NativePhoneScreenRegistry.current == null) "SCREEN_PROVIDER_UNAVAILABLE" else null))))) as ControlValue.Object
    }

    override fun requireCurrentAccess(access: ControlAccessBinding) {
        if (connections[access]?.binding?.isCurrent() != true) fail("REMOTE_AUTHORIZATION_CHANGED")
    }

    override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
        val access = context.access
        val connection = connection(access)
        val confirmation = LocalConfirmation(context)
        if (operation is ControlOperation.Delivery) {
            val app=this.context.applicationContext as? com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
                ?: fail("PUSH_RUNTIME_UNAVAILABLE")
            val push=app.devicePush ?: fail("PUSH_RUNTIME_UNAVAILABLE")
            try {
                push.authorizeDelivery(context.access,operation,{ connection(context.access) },context.awaitingConfirmation) { parameters ->
                    confirmation.ask("push.bind_recipient", parameters)
                }
                val result=pushKernel.execute(connection.binding,{ push.deliveryPolicy(context.access,operation) },context.beforeDispatch) {
                    push.delivery(context.access,operation)
                }
                connection(context.access)
                return PhoneControlResult(value(result) as ControlValue.Object, requireContentAccess = { deliveryAccess ->
                    deliveryBinding(access, deliveryAccess)
                    push.requireDeliveryContent(deliveryAccess, operation)
                })
            } finally { confirmation.finish() }
        }

        if (operation is ControlOperation.DumpTree || operation is ControlOperation.Screen || operation == ControlOperation.CaptureSom)
            return executeNative(context, connection, operation, confirmation)
        val id = "remote-${UUID.randomUUID()}"
        activeRequests[context.scope] = id to connection
        try {
            val (entry, parameters) = resolve(operation)
            fun requireRunMode(background: Boolean) {
                if (background && !pluginHost.allowsRemoteBackground(entry, grants.currentKernelGrant(connection.binding.id))) {
                    fail("BACKGROUND_PERMISSION_REQUIRED")
                }
            }
            when (val decision = pluginHost.requestRemoteAuthorization(id, entry, parameters, connection.binding, context.parameterDigest)) {
                is CapabilityAuthorization.Denied -> fail(decision.code)
                is CapabilityAuthorization.Allowed -> Unit
                CapabilityAuthorization.AwaitingConfirmation -> {
                    // 后台许可不足时无需展示本机确认。
                    requireRunMode(isBackground())
                    context.awaitingConfirmation(true)
                    val accepted = confirmation.ask(entry.id, Json.canonical(parameters))
                    if (!accepted) fail("LOCAL_USER_REJECTED")
                    connection(context.access)
                    pluginHost.approveRemoteRequest(id, entry, parameters, connection.binding, context.parameterDigest)
                    context.awaitingConfirmation(false)
                }
            }
            currentCoroutineContext().ensureActive()
            fun revalidate() {
                connection(context.access)
                if (pluginHost.requestRemoteAuthorization(id, entry, parameters, connection.binding, context.parameterDigest) !is CapabilityAuthorization.Allowed)
                    fail("LOCAL_AUTHORIZATION_CHANGED")
                if (isBackground() && grants.currentKernelGrant(connection.binding.id)?.backgroundSync != true) fail("BACKGROUND_PERMISSION_REQUIRED")
            }
            revalidate()
            fun forDelivery(check: ((RemoteCapabilityBinding) -> Unit)?): ((ControlAccessBinding) -> Unit)? =
                check?.let {
                    { deliveryAccess ->
                        val binding = deliveryBinding(access, deliveryAccess)
                        try { it(binding) } catch (failure: CapabilityDenied) { fail(phonePermissionCode(failure)) }
                    }
                }
            val directContentCheck = pluginHost.remoteReadContentCheck(entry, connection.binding, ::isBackground)
            val jobMetadataCheck = pluginHost.remoteJobStatusMetadataCheck(entry, connection.binding, ::isBackground)
            val requireContentUnavailableAccess = forDelivery(jobMetadataCheck)
            val storedJobResultChecks = mutableListOf<(RemoteCapabilityBinding) -> Unit>()
            val output = runInterruptible(Dispatchers.IO) {
                pluginHost.invokeRemote(entry, parameters, id, connection.binding,
                    context.parameterDigest, ::isBackground, beforeSystemEffect = context.consumeSmsSendEffect,
                    beforeInvocation = context.beforeDispatch.takeUnless { entry.id == "org.openandroidintelligence.sms.send" },
                    recordStoredJobResultCheck = { storedJobResultChecks += it })
            }
            val result = Json.parse(output.decodeToString())
            revalidate()
            val contentChecks = listOfNotNull(directContentCheck, jobMetadataCheck) + storedJobResultChecks
            val requireContentAccess = if (contentChecks.isEmpty()) null else forDelivery { binding ->
                contentChecks.forEach { it(binding) }
            }
            return phonePluginResult(entry, result).copy(
                requireContentAccess = requireContentAccess,
                contentUnavailableResult = pluginHost.remoteJobStatusContentFallback(entry, result),
                requireContentUnavailableAccess = requireContentUnavailableAccess,
            )
        } catch (failure: CapabilityDenied) {
            // 只公开可由本机处理的固定错误码，原语参数和插件异常正文不进入回执。
            fail(phonePermissionCode(failure))
        } catch (_: ProviderRejected) { fail("PROVIDER_UNAVAILABLE") }
          catch (_: BudgetExceeded) { fail("PLUGIN_BUDGET_EXCEEDED") }
          catch (_: com.openandroidintelligence.plugin.wasm.BudgetExceeded) { fail("PLUGIN_BUDGET_EXCEEDED") }
          catch (_: com.openandroidintelligence.plugin.wasm.PluginRejected) { fail("PLUGIN_RUNTIME_REJECTED") }
        finally {
            activeRequests.remove(context.scope)
            try { pluginHost.finishRemoteRequest(id, connection.binding) }
            finally { confirmation.finish() }
        }
    }

    private fun resolve(operation: ControlOperation): Pair<VerifiedCapability, JsonValue> {
        val call = operation as? ControlOperation.PluginInvoke ?: fail("CONTROL_OPERATION_UNSUPPORTED")
        if (call.method != call.capabilityId.substringBefore('@').substringAfterLast('.')) fail("CONTROL_METHOD_MISMATCH")
        val parameters = controlJsonLocal(call.params)
        val entry = pluginHost.entries(call.pluginId).singleOrNull { it.key == call.capabilityId } ?: fail("CAPABILITY_UNAVAILABLE")
        if (entry.primitives.any { it.startsWith("kernel.screen.") }) fail("SCREEN_NATIVE_OPERATION_REQUIRED")
        if (!pluginHost.isEnabled(call.pluginId)) fail("PLUGIN_DISABLED")
        if (!CapabilitySchemaValidator.accepts(entry.schema, parameters)) fail("SCHEMA_INVALID")
        return entry to parameters
    }

    override fun cancel(scope: ControlRequestScope) {
        nativeContexts[scope]?.let { context -> connections[context.access]?.let { nativeKernel.cancel(context, it.binding) } }
        activeRequests[scope]?.let { (id, connection) ->
            pluginHost.cancelRemoteRequest(id, connection.binding)
        }
    }
    private suspend fun executeNative(context: PhoneExecutionContext, connection: Connection, operation: ControlOperation,
        confirmation: LocalConfirmation): PhoneControlResult {
        nativeContexts[context.scope] = context
        try {
            when (val decision = nativeKernel.evaluate(context, connection.binding, operation)) {
                is CapabilityAuthorization.Denied -> fail(decision.code)
                is CapabilityAuthorization.Allowed -> Unit
                CapabilityAuthorization.AwaitingConfirmation -> {
                    context.awaitingConfirmation(true)
                    if (!confirmation.ask(operation.wireName, "")) fail("LOCAL_USER_REJECTED")
                    nativeKernel.approve(context, connection.binding, operation)
                    context.awaitingConfirmation(false)
                }
            }
            return nativeKernel.execute(context, connection.binding, operation, confirmation.ui) { access -> connection(access).binding }
        } finally {
            nativeContexts.remove(context.scope)
            try { nativeKernel.finish(context, connection.binding) }
            finally { confirmation.finish() }
        }
    }
    private fun deliveryBinding(owner: ControlAccessBinding, access: ControlAccessBinding): RemoteCapabilityBinding {
        if (owner.principal != access.principal || owner.authorizationEpoch != access.authorizationEpoch) {
            fail("REMOTE_AUTHORIZATION_CHANGED")
        }
        return connection(access).binding
    }
    private fun connection(access: ControlAccessBinding) = connections[access]?.takeIf { !stopped && it.binding.isCurrent() } ?: fail("REMOTE_AUTHORIZATION_CHANGED")
    private fun isBackground(): Boolean = context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false ||
        !androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    override fun close() = closeRemoteConnectionResources(
        { stopObserver.close() }, { kernelStopObserver.close() },
        *connections.map { (access, connection) -> { closeConnection(access, connection) } }.toTypedArray(),
    )
    private fun fail(code: String): Nothing = throw ControlRequestException(code)
}

private val phonePermissionErrors = setOf(
    "NOTIFICATION_ACCESS_REQUIRED", "NOTIFICATION_LISTENER_UNAVAILABLE", "LOCAL_POLICY_CORRUPTED", "LOCAL_GRANT_REQUIRED",
    "FIELD_ACCESS_NOT_GRANTED", "PACKAGE_NOT_ALLOWED", "POLICY_REVISION_STALE", "AUTHORIZATION_REVISION_STALE",
    "BACKGROUND_PERMISSION_REQUIRED", "REMOTE_BACKGROUND_AUTHORIZATION_CHANGED", "READ_SMS_REQUIRED", "SEND_SMS_REQUIRED",
    "READ_CALL_LOG_REQUIRED", "SMS_SUBSCRIPTION_REQUIRED", "SMS_SUBSCRIPTION_CHANGED", "SMS_SUBSCRIPTION_UNAVAILABLE",
)

private fun phonePermissionCode(failure: CapabilityDenied): String =
    failure.primitive.takeIf { it in phonePermissionErrors || it == "LOCAL_AUTHORIZATION_CHANGED" ||
        it == "REMOTE_AUTHORIZATION_CHANGED" || it == "PROVIDER_UNAVAILABLE" }
        ?: "CAPABILITY_DENIED"

/** 仅已验证短信发送能力的未知结果可升级为控制未知终态；读取和其他插件保持原语义。 */
internal fun phonePluginResult(entry: VerifiedCapability, result: JsonValue): PhoneControlResult {
    val smsUnknown = entry.identity.pluginId == SMS_PLUGIN_ID &&
        entry.id == "org.openandroidintelligence.sms.send" && entry.primitives == setOf("kernel.sms.send") &&
        JsonFields.string(JsonFields.obj(result), "status") == "outcome_unknown"
    return PhoneControlResult(
        (value(result) as? ControlValue.Object) ?: ControlValue.Object(mapOf("value" to value(result))),
        completion = if (smsUnknown) PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN else PhoneControlCompletion.SUCCEEDED,
    )
}

private fun value(value: JsonValue): ControlValue = when (value) {
    JsonValue.JNull -> ControlValue.Null
    is JsonValue.JBool -> ControlValue.Boolean(value.value)
    is JsonValue.JNumber -> ControlValue.Number(value.raw)
    is JsonValue.JString -> ControlValue.Text(value.value)
    is JsonValue.JArray -> ControlValue.Array(value.items.map(::value))
    is JsonValue.JObject -> ControlValue.Object(value.fields.associate { it.first to value(it.second) })
}
private fun controlJsonLocal(value: ControlValue): JsonValue = when (value) {
    ControlValue.Null -> JsonValue.JNull
    is ControlValue.Boolean -> JsonValue.JBool(value.value)
    is ControlValue.Number -> JsonValue.JNumber(value.value)
    is ControlValue.Text -> JsonValue.JString(value.value)
    is ControlValue.Array -> JsonValue.JArray(value.values.map(::controlJsonLocal))
    is ControlValue.Object -> JsonValue.JObject(value.values.map { it.key to controlJsonLocal(it.value) })
}
