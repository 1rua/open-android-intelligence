package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 比对主工作台实际发布的会话。工作区及会话标识只在内存中用于比较。 */
internal class RemoteMainSessionDiagnostics(
    private val diagnostics: RuntimeDiagnostics,
    private val currentAccount: (ConversationScope) -> RemoteActiveAccount?,
) {
    private data class PublishedSession(val scope: ConversationScope, val threadId: String) {
        fun belongsToAccount(other: ConversationScope): Boolean =
            scope.profileId == other.profileId && scope.accountId == other.accountId
    }

    private val lock = Any()
    private var observer: Job? = null
    private var published: PublishedSession? = null

    fun observe(scope: CoroutineScope, handles: PreparedWorkspaceHandles) {
        val local = handles.local
        val account = currentAccount(local.scope) ?: return
        val observation = SupervisorJob(local.owner)
        val previous = synchronized(lock) { observer.also { observer = observation } }
        previous?.cancel()
        // 挂载时同步读取首个已发布会话，即使外层正在运行无调度协程，也在返回前完成比较和入队。
        scope.launch(observation + Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            handles.controller.state.map { it.activeThreadId }.distinctUntilChanged().collect { threadId ->
                synchronized(lock) {
                    if (observer === observation && observation.isActive && currentAccount(local.scope) == account) {
                        recordSelection(local.scope, threadId)
                    }
                }
            }
        }
    }

    fun retire(clearSelection: Boolean = false) {
        val previous = synchronized(lock) {
            if (clearSelection) published = null
            observer.also { observer = null }
        }
        // 交接过程中的拆卸不清除上次会话，实际发布空工作台或退出账号时才清除。
        previous?.cancel()
    }

    private fun recordSelection(scope: ConversationScope, threadId: String?) {
        val before = published
        val after = threadId?.let { PublishedSession(scope, it) }
        published = after
        if (after != null && after != before) diagnostics.sessionSelected(replacing = before?.belongsToAccount(scope) == true)
    }
}

/** 挂载时可能先恢复旧检查点，再同步打开明确选中的会话；只观察这次挂载的最终会话。 */
internal fun RemoteMainSessionDiagnostics?.applyPublishedWorkspaceSelection(
    scope: CoroutineScope,
    handles: PreparedWorkspaceHandles,
    initialThreadId: String?,
) {
    try {
        initialThreadId?.let(handles.controller::openThread)
    } finally {
        this?.observe(scope, handles)
    }
}
