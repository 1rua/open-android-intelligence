package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.workbench.ConversationTitleResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 优先沿用首发前捕获的命令目录版本；未就绪时在绑定会话后补读一次。 */
private fun WorkbenchSession.resolveCommandWithFallback(
    text: String,
    initialCommand: MessagePart.Command?,
    selectedCommand: SelectedDraftCommand?,
): MessagePart.Command? = initialCommand?.takeIf { it.catalogVersion != null }
    ?: resolveSubmittedCommand(text, mutableState.value.catalog, selectedCommand)

internal fun WorkbenchSession.submitVerifiedSubmission(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): Job? {
    val remoteIds = verifiedIds(submission, drafts) ?: return null
    if (submission.attachmentIds.isNotEmpty() && submission.voiceAttempt == null && submission.optimisticEntry != null)
        rememberVerifiedAttachmentSubmission(submission)
    val recoveryRevision = releaseRecoveryDraft(submission)
    waitingAttachmentSubmissions.remove(submission.clientMessageId)
    val ownsActive = submission.ownsActiveContext(activeThreadId, threadEpoch)
    if (ownsActive) failedSubmission = submission
    if (pendingSubmission?.clientMessageId == submission.clientMessageId) pendingSubmission = null
    beginVerifiedSubmission(submission)
    update { it.copy(
        composer = if (ownsActive) ComposerState.SUBMITTING else it.composer,
        inFlightAttachmentIds = it.inFlightAttachmentIds + submission.attachmentIds,
    ) }
    val attempt = SubmissionAttempt(this, submission, drafts, remoteIds, recoveryRevision)
    return workScope.launch { attempt.dispatch() }
}

private fun WorkbenchSession.verifiedIds(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): List<String>? {
    if (submission.attachmentIds.any { drafts[it]?.state != AttachmentState.VERIFIED }) return null
    return submission.attachmentIds.map { id ->
        attachmentCoordinator?.remoteAttachmentId(id) ?: run {
            cancelPendingSubmission(submission)
            update { it.copy(composer = ComposerState.FAILED, notice = WorkbenchNotices.Unverified) }
            return null
        }
    }
}

