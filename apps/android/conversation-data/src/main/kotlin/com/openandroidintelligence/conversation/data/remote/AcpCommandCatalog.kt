package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 同一原生会话的查询和历史可以乱序完成。每种来源仅用较新的非空快照替换自身。 */
internal class AcpCommandCatalog {
    private val sequence = AtomicLong()
    private var queryOrder = 0L
    private var historyOrder = 0L
    private var queried = RemoteCommandCatalog.empty
    private var historical = RemoteCommandCatalog.empty
    private val merged = MutableStateFlow(RemoteCommandCatalog.empty)
    val snapshots = merged.asStateFlow()

    fun beginRead(): Long = sequence.incrementAndGet()

    @Synchronized
    fun recordQuery(order: Long, value: JsonValue): AgentCommandCatalog {
        val catalog = RemoteCommandCatalog.decode(value)
        if (order > queryOrder && catalog.commands.isNotEmpty()) {
            queried = RemoteCommandCatalog.withPreviousSkills(catalog, queried, value)
            queryOrder = order
            merged.value = RemoteCommandCatalog.merge(queried, historical)
        }
        return merged.value
    }

    @Synchronized
    fun recordHistory(order: Long, value: JsonValue) {
        if (order <= historyOrder) return
        // 命令是可选元数据，异常条目不能破坏历史正文。
        val catalog = try {
            RemoteCommandCatalog.decodeIfPresent(value) ?: return
        } catch (failure: RemoteSessionException) {
            GatewayLog.protocolEvidence("command.history", mapOf("code" to failure.code))
            return
        }
        if (catalog.commands.isEmpty()) return
        historical = catalog
        historyOrder = order
        merged.value = RemoteCommandCatalog.merge(queried, historical)
    }
}
