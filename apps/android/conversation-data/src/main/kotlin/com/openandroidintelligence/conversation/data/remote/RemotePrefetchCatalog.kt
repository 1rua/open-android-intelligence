package com.openandroidintelligence.conversation.data.remote

import android.util.Log
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 复用各载体的目录形状，Harness 的全局会话列表在一批内只读取一次。 */
class RemotePrefetchCatalog(private val carrier: RemoteSessionCarrier) {
    private var harnessRows: Map<String, RemoteSessionRow>? = null

    suspend fun workspaces(): List<RemoteWorkspace> = carrier.workspaces()

    suspend fun sessions(workspace: RemoteWorkspace, cursor: String?): RemoteSessionPage = when (carrier) {
        is HarnessSessionCarrier -> harnessSessions(workspace, cursor)
        is AcpSessionCarrier -> acpSessions(carrier, workspace, cursor)
        else -> carrier.sessions(workspace, PageRequest(cursor, PAGE_SIZE))
    }

    private suspend fun harnessSessions(workspace: RemoteWorkspace, cursor: String?): RemoteSessionPage {
        val members = workspace.sessionIds ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
        val rows = harnessRows ?: readHarnessRows().also { harnessRows = it }
        return RemoteSessionPage(members.mapNotNull(rows::get).sortedByDescending(RemoteSessionRow::updatedAt)).slice(cursor)
    }

    private suspend fun readHarnessRows(): Map<String, RemoteSessionRow> {
        val wire = RemoteCarrierWire(carrier.channel, "harness.remote")
        val request = obj("endpoint" to "session/list", "payload" to obj("args" to obj("_request" to obj())))
        val rows = wire.call(request).unwrapResult().unwrapResult().requiredArray("items")
        return rows.filter { it.text("parentSessionId") == null && it.text("origin") != "subagent" }.associate { row ->
            val id = row.requiredText("sessionId")
            id to RemoteSessionRow(id, ContextInjectionFilter.sanitizeTitleText(row.text("title")),
                millis(row, "createdAt"), millis(row, "updatedAt"), row.flag("archived") == true)
        }
    }

    private suspend fun acpSessions(carrier: AcpSessionCarrier, workspace: RemoteWorkspace, cursor: String?): RemoteSessionPage {
        // 固定 Host 的会话工具与目录偏移一起发布，旧 Host 会拒绝偏移参数。
        if (ACP_SESSION_TOOLS in carrier.channel.capabilities) return carrier.prefetchDirectoryPage(workspace, cursor, PAGE_SIZE)
        val rows = acpRows.getOrPut(workspace.endpoint.key.workspaceId) {
            carrier.prefetchSessions(workspace).sortedByDescending(RemoteSessionRow::updatedAt).also {
                if (it.size == 100) Log.i("HistoryPrefetch", "HISTORY_PREFETCH_ACP_DIRECTORY_LIMIT")
            }
        }
        return RemoteSessionPage(rows).slice(cursor)
    }

    private val acpRows = mutableMapOf<String, List<RemoteSessionRow>>()

    private fun RemoteSessionPage.slice(cursor: String?): RemoteSessionPage {
        val start = cursor?.toIntOrNull() ?: 0
        if (start < 0 || start > items.size) throw RemoteSessionException("CURSOR_EXPIRED")
        val end = (start + PAGE_SIZE).coerceAtMost(items.size)
        return RemoteSessionPage(items.subList(start, end), end.takeIf { it < items.size }?.toString())
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val ACP_SESSION_TOOLS = "agent.acp.session.tools.v1"
    }
}
