package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 一条已认证连接的不可变归属；切换目标必须创建新连接或代际。 */
data class RemoteRpcConnectionScope(
    val origin: String,
    val accountId: String,
    val hostDeviceId: String,
    val clientDeviceId: String,
    val connectionId: String,
    val generation: Long,
) {
    init {
        require(listOf(origin, accountId, hostDeviceId, clientDeviceId, connectionId).all { it.isNotBlank() })
        require(generation > 0)
    }
}

data class RemoteRpcEvent(val event: String, val data: JsonValue)

/** 原始 Remote RPC；各后端适配器自行管理其真实 stream.open/close 语义。 */
interface RemoteRpcChannel {
    val scope: RemoteRpcConnectionScope
    val capabilities: Set<String>
    val workspaceTypes: List<JsonValue.JObject> get() = emptyList()
    val events: Flow<RemoteRpcEvent>

    /** 异步发送实现必须在真正取得发送权时执行当前调用的发送守卫。 */
    val guardsTransportSend: Boolean get() = false

    /** 当前数据隧道实际使用的底层传输路由，旧测试桩或尚未选路时为 null。 */
    val activeTransport: StateFlow<RemoteTransportType?> get() = EmptyActiveTransport

    suspend fun invoke(
        method: String,
        params: JsonValue.JObject,
        requestId: String = UUID.randomUUID().toString(),
        timeoutMs: Long = 30_000,
    ): JsonValue

    /** 关闭后旧请求与旧事件立即失效，未知写入不得迁移或重发到新连接。 */
    suspend fun close()
}

/** Host 入站只接受来自认证通道的连接身份，不能从业务 JSON 自报身份。 */
interface RemoteRpcHostHandler {
    suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue
    fun events(scope: RemoteRpcConnectionScope): Flow<RemoteRpcEvent>

    /** 结束受事件采集故障影响的订阅，保留连接供后续重新订阅。 */
    suspend fun failEventStreams(scope: RemoteRpcConnectionScope, emitFailure: suspend (RemoteRpcEvent) -> Unit) {}

    /** 真实连接终止通知；取消单个事件订阅不会触发，且只清理指定连接代际。 */
    fun connectionClosed(scope: RemoteRpcConnectionScope) {}
}

enum class RemoteDeliveryOutcome { NOT_SENT, REJECTED, UNKNOWN }
enum class RemoteRpcFailureOrigin { REMOTE, LOCAL_TRANSPORT, LOCAL }

/** 仅来自认证 RPC 对端的错误字段，与用于日志和控制分支的分类码分开。 */
class RemoteRpcDiagnostic(val wireCode: String, val fields: JsonValue.JObject)

class RemoteRpcException(
    val code: String,
    val deliveryOutcome: RemoteDeliveryOutcome = RemoteDeliveryOutcome.REJECTED,
    val origin: RemoteRpcFailureOrigin = RemoteRpcFailureOrigin.LOCAL,
    val diagnostic: RemoteRpcDiagnostic? = null,
    /** 本地 HTTP 传输超时标记，用于诊断并保留原有业务错误码。 */
    val localTransportTimedOut: Boolean = false,
) : IllegalStateException(code), ConfirmedUnsentFailure {
    override val confirmedNotDelivered: Boolean get() = deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT
}
