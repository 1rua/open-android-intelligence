package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.AgentCommandResult
import com.openandroidintelligence.conversation.ports.AgentCommandResultKind
import com.openandroidintelligence.conversation.ports.ConversationScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 命令回执只供当前页面临时展示，不写入助手历史或加密镜像。 */
internal sealed class CommandFeedback(val command: String) {
    class Completed(command: String, val result: AgentCommandResult) : CommandFeedback(command)
    class Failed(command: String, val code: String) : CommandFeedback(command)
}

// 在线替换通道也属于新连接，旧通道发回的状态不能更新当前输入框。
internal fun WorkbenchSession.onCommandConnectionChanged(online: Boolean) {
    commandConnectionRevision++
    commandFeedback.update { (it as? CommandFeedback.Failed)?.takeIf { failure -> failure.code == "COMMAND_OUTCOME_UNKNOWN" } }
    onCommandCatalogConnectivityChanged(online)
}

// 只有明确点击发送才复用首发创建流程，查询目录的参考会话不接收操作。
internal fun WorkbenchSession.executeRemoteCommand(state: WorkbenchUiState) {
    val epoch = state.timelineRequestEpoch
    val thread = state.activeThreadId
    if (commandPending(epoch, thread)) return
    val command = state.draft.trimStart().takeWhile { !it.isWhitespace() }
    commandError(state)?.let { code ->
        commandFeedback.value = CommandFeedback.Failed(command, code)
        return
    }
    val source = scopeFactory()
    val connection = commandConnectionRevision
    pendingCommands[epoch] = thread
    val key = "command:$epoch"
    activeWork.begin(key, thread)
    val creation = if (thread == null) reserveCommandDraft(state) else null
    workScope.launch {
        val response = try {
            timelineLoadResult {
                val id = thread ?: bindCommand(key, epoch, source, requireNotNull(creation))
                if (!isCurrentTarget(source, epoch) || id != activeThreadId) return@launch
                if (!remoteConversationOnline || connection != commandConnectionRevision) {
                    throw DraftDispatchNotSent("AGENT_OFFLINE")
                }
                catalogRepository.execute(id, state.draft)
            }
        } finally {
            pendingCommands.remove(epoch)
            activeWork.finishSubmission(key, null)
        }
        if (!isCurrentTarget(source, epoch)) return@launch
        response.onSuccess { result -> completeCommand(state, command, result, connection) }
            .onFailure { cause -> failCommand(state, command, cause, connection) }
    }
}

private fun WorkbenchSession.commandPending(epoch: Long, thread: String?) =
    epoch in pendingCommands || (thread != null && thread in pendingCommands.values)

private fun WorkbenchSession.isCurrentTarget(source: ConversationScope, epoch: Long) =
    !retiring && !closed && scopeFactory() == source && threadEpoch == epoch

// 参数或能力不匹配时留在原稿，也不忽略仍在导入的附件。
private fun WorkbenchSession.commandError(state: WorkbenchUiState): String? = when {
    !remoteConversationOnline -> "AGENT_OFFLINE"
    state.composerAttachments.isNotEmpty() || !isAssistantHandoffReady() -> "COMMAND_ATTACHMENTS_UNSUPPORTED"
    else -> catalogRepository.commandError(state.draft)
}

private class CommandDraft(
    val submission: DraftSubmission,
    val creation: Deferred<Result<String>>,
)

private fun WorkbenchSession.reserveCommandDraft(state: WorkbenchUiState): CommandDraft {
    val prior = failedSubmission?.takeIf { it.ownsActiveContext(null, threadEpoch) }
    val original = prior?.takeIf { it.text == state.draft && it.attachmentIds.isEmpty() }?.copy(revision = draftRevision)
        ?: DraftSubmission(state.draft, emptyList(), draftRevision, null, creationClientId = prior?.creationClientId)
    // 和普通首发共用创建号、预选与原稿保存流程。切页时由同一提交身份接管恢复。
    val frozen = freezePendingDraft(original, null, state.generation)
    failedSubmission = frozen
    val creation = bootstrapConversationForFirstMessage(null, creationClientId = frozen.creationClientId)
    update { it }
    return CommandDraft(frozen, creation)
}

private suspend fun WorkbenchSession.bindCommand(
    key: String, epoch: Long, source: ConversationScope, command: CommandDraft,
): String {
    val original = command.submission
    val id = command.creation.await().onFailure { cause ->
        if (scopeFactory() == source && threadEpoch != epoch) {
            releaseDetachedDraft(original)
            saveFailedDraftCreation(original, emptyMap(), cause)
            update { it }
        }
    }.getOrThrow()
    pendingCommands[epoch] = id
    activeWork.accepted(key, id, null)
    if (scopeFactory() == source) finishCommandCreation(original, epoch, id)
    // 首发命令不产生普通消息的检查点，单独保存创建回执。
    flushPendingPersistence()
    return id
}

// 创建时切走就把未执行的原稿交给刚建好的会话，不覆盖新页或同会话的新输入。
private fun WorkbenchSession.finishCommandCreation(original: DraftSubmission, epoch: Long, id: String) {
    if (failedSubmission?.clientMessageId == original.clientMessageId) failedSubmission = null
    if (threadEpoch != epoch) {
        releaseDetachedDraft(original)
        if (activeThreadId != id && id !in deletedThreads) {
            composerDrafts.putIfAbsent(id, SavedComposerDraft(id, original.text, original.revision, emptyList()))
        }
        failedDraftCreations.remove(original.clientMessageId)
    }
    update { it }
}

private fun WorkbenchSession.releaseDetachedDraft(original: DraftSubmission) {
    if (composerDrafts[null]?.failedText?.clientMessageId == original.clientMessageId) composerDrafts.remove(null)
}

private fun WorkbenchSession.failCommand(
    state: WorkbenchUiState, command: String, cause: Throwable, connection: Long,
) {
    val code = errorCodeOf(cause)
    // 换线后只保留原会话未确认写入的核实提醒，不用旧连接的拒绝更新当前目录。
    if (connection != commandConnectionRevision) {
        if (code == "COMMAND_OUTCOME_UNKNOWN") commandFeedback.value = CommandFeedback.Failed(command, code)
        return
    }
    commandFeedback.value = CommandFeedback.Failed(command, code)
    // 载体确认本连接缺少能力后，及时从菜单撤掉相应入口。
    if (catalogRepository.commandError(state.draft) == "COMMAND_UNSUPPORTED") loadCatalog()
}

// 只有待处理命令仍在原会话的输入框内，确认后才清空它。
private fun WorkbenchSession.completeCommand(
    state: WorkbenchUiState, command: String, result: AgentCommandResult, connection: Long,
) {
    if (connection != commandConnectionRevision) return
    commandFeedback.value = CommandFeedback.Completed(command, result)
    if (result.kind == AgentCommandResultKind.FORK) refreshThreads()
    if (state.draftVersion != mutableState.value.draftVersion) return
    selectedDraftCommands.remove(state.activeThreadId)
    draftRevision++
    update { it.copy(draft = "") }
}
