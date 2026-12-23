package com.openandroidintelligence.assistant

import kotlinx.coroutines.flow.MutableStateFlow

/** 在每个桥接实例内合并主进程回显、发送回执和本地编辑，跟随会话身份切换。 */
internal class AssistantSessionProjection(
    private val current: MutableStateFlow<AssistantState>,
    private val clearPendingScreenImports: () -> Unit,
    private val queueDraft: (String) -> Boolean,
) {
    /** 状态帧暂时没有会话身份时，仍用上一个已知身份隔离本地编辑。 */
    var lastKnownSessionId: String? = null
        private set
    private var localDraft: String? = null
    private var lastEchoedDraft: String? = null
    private var draftRevision = 0L
    private data class PendingSend(val sessionId: String, val requestId: String, val draftRevision: Long)
    private var pendingSend: PendingSend? = null
    private var handoffAdvisory: String? = null
    private var advisoryBeforeHandoff: String? = null

    val waitingForReceipt: Boolean get() = pendingSend != null

    fun stageDraft(text: String, edited: Boolean = false) {
        if (edited) draftRevision++
        localDraft = text
    }

    fun beginSend(sessionId: String, requestId: String) {
        pendingSend = PendingSend(sessionId, requestId, draftRevision)
    }

    fun releasePendingSend() {
        pendingSend = null
    }

    fun clearSessionEdits(forgetSession: Boolean = false) {
        clearPendingScreenImports()
        pendingSend = null
        localDraft = null
        lastEchoedDraft = null
        if (forgetSession) lastKnownSessionId = null
    }

    fun disconnect(message: String) {
        pendingSend = null
        // 保留上一帧的草稿与外观，只把连接轴置为不可用：界面据此显示明确引导。
        current.value = current.value.copy(
            bridgeAvailable = false,
            connected = false,
            sessionReady = false,
            account = null,
            sessionId = null,
            activeThread = null,
            timeline = emptyList(),
            timelineTruncated = false,
            reading = null,
            readingIncompleteKeys = emptySet(),
            readingIncompleteThoughtKeys = emptySet(),
            turnFileChangesByGeneration = emptyMap(),
            canRetryTimeline = false,
            questionNavigationEpoch = null,
            agentQuestions = emptyList(),
            agentQuestionsTruncated = false,
            bridgeContentOmitted = false,
            bridgeComposerOmitted = false,
            draftReplayPending = localDraft != null || lastEchoedDraft != null,
            acceptedSendRequestId = null,
            notice = message,
        )
    }

    fun setAdvisory(message: String?, handoff: Boolean = false) {
        if (handoff) {
            if (handoffAdvisory == null) advisoryBeforeHandoff = current.value.advisory
            handoffAdvisory = message
            current.value = current.value.copy(advisory = message)
            return
        }
        val restored = if (current.value.advisory == handoffAdvisory) advisoryBeforeHandoff else null
        handoffAdvisory = null
        advisoryBeforeHandoff = null
        current.value = current.value.copy(advisory = message ?: restored)
    }

    fun applySessionState(parsed: AssistantState, bridgeTokenChanged: Boolean) {
        val previous = current.value
        val sessionId = parsed.sessionId?.takeIf(String::isNotBlank)
        val sessionUnavailable = sessionId == null && lastKnownSessionId != null
        val sessionReady = sessionId != null && parsed.sessionReady
        val sessionChanged = updateIdentity(previous, sessionId, sessionReady)
        // 精简帧可能只省略附件，保留的非空草稿仍可确认回显。
        val hasDraftProjection = sessionReady && (!parsed.bridgeComposerOmitted || parsed.draft.isNotEmpty())
        val accepted = acceptReceipt(parsed, sessionId)
        val recovered = isRecovery(previous, sessionId, sessionReady, parsed.connected)
        val draftReplayPending = syncDraft(
            parsed, accepted, hasDraftProjection, previous.draftReplayPending || recovered || bridgeTokenChanged,
        )
        val projection = projectSession(parsed, previous, sessionId, sessionUnavailable, accepted != null)
        publish(projection, previous, sessionChanged, sessionUnavailable, recovered, draftReplayPending, accepted)
        replayDraft(hasDraftProjection && parsed.connected, draftReplayPending)
    }

    private fun updateIdentity(previous: AssistantState, sessionId: String?, ready: Boolean): Boolean {
        val sessionChanged = sessionId != null && lastKnownSessionId != null && sessionId != lastKnownSessionId
        if (sessionChanged) {
            clearSessionEdits()
        } else if (!ready && canRememberDraft(previous)) {
            // 已回显的草稿也可能先于工作区被清空，仅在原令牌恢复且主进程草稿为空时补回。
            lastEchoedDraft = previous.draft.takeIf(String::isNotEmpty)
        }
        if (sessionId != null) lastKnownSessionId = sessionId
        return sessionChanged
    }

    private fun canRememberDraft(previous: AssistantState): Boolean =
        previous.sessionId != null && previous.sessionReady && localDraft == null &&
            (!previous.bridgeComposerOmitted || previous.draft.isNotEmpty())

    private fun acceptReceipt(parsed: AssistantState, sessionId: String?): PendingSend? {
        val pending = pendingSend ?: return null
        val receipt = parsed.sendReceipt ?: return null
        if (sessionId != pending.sessionId || receipt.requestId != pending.requestId) return null
        pendingSend = null
        return pending.takeUnless { receipt.clientMessageId.isNullOrBlank() }
    }

    private fun isRecovery(previous: AssistantState, sessionId: String?, ready: Boolean, connected: Boolean) =
        ready && connected && (previous.sessionId != sessionId || !previous.canInteract)

    private fun restoreEcho(parsed: AssistantState, accepted: Boolean, hasDraftProjection: Boolean): Boolean {
        if (!hasDraftProjection || !parsed.connected) return false
        val echo = lastEchoedDraft ?: return false
        lastEchoedDraft = null
        if (localDraft != null || parsed.draft.isNotEmpty() || accepted) return false
        localDraft = echo
        return true
    }

    private fun syncDraft(
        parsed: AssistantState, accepted: PendingSend?, hasDraftProjection: Boolean, pendingReplay: Boolean,
    ): Boolean {
        val restored = restoreEcho(parsed, accepted != null, hasDraftProjection)
        // 匹配的接纳回执只消费该次原稿。等待回执时保留本地编辑，避免回显帧先清掉它。
        if (accepted?.draftRevision == draftRevision) {
            localDraft = null
            lastEchoedDraft = null
        } else if (hasDraftProjection && pendingSend == null && localDraft == parsed.draft) {
            localDraft = null
        }
        // 草稿被省略时，仍需确认主进程是否保留了断线前回显的稿件。
        return if (localDraft == null) lastEchoedDraft != null else pendingReplay || restored
    }

    private fun projectSession(
        parsed: AssistantState, previous: AssistantState, sessionId: String?, sessionUnavailable: Boolean, accepted: Boolean,
    ): AssistantState {
        // 身份未知时不发布会话数据。只允许显示用户在这段时间刚输入的文字。
        return if (sessionUnavailable) {
            AssistantState(
                connected = parsed.connected,
                sessionReady = false,
                revision = parsed.revision,
                draft = previous.draft.takeIf { previous.bridgeAvailable && previous.sessionId == null }.orEmpty(),
                notice = parsed.notice,
                bridgeContentOmitted = parsed.bridgeContentOmitted,
                bridgeComposerOmitted = parsed.bridgeComposerOmitted,
                appearance = parsed.appearance,
            )
        } else {
            // 精简帧里的空草稿不覆盖同一助理会话此前显示的未发送内容。
            val projectedDraft = parsed.draft.ifEmpty {
                previous.draft.takeIf { parsed.bridgeComposerOmitted && sessionId == previous.sessionId && !accepted }.orEmpty()
            }
            parsed.copy(sessionId = sessionId, draft = localDraft ?: projectedDraft)
        }
    }

    private fun publish(
        projection: AssistantState, previous: AssistantState, sessionChanged: Boolean, sessionUnavailable: Boolean,
        recovered: Boolean, draftReplayPending: Boolean, accepted: PendingSend?,
    ) {
        val resetHandoffAdvisory = sessionChanged || recovered
        current.value = projection.copy(
            bridgeAvailable = true,
            draftReplayPending = draftReplayPending,
            acceptedSendRequestId = accepted?.requestId ?:
                previous.acceptedSendRequestId.takeUnless { sessionChanged || sessionUnavailable },
            advisory = if (resetHandoffAdvisory && previous.advisory == handoffAdvisory) {
                advisoryBeforeHandoff
            } else previous.advisory,
        )
        if (resetHandoffAdvisory) {
            handoffAdvisory = null
            advisoryBeforeHandoff = null
        }
    }

    private fun replayDraft(canProject: Boolean, draftReplayPending: Boolean) {
        // 连接可能先于发送回执恢复。等原请求有结果后再同步尚存的编辑，不重发发送命令。
        val draft = localDraft
        if (canProject && pendingSend == null && draftReplayPending &&
            draft != null && queueDraft(draft)
        ) {
            // 草稿和交接通过同一通道顺序处理，草稿入队后即可交接。
            current.value = current.value.copy(draftReplayPending = false)
        }
    }
}

/** `retry` 命令的两种目标；与主进程的 `target` 字面量一致。 */
internal enum class AssistantRetryTarget(val wireValue: String) {
    /** 时间线读取失败：重新拉取当前对话。 */
    TIMELINE("timeline"),

    /** 未确认的发送：重试待确认的提交。 */
    SUBMISSION("submission"),
}
/** 草稿长度上限与主进程 `AssistantBridgeService` 的校验保持一致。 */
internal const val MAX_ASSISTANT_DRAFT_CHARS = 50_000
