package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.*
import java.io.ByteArrayInputStream
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteAttachmentMessageRecoveryTest {
    private fun obj(vararg fields: Pair<String, Any?>) = Json.of(linkedMapOf(*fields)) as JsonValue.JObject
    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("workspace.upload.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        var commits = 0
        var opens = 0
        var publications = 0
        val secondCommit = CompletableDeferred<Unit>()
        val ids = mutableSetOf<String>()
        private val completed = mutableSetOf<String>()
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            val id = JsonFields.string(params, "uploadId")!!
            ids += id
            fun result(vararg fields: Pair<String, Any?>) = Json.of(linkedMapOf(*fields)) as JsonValue.JObject
            return when (method) {
                "workspace.upload.open" -> { opens++; result("uploadId" to id, "chunkBytes" to 3) }
                "workspace.upload.chunk" -> result("uploadId" to id, "receivedBytes" to 3)
                "workspace.upload.commit" -> {
                    commits++
                    if (commits == 2) secondCommit.complete(Unit)
                    if (completed.add(id)) publications++
                    if (commits <= 2) throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
                    result("bytes" to 3, "name" to "file.txt", "path" to "./file.txt")
                }
                else -> error("未知 commit 不允许 abort 或其他方法：$method")
            }
        }
        override suspend fun close() = Unit
    }

    @Test fun `真实ACP仓储下超长文本与超限图片经加密镜像重开后再试仍保持FAILED与未派发事实`() = runTest {
        val scenario = AcpValidationScenario(this)
        val (textClient, imgClient) = scenario.submitOversizedPairAndRetry()
        scenario.reopenAndVerify(textClient, imgClient)
    }

    private inner class AcpValidationScenario(private val test: TestScope) {
        private val context = ApplicationProvider.getApplicationContext<Application>()
        private val scope = ConversationScope("acp_unsent_validation", "endpoint", "account", "install")
        private val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 75 }, "AES")
            override fun delete() = Unit
        }
        private val sessionId = "acp-session"
        private val local = RemoteLocalIds.encode(sessionId)
        private val promptCalls = mutableListOf<String>()
        private val dispatcher = UnconfinedTestDispatcher(test.testScheduler)
        private val acpChannel = object : RemoteRpcChannel {
            override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "acp-c", 1)
            override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
            override val events = MutableSharedFlow<RemoteRpcEvent>()
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                val acpMethod = JsonFields.string(params, "method")
                if (acpMethod == "session/prompt") promptCalls += requestId
                return when (acpMethod) {
                    "session/list" -> obj("items" to listOf(obj("sessionId" to sessionId, "title" to "ACP", "updatedAt" to 1L)))
                    "session/load" -> obj("sessionId" to sessionId)
                    else -> obj()
                }
            }
            override suspend fun close() = Unit
        }
        private val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(acpChannel.scope.origin), "account", "host", BackendId("hermes"), "ws")
        private val oversizedBase64 = java.util.Base64.getEncoder().encodeToString(ByteArray(8 * 1024 * 1024 + 1))
        private val repository = RemoteConversationRepository(
            carrier = AcpSessionCarrier(acpChannel, "hermes"),
            workspace = RemoteWorkspace(AgentEndpoint(endpoint, "工作区"), "/ws"),
            parentScope = test.backgroundScope,
            activeConversationId = { local },
            attachmentContent = { _, _ -> listOf(obj("type" to "image", "mimeType" to "image/png", "data" to oversizedBase64)) },
        )
        private val hugeDraft = AttachmentDraft(AttachmentDraftId("img_huge"), "huge.png", "image/png",
            sizeBytes = 8L * 1024 * 1024 + 1, sha256 = "sha256:" + "a".repeat(64), state = AttachmentState.VERIFIED)
        private val coord = object : AttachmentDraftCoordinator {
            private val state = MutableStateFlow(AttachmentDraftState(hugeDraft.id, AttachmentState.VERIFIED, progress = 1f))
            override suspend fun prepare(selection: LocalAttachmentSelection) = hugeDraft
            override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
                SubmitIntentId("i_$draftId"), ClientMessageId("c_$draftId"), revision, "")
            override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
            override fun observe(draftId: String): Flow<AttachmentDraftState> = state
            override fun retry(draftId: String) = Unit
            override suspend fun discard(draftId: String) = Unit
            override suspend fun releaseAfterSubmit(draftId: String) = Unit
            override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
            override fun restoredDrafts() = listOf(hugeDraft)
            override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
            override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) = hugeDraft
        }

        private fun openController(mirror: EncryptedConversationMirror) = WorkbenchController(
            test, repository, object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            }, { scope }, attachmentCoordinator = coord, persistence = mirror, persistenceDispatcher = dispatcher,
            media = EncryptedHistoryMediaCache(context, scope, keyProvider = key),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )

        suspend fun submitOversizedPairAndRetry(): Pair<String, String> {
            val mirror = EncryptedConversationMirror(context, scope, key, dispatcher)
            val ctrl = openController(mirror)
            try {
                test.runCurrent(); ctrl.openThread(local); test.runCurrent()
                ctrl.editDraft("a".repeat(262_145))
                val textClient = requireNotNull(ctrl.enqueueDraft())
                test.runCurrent()
                ctrl.editDraft("")
                ctrl.addAttachment(LocalAttachmentSelection("huge.png", "image/png", AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1)) }))
                test.runCurrent()
                val imgClient = requireNotNull(ctrl.enqueueDraft())
                test.runCurrent()
                ctrl.retryPendingSubmissions()
                test.advanceTimeBy(1_000L); test.runCurrent()
                ctrl.closeAndAwait()
                return textClient to imgClient
            } finally {
                mirror.closeStore()
            }
        }

        suspend fun reopenAndVerify(textClient: String, imgClient: String) {
            val mirror = EncryptedConversationMirror(context, scope, key, dispatcher)
            val ctrl = openController(mirror)
            try {
                test.runCurrent(); ctrl.openThread(local); test.runCurrent()
                ctrl.retryPendingSubmissions()
                test.advanceTimeBy(1_000L); test.runCurrent()
                val atoms = mirror.loadSendAtoms(local).associateBy { it.clientMessageId.value }
                val textAtom = atoms.getValue(textClient)
                val imgAtom = atoms.getValue(imgClient)
                assertEquals(LocalSubmissionState.FAILED, textAtom.submissionState)
                assertEquals("MESSAGE_TEXT_TOO_LONG", textAtom.submissionErrorCode)
                assertTrue(textAtom.confirmedNotDelivered)
                assertEquals(LocalSubmissionState.FAILED, imgAtom.submissionState)
                assertEquals("IMAGE_TOO_LARGE", imgAtom.submissionErrorCode)
                assertTrue(imgAtom.confirmedNotDelivered)
                assertFalse(ctrl.state.value.hasUnknownSubmissionOutcome)
                assertTrue("校验未通过的提交不得发出任何 session/prompt", promptCalls.isEmpty())
                ctrl.closeAndAwait()
            } finally {
                repository.close()
                mirror.closeStore()
            }
        }
    }

    @Test fun `多条失败原稿经真实加密镜像saveCheckpoint和load重开后全部保留且兼容旧快照`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = ConversationScope("failed_draft_mirror_roundtrip", "endpoint", "account", "install")
        val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 76 }, "AES")
            override fun delete() = Unit
        }
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val failedA = SavedFailedDraftCreation(
            submission = SavedSubmission("原稿甲", listOf("att_a"), 1L, null, "cm_a"),
            attachments = listOf(AttachmentDraft(AttachmentDraftId("att_a"), "a.png", "image/png", 9L, "sha256:" + "1".repeat(64), AttachmentState.VERIFIED)),
            errorCode = "RPC_TIMEOUT", targetFolderId = "work", creationClientId = "cconv_old_a",
        )
        val failedB = SavedFailedDraftCreation(
            submission = SavedSubmission("原稿乙", emptyList(), 2L, null, "cm_b"),
            attachments = emptyList(), errorCode = "CREATE_REJECTED", targetFolderId = "home", creationClientId = "cconv_old_b",
        )
        val mirror1 = EncryptedConversationMirror(context, scope, key, dispatcher)
        mirror1.saveCheckpoint(WorkbenchCheckpoint(emptyList(), null, "", emptyList(), emptyMap(), "", 0L,
            emptyList(), null, emptySet(), emptySet(), failedDraftCreations = listOf(failedA, failedB)))
        mirror1.closeStore()

        val mirror2 = EncryptedConversationMirror(context, scope, key, dispatcher)
        val loaded = requireNotNull(mirror2.load())
        assertEquals(listOf(failedA, failedB), loaded.failedDraftCreations)
        assertTrue(loaded.pendingSubmissions.isEmpty())

        // 旧检查点缺少 failedDraftCreations 字段时须向后兼容为空列表。
        val legacyDoc = Json.canonical(Json.of(mapOf("version" to 3, "threads" to emptyList<Any>(), "threadId" to null,
            "title" to "", "messages" to emptyList<Any>(), "revisions" to emptyMap<String, Any>(), "draft" to "",
            "draftRevision" to 0L, "attachments" to emptyList<Any>(), "submission" to null, "renamed" to emptyList<Any>(),
            "events" to emptyList<Any>(), "batches" to emptyList<Any>()))).toByteArray()
        mirror2.documents.write("workbench", legacyDoc)
        mirror2.closeStore()

        val mirror3 = EncryptedConversationMirror(context, scope, key, dispatcher)
        assertTrue(requireNotNull(mirror3.load()).failedDraftCreations.isEmpty())
        mirror3.closeStore()
    }

    private suspend fun assertUnsentUpload(repository: RemoteConversationRepository, thread: String, message: OutgoingMessage): String {
        val failure = try {
            repository.submitMessage(thread, message)
            error("附件上传回执应丢失")
        } catch (notSent: RemoteSessionException) {
            notSent
        }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertTrue(failure.code.startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:"))
        return failure.code
    }

    @Test fun `连续两次附件回执丢失仍保留消息未发送事实且第三次原commit恢复后只发一次prompt`() = runTest {
        val recovery = Recovery(this)
        recovery.loseBothReceipts()
        recovery.recoverFirstPrompt()
        recovery.retryOnceAcrossRestart()
    }

    private inner class Recovery(private val test: TestScope) {
        private val context = ApplicationProvider.getApplicationContext<Application>()
        val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 74 }, "AES")
            override fun delete() = Unit
        }
        val localScope = ConversationScope("attachment_message_retry", "endpoint", "account", "install")
        val local = RemoteLocalIds.encode("session")
        val channel = Channel()
        val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("hermes"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(endpoint, "工作区"), "/workspace")
        var prompts = 0
        val firstPrompt = CompletableDeferred<Unit>()
        val safePrompt = CompletableDeferred<Unit>()
        val frames = MutableSharedFlow<JsonValue>()
        val carrier: RemoteSessionCarrier = object : RemoteSessionCarrier {
            override val channel = this@Recovery.channel
            override val backend = "hermes"
            override val capabilities = setOf(SessionCapability.SEND, SessionCapability.HISTORY, SessionCapability.LIST)
            override suspend fun workspaces() = listOf(workspace)
            override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest) = RemoteSessionPage(listOf(RemoteSessionRow("session", "会话", 0, 0)))
            override suspend fun create(workspace: RemoteWorkspace) = RemoteSessionRow("session", "会话", 0, 0)
            override suspend fun history(sessionId: String, page: PageRequest) = RemoteHistoryPage(emptyList())
            override fun follow(sessionId: String): Flow<JsonValue> = flow { emit(obj("type" to "remote-stream-ready")); emitAll(frames) }
            override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue {
                val disk = EncryptedConversationMirror(context, localScope, key, UnconfinedTestDispatcher(test.testScheduler))
                val durable = disk.loadSendAtoms(local).single { it.clientMessageId.value == requestId }
                disk.closeStore()
                assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, durable.submissionState)
                assertNull(durable.submissionErrorCode)
                prompts++
                if (requestId == "safe-retry") {
                    safePrompt.complete(Unit)
                    throw CancellationException("本次已执行后进程中断")
                }
                firstPrompt.complete(Unit)
                return obj("accepted" to true)
            }
            override suspend fun interrupt(sessionId: String, generationId: String) = obj()
            override suspend fun respond(sessionId: String, handle: String, allow: Boolean) = obj()
            override suspend fun models(sessionId: String) = RemoteModelCatalog(emptyList(), emptyMap())
            override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection) = selection
        }
        val staging = EncryptedAttachmentStagingStore(File(context.noBackupFilesDir, "unknown-retry-staging"), key.getOrCreate(), "scope", persistent = true)
        val staged = staging.stage(LocalAttachmentSelection("file.txt", "text/plain", AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }))
        val draft = AttachmentDraft(AttachmentDraftId("draft"), "file.txt", "text/plain", staged.sizeBytes, "sha256:${staged.sha256Hex}", AttachmentState.VERIFIED)
        val recovery = EncryptedAttachmentRecovery(context, localScope, key)
        init { recovery.save(listOf(RecoveredAttachmentDraft(draft, staged, null))) }
        val coordinator = RemoteAttachmentCoordinator(carrier, test.backgroundScope, staging, recovery)
        val repository = RemoteConversationRepository(carrier, workspace, test.backgroundScope, { local }, coordinator::promptContent)
        val message = OutgoingMessage(ClientMessageId("original-message"), "附件只传一次", listOf("draft"))
        fun openMirror() = EncryptedConversationMirror(context, localScope, key, UnconfinedTestDispatcher(test.testScheduler))
        var mirror = openMirror()
        var media = EncryptedHistoryMediaCache(context, localScope, keyProvider = key)
        fun controller(source: ConversationRepository = repository) = WorkbenchController(test, source, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { localScope }, attachmentCoordinator = coordinator, persistence = mirror,
            persistenceDispatcher = UnconfinedTestDispatcher(test.testScheduler), media = media,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))

        private fun runCurrent() = test.runCurrent()

        suspend fun loseBothReceipts() {
            val firstError = assertUnsentUpload(repository, local, message)
            assertEquals(0, prompts)
            mirror.saveSendAtoms(local, listOf(LocalSendAtom(ConversationId(local), message.clientMessageId,
                listOf(MessagePart.Text(message.text), MessagePart.Attachment(draft.id, draft.filename, draft.mediaType,
                    sizeBytes = draft.sizeBytes, sha256 = draft.sha256)), 1,
                submissionState = LocalSubmissionState.FAILED, submissionErrorCode = firstError)))
            coordinator.archiveSubmitted(local, "draft", media)
            val first = controller()
            runCurrent(); first.openThread(local); runCurrent()
            first.retryPendingSubmissions(); runCurrent()
            // 历史原件查询会进入真实 IO；等待真实载体检查点，不用虚拟调度次数代替完成事实。
            withContext(Dispatchers.Default) { withTimeout(5_000) { channel.secondCommit.await() } }
            runCurrent()
            assertEquals(2, channel.commits)
            assertEquals(0, prompts)
            assertTrue(mirror.loadSendAtoms(local).single().submissionErrorCode!!.startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:"))
            first.closeAndAwait(); runCurrent()
        }

        suspend fun recoverFirstPrompt() {
            // 正常关闭会退休镜像存储；界面重建须从相同加密目录重新打开，原上传连接仍在。
            mirror = openMirror()
            media = EncryptedHistoryMediaCache(context, localScope, keyProvider = key)
            val restored = controller()
            runCurrent(); restored.openThread(local); runCurrent()
            restored.retryPendingSubmissions(); runCurrent()
            withContext(Dispatchers.Default) { withTimeout(5_000) { firstPrompt.await() } }
            runCurrent()
            assertEquals(3, channel.commits)
            assertEquals(1, channel.opens)
            assertEquals(1, channel.publications)
            assertEquals(1, channel.ids.size)
            assertEquals(1, prompts)
            // ACP 受理回执只表示开始。复用仓储的下一次普通发送必须等同一轮真实结束。
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to "session",
                "update" to obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))))
            runCurrent()
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
            restored.closeAndAwait()
        }

        suspend fun retryOnceAcrossRestart() {
            mirror = openMirror()
            media = EncryptedHistoryMediaCache(context, localScope, keyProvider = key)
            // 直接从加密发送原子发起安全重试；真实 prompt 入口重开存储验证许可已消费。
            mirror.saveSendAtoms(local, listOf(LocalSendAtom(ConversationId(local), ClientMessageId("safe-retry"),
                listOf(MessagePart.Text("安全许可只用一次")), 2, submissionState = LocalSubmissionState.FAILED,
                submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT")))
            val safe = controller()
            runCurrent(); safe.openThread(local); runCurrent()
            safe.retryPendingSubmissions(); runCurrent()
            withContext(Dispatchers.Default) { withTimeout(5_000) { safePrompt.await() } }
            runCurrent()
            assertEquals(2, prompts)
            safe.closeAndAwait(); repository.close()
            mirror = openMirror()
            media = EncryptedHistoryMediaCache(context, localScope, keyProvider = key)
            val restartedRepository = RemoteConversationRepository(carrier, workspace, test.backgroundScope, { local }, coordinator::promptContent)
            val restarted = controller(restartedRepository)
            runCurrent(); restarted.openThread(local); runCurrent()
            restarted.retryPendingSubmissions(); runCurrent()
            assertEquals("执行后重建不能再次消费旧的未发送许可", 2, prompts)
            restarted.closeAndAwait(); restartedRepository.close(); mirror.closeStore()
        }
    }
}