/** 每次发送独立持有会话归属和草稿清空记录，异步结果只能回填到自己的提交。 */
private class SubmissionAttempt(
    private val session: WorkbenchSession,
    private val submission: DraftSubmission,
    private val drafts: Map<String, AttachmentDraft>,
    private var remoteIds: List<String>,
    private val recoveryRevision: Long?,
) {
    private val sourceEpoch = session.threadEpoch
    // 在派发协程与首发建会话协程排队前先捕获当前目录版本，防止 bindFirstMessage 重置目录为 Loading。
    private val initialCommand = resolveSubmittedCommand(submission.text, session.mutableState.value.catalog, submission.selectedCommand)
    // 在派发协程排队前固定本次首发与创建请求号容器；离页重试与晚到附件走独立创建。
    private val creationAttemptRef = CreationAttemptRef()
    private val creation = resolveSubmissionCreation(session, submission, creationAttemptRef)
    private var localEntryKey = submission.optimisticEntry?.key
    private var sendTarget = submission.conversationId
    private var draftWasCleared = submission.optimisticEntry != null
    private var recoveringAttachments = false
    private var preparingNewMessage = false
    private var confirmedUnsentBeforeRetry: LocalSendAtom? = null

    suspend fun dispatch() = with(session) {
        try {
            timelineLoadResult { send() }.onFailure { cause -> recordFailure(cause) }
        } catch (cancelled: CancellationException) {
            clearFailedDraftCreationRetrying(submission.clientMessageId)
            sendTarget?.let { persistCancelledSendOutcomes(it, listOf(submission.clientMessageId)) }
            throw cancelled
        } finally {
            if (submission.attachmentIds.isNotEmpty()) finishAttachmentSubmission(submission)
            activeWork.finishSubmission(submission.clientMessageId, sendTarget?.let { atomsFor(it)[submission.clientMessageId] })
        }
    }

    private fun moved(target: String?) = submission.isolatedThreadEpoch != null &&
        (session.threadEpoch != submission.isolatedThreadEpoch || session.activeThreadId != target)

    private suspend fun send() = with(session) {
        if (moved(submission.conversationId)) return@with
        val target = resolveTarget()
        if (!prepareTarget(target)) return@with
        val attachments = submissionDisplayAttachments(submission, drafts)
        val entry = localEntry(target, attachments)
        val command = resolveCommandWithFallback(submission.text, initialCommand, submission.selectedCommand)
        val message = OutgoingMessage(
            ClientMessageId(entry.key.removePrefix("local_")),
            submission.text,
            remoteIds,
            command = command,
            delivery = submission.delivery,
        )
        val previous = atomsFor(target)[message.clientMessageId.value]
        localEntryKey = entry.key
        persistOutgoing(target, entry, message, attachments)
        if (moved(target)) return@with
        publishEntry(target, entry)
        suggestTitle(target, message, attachments)
        if (shouldBatch(command)) {
            collectingUnits[message.clientMessageId.value] = target to message
            persistCheckpoint()
            preparingNewMessage = false
            batcher.offer(scopeFactory(), target, message)
        } else {
            flushPendingPersistence()
            preparingNewMessage = false
            val acceptance = submit(target, message, previous) ?: return@with
            if (!applyAcceptance(target, message, entry, attachments, acceptance)) return@with
        }
        // 受理前保留附件，供失败后重试。
        localSendRecovery.forget(submission.clientMessageId)
        submission.attachmentIds.forEach { releaseSubmittedAttachment(target, it) }
        if (failedSubmission?.clientMessageId == submission.clientMessageId) failedSubmission = null
        persistCheckpoint()
    }

    private suspend fun resolveTarget(): String = with(session) {
        val target = submission.conversationId ?: creation?.await()?.getOrThrow() ?: resolveUnboundTarget()
        sendTarget = target
        target
    }

    private suspend fun resolveUnboundTarget(): String = with(session) {
        if (submission.usesCurrentDraftCreation(activeThreadId, threadEpoch)) {
            bootstrapConversationForFirstMessage(
                submission.optimisticEntry, sourceEpoch = submission.draftSourceEpoch ?: threadEpoch,
                targetFolderId = submission.draftTargetFolderId, creationClientId = submission.creationClientId, attemptRef = creationAttemptRef,
            ).await().getOrThrow()
        } else {
            // 已切离原空白页、携带原创建号或无创建归属的提交走专属独立创建，不能借用他人创建意图。
            createGatewayConversation(
                folderId = submission.draftTargetFolderId, isolated = true,
                creationClientId = submission.creationClientId, attemptRef = creationAttemptRef,
            ).id.value.also { refreshThreads() }
        }
    }

    private suspend fun prepareTarget(target: String): Boolean = with(session) {
        bindVerifiedSubmission(target, submission)
        if (recoveredAttachmentSubmissions.containsKey(submission.clientMessageId)) {
            recoveredAttachmentSubmissions[submission.clientMessageId] = submission.copy(conversationId = target)
        }
        submission.voiceAttempt?.conversationId = target
        hydrateSendAtoms(target)
        if (atomsFor(target)[submission.clientMessageId]?.isDeleted == true) {
            failedSubmission = null
            confirmFailedDraftCreationPersisted(submission.clientMessageId)
            update { it.copy(composer=ComposerState.EDITING,timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
            return@with false
        }
        if (activeThreadId == target) failedSubmission = submission.copy(conversationId = target)
        persistCheckpoint()
        true
    }

    private fun localEntry(target: String, submittedAttachments: List<TimelineAttachment>): TimelineEntry = with(session) {
        submittedAttachments.zip(remoteIds).forEach { (attachment, remoteId) ->
            rememberHistoricalAttachment(target, attachment.copy(draftId = remoteId), ClientMessageId(submission.clientMessageId))
        }
        submission.optimisticEntry ?: TimelineEntry(
            key = "local_" + submission.clientMessageId, sender = "user",
            text = submission.text.ifBlank { if (submittedAttachments.isNotEmpty()) "" else WorkbenchNotices.Attachment }, isUser = true,
            timestamp = System.currentTimeMillis(), pendingAcceptance = true,
            batchGroupId = null,
            attachments = submittedAttachments,
            clientMessageId = ClientMessageId(submission.clientMessageId),
            localPlaceholder = true,
        )
    }

    private fun parts(message: OutgoingMessage, attachments: List<TimelineAttachment>) = buildList {
        if (message.text.isNotEmpty()) add(MessagePart.Text(message.text))
        attachments.zip(remoteIds).forEach { (attachment, id) ->
            add(verifiedAttachmentPart(id, attachment.filename, attachment.mediaType, drafts[attachment.draftId]))
        }
    }

    private suspend fun persistOutgoing(
        target: String, entry: TimelineEntry, message: OutgoingMessage, attachments: List<TimelineAttachment>,
    ) = with(session) {
        changeSendAtom(target, message.clientMessageId.value) { previous ->
            // 只有当前调用新建的消息能证明尚未派发，重试不能覆盖旧消息的未知结果。
            preparingNewMessage = previous == null
            previous ?: LocalSendAtom(
                conversationId = ConversationId(target), clientMessageId = message.clientMessageId,
                parts = parts(message, attachments), timestamp = entry.timestamp, delivery = submission.delivery,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION, command = message.command,
            )
        }
        flushPendingPersistence()
        recoveredAttachmentSubmissions.remove(submission.clientMessageId)
        confirmFailedDraftCreationPersisted(submission.clientMessageId)
        persistCheckpoint()
        archiveBeforeMessageSubmit(target,submission.attachmentIds)
        if (submission.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER &&
            submission.expectedGenerationId != null && submission.expectedGenerationId !=
            (repository as? com.openandroidintelligence.conversation.ports.GenerationTracker)?.generationId?.value)
            error("STEERING_GENERATION_CHANGED")
    }

    private fun publishEntry(target: String, entry: TimelineEntry) = with(session) {
        // 发送事实已经持久保存，再清空仍属于本次提交的草稿。
        if (activeThreadId == target && draftRevision == submission.revision) {
            update { it.copy(draft = "") }
            draftWasCleared = true
        }
        if (activeThreadId == target) update { state -> state.copy(
            composer = if (remoteIds.isEmpty()) ComposerState.EDITING else ComposerState.SUBMITTING,
            timeline = appendLocal(state.timeline, entry),
            // 重试复用同一个 clientMessageId：先移除同 key 的旧占位行，避免重复渲染。
            pendingBatch = state.pendingBatch.filterNot { it.key == entry.key } + entry,
            generation = if (submission.keepsGenerationWhilePreparing(state.generation)) state.generation else GenerationState.QUEUED,
        ) }

        if (eventJob?.isActive != true) {
            observeThreadEvents()
        }
    }

    private fun suggestTitle(target: String, message: OutgoingMessage, submittedAttachments: List<TimelineAttachment>) =
        with(session) {
            val currentTitle = mutableState.value.activeThreadTitle
            val needsAutoTitle = canSuggestTitleForSubmission(submission, target) &&
                ConversationTitleResolver.isPlaceholderTitle(currentTitle) &&
                !userRenamedThreads.contains(target)
            if (!needsAutoTitle) return@with
            val autoTitle = com.openandroidintelligence.conversation.title.ConversationTitlePolicy.generateTitle(
                firstMessage = message,
                attachmentNames = submittedAttachments.map { it.filename },
            )
            if (autoTitle.isBlank() || ConversationTitleResolver.isPlaceholderTitle(autoTitle) || target in userRenamedThreads) {
                return@with
            }
            update { it.copy(activeThreadTitle = autoTitle) }
            workScope.launch { persistSuggestedTitle(target, autoTitle, currentTitle) }
        }

    private suspend fun persistSuggestedTitle(target: String, autoTitle: String, currentTitle: String) = with(session) {
        if (saveTitle(target, autoTitle)) {
            refreshThreads()
        } else if (activeThreadId == target && mutableState.value.activeThreadTitle == autoTitle && target !in userRenamedThreads) {
            update { it.copy(activeThreadTitle = currentTitle) }
        }
    }

    private fun shouldBatch(command: MessagePart.Command?) = with(session) {
        val trimmed = submission.text.trimStart()
        supportsMessageBatches && batcher.merges && submission.delivery == MessageDeliveryMode.NORMAL &&
            command == null && !trimmed.startsWith("/") && !trimmed.startsWith("$") &&
            canBatchVerifiedSubmission(submission, remoteIds)
    }

    private suspend fun submit(
        target: String, message: OutgoingMessage, previous: LocalSendAtom?,
    ): MessageAcceptance? = with(session) {
        when {
            previous?.submissionState == LocalSubmissionState.ACCEPTED ->
                MessageAcceptance(requireNotNull(previous.messageId), message.clientMessageId.value)
            previous != null -> retry(target, message, previous)
            moved(target) -> null
            else -> submitVerifiedMessage(submission, target, message, recoveryRevision, isRetry = false)
        }
    }

    private suspend fun retry(
        target: String, original: OutgoingMessage, previous: LocalSendAtom,
    ): MessageAcceptance? = with(session) {
        val clientId = original.clientMessageId.value
        val known = if (isConfirmedNotDelivered(previous)) null else queryPreviousMessage(target, original.clientMessageId)
        hydrateSendAtoms(target, refresh = true)
        if (known?.isDeleted == true) changeSendAtom(target, clientId) { old ->
            // 删除不覆盖已绑定的远端身份。
            old?.identified(known.id)?.copy(parts = emptyList(), command = null, snapshotDeleted = true)
        }
        if (wasDeleted(target, clientId)) return@with null
        val accepted = atomsFor(target)[clientId]?.takeIf { it.submissionState == LocalSubmissionState.ACCEPTED }
        val message = if (known == null && accepted?.messageId == null) {
            confirmedUnsentBeforeRetry = previous.takeIf(::isConfirmedNotDelivered)
            recoveringAttachments = true
            remoteIds = retrySubmittedAttachments(target, previous).remoteIds
            recoveringAttachments = false
            original.copy(attachmentIds = remoteIds)
        } else original
        val latest = atomsFor(target)[clientId]
        if (wasDeleted(target, clientId)) return@with null
        val acceptedId = known?.id ?: latest?.takeIf { it.submissionState == LocalSubmissionState.ACCEPTED }?.messageId
        if (acceptedId != null) MessageAcceptance(acceptedId, clientId)
        else submitVerifiedMessage(submission, target, message, recoveryRevision, isRetry = true)
    }

    private fun wasDeleted(target: String, clientId: String): Boolean = with(session) {
        if (atomsFor(target)[clientId]?.isDeleted != true) return@with false
        reconcileDeletedRecoveryUnits(target)
        if (activeThreadId == target) update {
            it.copy(composer = ComposerState.EDITING, timeline = Loadable.Ready(renderTimeline(it.pendingBatch)))
        }
        true
    }

    private suspend fun applyAcceptance(
        target: String, message: OutgoingMessage, entry: TimelineEntry,
        attachments: List<TimelineAttachment>, acceptance: MessageAcceptance,
    ): Boolean = with(session) {
        when {
            acceptance.delivery == MessageDeliveryMode.QUEUE -> {
                val admitted = applyQueueAdmissionReceipt(submission.queuedDelivery(target, remoteIds.size))
                if (acceptance.authoritative && admitted) return@with true
                nativePendingSubmissions[submission.clientMessageId] = submission.provisionalAttachments(target, drafts)
                settleNativePendingAttachments(target, submission.clientMessageId)
                persistCheckpoint()
                false
            }
            acceptance.delivery == MessageDeliveryMode.STEER -> {
                acceptSteering(target, message, entry, acceptance)
                false
            }
            !acceptance.authoritative -> {
                rememberProvisional(target, message)
                false
            }
            else -> {
                acceptSendAtom(target, message.clientMessageId.value, acceptance.messageId, generationId = acceptance.generationId)
                if (activeThreadId == target) publishAcceptance(target, message, entry, attachments, acceptance)
                true
            }
        }
    }

    private suspend fun acceptSteering(
        target: String, message: OutgoingMessage, entry: TimelineEntry, acceptance: MessageAcceptance,
    ) = with(session) {
        recordSteering(target, message.clientMessageId.value, acceptance, submission.attachmentIds)
        if (activeThreadId == target) {
            update { state ->
                val remainingBatch = state.pendingBatch.filterNot { it.key == entry.key }
                state.copy(
                    composer = ComposerState.EDITING,
                    timeline = Loadable.Ready(renderTimeline(remainingBatch)),
                    pendingBatch = remainingBatch,
                    notice = "STEERED:CURRENT_TURN",
                )
            }
        }
        persistCheckpoint()
    }

    private suspend fun rememberProvisional(target: String, message: OutgoingMessage) = with(session) {
        nativePendingSubmissions[message.clientMessageId.value] = submission.provisionalAttachments(target, drafts)
        // 实时回执可能早于本地提交返回。
        if (atomsFor(target)[message.clientMessageId.value]?.submissionState == LocalSubmissionState.ACCEPTED) {
            nativePendingSubmissions.remove(message.clientMessageId.value)
            submission.attachmentIds.forEach { releaseSubmittedAttachment(target, it) }
            if (failedSubmission?.clientMessageId == submission.clientMessageId) failedSubmission = null
        }
        updateProvisionalAcceptanceState(target, submission.clientMessageId) { it.copy(notice = null) }
        persistCheckpoint()
    }

    private fun publishAcceptance(
        target: String, message: OutgoingMessage, entry: TimelineEntry,
        attachments: List<TimelineAttachment>, acceptance: MessageAcceptance,
    ) = with(session) {
        val statusReceipt = messageStatusesByClientId[message.clientMessageId.value]
        if (atomsFor(target)[message.clientMessageId.value]?.isDeleted != true && !mirrored.containsKey(acceptance.messageId)) {
            ingestMirroredMessage(
                threadId = target,
                rawMessage = TimelineMessage(
                    id = acceptance.messageId, sender = "user",
                    parts = parts(message, attachments),
                    timestamp = entry.timestamp,
                    state = statusReceipt?.status?.wireValue ?: "queued",
                    errorCode = statusReceipt?.errorCode?.wireValue,
                    failure = statusReceipt?.failure,
                    clientMessageId = message.clientMessageId,
                    bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                ),
                revisionOverride = 0L,
                presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
                removeIfFiltered = false,
            )
        }
        mirroredRevisions.putIfAbsent(acceptance.messageId, 0L)
        statusReceipt?.let { receipt -> messageStatusRevisions.putIfAbsent(acceptance.messageId, receipt.revision) }
        update { state ->
            val remainingBatch = state.pendingBatch.filterNot { row -> row.key == entry.key }
            state.copy(
                composer = ComposerState.EDITING,
                timeline = Loadable.Ready(renderTimeline(remainingBatch)),
                pendingBatch = remainingBatch,
                notice = null,
                generation = generationAfterAcceptance(target, listOf(message.clientMessageId.value), state.generation),
            )
        }
        if (mutableState.value.generation !in setOf(GenerationState.COMPLETED, GenerationState.CANCELLED, GenerationState.FAILED)) {
            armReplyWatchdog(target, listOf(message.clientMessageId.value), acceptance.generationId)
        }
    }

    // 两份空白草稿的会话标识同为 null；切走后首发创建失败须按提交身份保留原稿与原创建号并立即落盘。
    private fun reportInactiveCreation(cause: Throwable): Boolean = with(session) {
        if (sendTarget != null || submission.conversationId != null) return false
        if (submission.ownsActiveContext(activeThreadId, threadEpoch) && threadEpoch == sourceEpoch) return false
        saveFailedDraftCreation(submission, drafts, cause, submission.creationClientId ?: creationAttemptRef.attempt?.clientId)
        update { it.copy(notice = it.notice ?: "CONVERSATION_CREATE_FAILED:${errorCodeOf(cause)}") }
        persistCheckpoint()
        true
    }

    private fun ownsFailureTarget(): Boolean = with(session) {
        if (sendTarget != null) activeThreadId == sendTarget else submission.ownsActiveContext(activeThreadId, threadEpoch)
    }

    private suspend fun recordFailure(cause: Throwable) = with(session) {
        if (reportInactiveCreation(cause)) return@with
        handleRetriedFailedDraftFailure(submission.clientMessageId, cause)
        val ownsTarget = ownsFailureTarget()
        if (ownsTarget) failedSubmission = submission.copy(conversationId = sendTarget ?: submission.conversationId)
        val failure = (cause as? ConversationFailureException)?.failure
        val prior = confirmedUnsentBeforeRetry ?: sendTarget?.let { atomsFor(it)[submission.clientMessageId] }
        val alreadyUnknown = sendTarget?.let { atomsFor(it)[submission.clientMessageId]?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN } == true
        val resolved = resolveAttemptFailure(cause, prior, alreadyUnknown, failure)
        persistFailureAtom(resolved, failure)
        if (restoreRecoveryBeforeDispatch(submission, resolved.unknown)) return@with
        if (!ownsTarget) { restoreInactiveFailedDraft(sendTarget, submission, drafts); return@with }
        publishFailure(failure, resolved.unknown, resolved.code)
    }

    // 新消息在派发前保存失败可以重试。已有未知回执一律保留原判断。
    private fun resolveAttemptFailure(
        cause: Throwable, prior: LocalSendAtom?, alreadyUnknown: Boolean, failure: ConversationFailure?,
    ) = if (preparingNewMessage && cause is java.io.IOException && !alreadyUnknown) {
        ResolvedSubmissionFailure(errorCodeOf(cause), unknown = false, confirmedNotDelivered = true)
    } else resolveSubmissionFailure(cause, prior, recoveringAttachments, alreadyUnknown, failure)

    private suspend fun persistFailureAtom(resolved: ResolvedSubmissionFailure, failure: ConversationFailure?) = with(session) {
        val target = sendTarget ?: return@with
        changeSendAtom(target, submission.clientMessageId) { old ->
            old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                submissionState = if (resolved.unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                submissionErrorCode = resolved.code, failure = failure,
                confirmedNotDelivered = !resolved.unknown && resolved.confirmedNotDelivered,
            )
        }
    }

    private fun publishFailure(failure: ConversationFailure?, unknown: Boolean, code: String) = with(session) {
        val target = sendTarget
        update { state ->
            val remaining = state.pendingBatch.filterNot { it.key == localEntryKey }
            state.copy(
                composer = ComposerState.FAILED,
                attachments = state.attachments.withRestoredAttachments(failedDraftAttachments(target, submission, drafts)),
                notice = if (failure == null) "${if (unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:$code" else null,
                generation = generationAfterSubmissionFailure(state.generation, unknown),
                timeline = when {
                    target != null && state.activeThreadId == target -> Loadable.Ready(renderTimeline(remaining))
                    // 建会话已明确失败，还没有远端消息。只撤下这次点击的占位，不影响并行等待的附件。
                    target == null && !unknown -> state.withoutDraftPlaceholder(localEntryKey)
                    else -> state.timeline
                },
                pendingBatch = remaining,
                draft = if (canRestoreText(state)) submission.text else state.draft,
            )
        }
    }

    private fun canRestoreText(state: WorkbenchUiState) = state.activeThreadId == sendTarget &&
        draftWasCleared && state.draft.isEmpty() && session.draftRevision == submission.revision
}

private suspend fun WorkbenchSession.queryPreviousMessage(target: String, clientId: ClientMessageId): TimelineMessage? {
    val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
        ?: throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
    return timelineLoadResult { query.queryMessage(target, clientId) }.getOrElse { cause ->
        throw java.io.IOException("MESSAGE_QUERY_FAILED:${errorCodeOf(cause)}", cause)
    }
}
