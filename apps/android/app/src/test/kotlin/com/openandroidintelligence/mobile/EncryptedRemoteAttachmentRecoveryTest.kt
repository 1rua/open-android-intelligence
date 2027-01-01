package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedAttachmentRecovery
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun uploadTestKey(value: Byte) = object : AesGcmKeyProvider {
    override fun getOrCreate() = SecretKeySpec(ByteArray(32) { value }, "AES")
    override fun delete() = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedRemoteAttachmentRecoveryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    @Test fun `原上传身份与未知阶段经过真实加密存储重开仍保持且账号隔离`() {
        val key = uploadTestKey(73)
        val scope = ConversationScope("remote_upload", "endpoint", "account", "install")
        val upload = RemoteAttachmentUpload("完整授权作用域", "original-session", "original-upload", "connection", 3,
            RemoteAttachmentUploadPhase.COMMIT_UNKNOWN, 3, "hash")
        val record = RecoveredAttachmentDraft(AttachmentDraft(AttachmentDraftId("draft"), "file.txt", "text/plain", 3,
            "sha256:hash", AttachmentState.OUTCOME_UNKNOWN), StagedAttachmentContent("staged", 3, "hash"), null, remoteUpload = upload)
        EncryptedAttachmentRecovery(context, scope, key).save(listOf(record))
        val restored = EncryptedAttachmentRecovery(context, scope, key).load().single()
        assertEquals(upload, restored.remoteUpload)
        assertEquals(record.content, restored.content)
        assertTrue(EncryptedAttachmentRecovery(context, scope.copy(accountId = "other"), key).load().isEmpty())
        val confirmed = record.copy(remoteUpload = upload.copy(phase = RemoteAttachmentUploadPhase.CONFIRMED, path = "./file.txt", name = "file.txt"))
        EncryptedAttachmentRecovery(context, scope, key).save(listOf(confirmed))
        assertEquals(confirmed.remoteUpload, EncryptedAttachmentRecovery(context, scope, key).load().single().remoteUpload)
    }
    @Test fun `前置校验失败经加密合并重开后仍保留未发送事实与具体校验码`() = runBlocking {
        val key = uploadTestKey(74)
        val scope = ConversationScope("remote_validation", "endpoint", "account", "install")
        val first = EncryptedConversationMirror(context, scope, key)
        val atom = LocalSendAtom(ConversationId("session"), ClientMessageId("message"), listOf(MessagePart.Text("test")), 1)
        first.saveSendAtoms("session", listOf(atom))
        val code = "REMOTE_SUBMISSION_NOT_SENT:MESSAGE_TEXT_TOO_LONG"
        first.saveSendAtoms("session", listOf(atom.copy(submissionState = LocalSubmissionState.FAILED, submissionErrorCode = code)))
        first.closeStore()
        val reopened = EncryptedConversationMirror(context, scope, key)
        val saved = reopened.loadSendAtoms("session").single()
        assertEquals(LocalSubmissionState.FAILED, saved.submissionState)
        assertEquals(code, saved.submissionErrorCode)
        reopened.closeStore()
    }

    @Test fun `未知附件未发送事实合并后可重开读取且发送边界空值必须消费旧许可`() = runBlocking {
        val key = uploadTestKey(75)
        val scope = ConversationScope("remote_unknown_merge", "endpoint", "account", "install")
        val atom = LocalSendAtom(ConversationId("session"), ClientMessageId("message"), listOf(MessagePart.Text("正文")), 1,
            submissionState = LocalSubmissionState.OUTCOME_UNKNOWN,
            submissionErrorCode = "REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:REMOTE_ATTACHMENT_OUTCOME_UNKNOWN")
        val first = EncryptedConversationMirror(context, scope, key)
        first.saveSendAtoms("session", listOf(atom))
        first.saveSendAtoms("session", listOf(atom.copy(submissionErrorCode = "REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:RPC_TIMEOUT")))
        first.closeStore()
        val reopened = EncryptedConversationMirror(context, scope, key)
        assertEquals("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:RPC_TIMEOUT", reopened.loadSendAtoms("session").single().submissionErrorCode)
        reopened.saveSendAtoms("session", listOf(atom.copy(submissionErrorCode = null)))
        reopened.closeStore()
        val consumed = EncryptedConversationMirror(context, scope, key)
        assertNull("发送边界的空值不能被旧许可复活", consumed.loadSendAtoms("session").single().submissionErrorCode)
        consumed.saveSendAtoms("session", listOf(atom.copy(submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT")))
        assertNull("普通未知状态不能带上安全重发许可", consumed.loadSendAtoms("session").single().submissionErrorCode)
        consumed.closeStore()
    }

    @Test fun `常规创建被拒经加密镜像重开后保留creationClientId并先发只读权限`() = runTest {
        val harness = EncryptedDraftHarness(this, "r3_1_creation_id_persist")
        val firstMirror = harness.openMirror()
        val first = harness.newController(firstMirror, null)
        val savedCreationId: String
        val clientId: String
        try {
            runCurrent()
            harness.failNextCreate = RemoteRpcException("CREATE_REJECTED", RemoteDeliveryOutcome.REJECTED)
            first.startDraftThread()
            harness.repository.metadata.selectDraftPermission("read-only")
            first.editDraft("同页只读被拒")
            clientId = requireNotNull(first.enqueueDraft())
            runCurrent()
            first.flushPendingPersistence()
            savedCreationId = requireNotNull(firstMirror.load()?.submission?.creationClientId)
            assertEquals(savedCreationId, harness.createIds.single())
            first.closeAndAwait()
        } finally { firstMirror.closeStore() }

        // 先直接从真实加密镜像与全新仓储实例重开重发，模拟进程重启后未改选预选仍凭持久化 creationClientId 恢复 read-only。
        val secondMirror = harness.openMirror()
        val restartedRepo = harness.createRepository()
        val second = harness.newController(secondMirror, null, restartedRepo)
        try {
            runCurrent()
            second.sendDraft()
            runCurrent()
            assertEquals(listOf(savedCreationId, savedCreationId), harness.createIds)
            val sid = harness.createdSessions.single()
            assertEquals(listOf("perm:$sid:/permission read-only", "prompt:$sid:$clientId"), harness.events)
            second.closeAndAwait()
        } finally {
            secondMirror.closeStore()
            restartedRepo.close()
            harness.repository.close()
        }
        // 旧记录缺少 creationClientId 字段时反序列化必须向后兼容默认 null。
        val compatMirror = harness.openMirror()
        try {
            writeRawSubmissionCheckpoint(compatMirror, mapOf("text" to "旧提交", "ids" to emptyList<String>(), "revision" to 0L,
                "conversationId" to null, "clientMessageId" to "cm_legacy"))
            assertNull(compatMirror.load()?.submission?.creationClientId)
        } finally { compatMirror.closeStore() }
    }

    private fun writeRawSubmissionCheckpoint(mirror: EncryptedConversationMirror, submission: Map<String, Any?>) {
        val raw = Json.canonical(Json.of(mapOf("version" to 3, "threads" to emptyList<Any>(), "threadId" to null,
            "title" to "", "messages" to emptyList<Any>(), "revisions" to emptyMap<String, Any>(), "draft" to "旧草稿",
            "draftRevision" to 0L, "attachments" to emptyList<Any>(), "submission" to submission,
            "renamed" to emptyList<Any>(), "events" to emptyList<Any>(), "batches" to emptyList<Any>()))).toByteArray()
        mirror.documents.write("workbench", raw)
    }

    @Test fun `纯文字首发建会话途中新建乙经加密镜像重启后甲乙均不丢失`() = runTest {
        val harness = EncryptedDraftHarness(this, "r3_2_inflight_plain_draft")
        val mirror1 = harness.openMirror()
        val first = harness.newController(mirror1, null)
        val gate = CompletableDeferred<Unit>()
        harness.pauseNextCreate = gate
        val clientA: String
        val creationA: String
        try {
            runCurrent()
            first.startDraftThread()
            first.editDraft("甲纯文字在途")
            clientA = requireNotNull(first.enqueueDraft())
            runCurrent()
            creationA = harness.createIds.single()
            first.startDraftThread()
            first.editDraft("乙草稿")
            first.flushPendingPersistence()
            val saved = requireNotNull(mirror1.load())
            assertEquals("乙草稿", saved.draft)
            val failedA = saved.failedDraftCreations.single()
            assertEquals(clientA, failedA.submission.clientMessageId)
            assertEquals("甲纯文字在途", failedA.submission.text)
            assertEquals(creationA, failedA.creationClientId)
            first.closeAndAwait()
        } finally {
            gate.complete(Unit)
            mirror1.closeStore()
        }

        val mirror2 = harness.openMirror()
        val restarted = harness.newController(mirror2, null)
        try {
            runCurrent()
            assertEquals("乙草稿", restarted.state.value.draft)
            assertEquals(clientA, restarted.state.value.failedDraftCreations.single().clientMessageId)
            restarted.editDraft("")
            assertTrue(restarted.restoreFailedDraftCreation(clientA))
            assertEquals("甲纯文字在途", restarted.state.value.draft)
            restarted.closeAndAwait()
        } finally {
            mirror2.closeStore()
            harness.repository.close()
        }
    }

    @Test fun `双新建页LOCAL_PREPARING图片重开再保存保留两条并可分别恢复提交`() = runTest {
        val harness = EncryptedDraftHarness(this, "r3_3_dual_preparing_images")
        val uploads = listOf("img_a", "img_b").associateWith(::preparingUpload)
        val coord = harness.preparingCoordinator(uploads)
        val mirror1 = harness.openMirror()
        val first = harness.newController(mirror1, coord)
        val clientA: String
        val clientB: String
        val creationIds: List<String>
        try {
            runCurrent()
            clientA = enqueuePreparingDraft(first, harness, "图片甲", "read-only", withModel = true)
            clientB = enqueuePreparingDraft(first, harness, "图片乙", "workspace-write")
            first.flushPendingPersistence()
            val saved1 = requireNotNull(mirror1.load())
            assertEquals(setOf(clientA, clientB), saved1.pendingSubmissions.map { it.clientMessageId }.toSet())
            creationIds = saved1.pendingSubmissions.mapNotNull { it.creationClientId }
            assertEquals(2, creationIds.distinct().size)
            first.closeAndAwait()
        } finally { mirror1.closeStore() }

        val mirror2 = harness.openMirror()
        // 一并重建远端仓储，排除旧进程仍在内存里保留预选的假阳性。
        harness.repository.close()
        val recovered = harness.createRepository()
        val restarted = harness.newController(mirror2, coord, recovered)
        try {
            runCurrent()
            restarted.flushPendingPersistence()
            val saved2 = requireNotNull(mirror2.load())
            assertEquals(setOf(clientA, clientB), saved2.pendingSubmissions.map { it.clientMessageId }.toSet())
            assertEquals(creationIds.toSet(), saved2.pendingSubmissions.mapNotNull { it.creationClientId }.toSet())
            assertTrue(harness.createdSessions.isEmpty())
            // 主动恢复并放行两张图片校验，两条须分别创建独立会话并各自发送。
            restarted.retryPendingSubmissions()
            uploads.forEach { (id, state) -> state.value = AttachmentDraftState(AttachmentDraftId(id), AttachmentState.VERIFIED, progress = 1f) }
            runCurrent()
            assertEquals(2, harness.createdSessions.distinct().size)
            assertEquals(setOf(clientA, clientB), harness.prompts.map { it.second }.toSet())
            harness.assertSelectionsBeforePrompt(clientA, clientB)
            restarted.closeAndAwait()
        } finally {
            mirror2.closeStore()
            recovered.close()
        }
    }

    @Test fun `预选写入失败时不单独保存可重试的图片提交且恢复后能补写`() = runTest {
        verifyEditedImage(RemoteDeliveryOutcome.NOT_SENT)
        verifyEditedImage(RemoteDeliveryOutcome.UNKNOWN)
    }

    private suspend fun TestScope.verifyEditedImage(outcome: RemoteDeliveryOutcome) {
        val harness = EncryptedDraftHarness(this, "pending_settings_failure_$outcome")
        val mirror = harness.openMirror()
        val upload = preparingUpload("a")
        val controller = harness.newController(mirror, harness.preparingCoordinator(mapOf("a" to upload)))
        try {
            harness.rejectSelectionSave = true
            val client = enqueuePreparingDraft(controller, harness, "待核验", "read-only")
            runCurrent()
            assertTrue(controller.state.value.notice?.contains("LOCAL_SAVE_FAILED") == true)
            // 事件补写也会等待同一笔保存，必须能识别瞬时磁盘故障。
            assertTrue("保留可重试的磁盘故障", runCatching { controller.flushPendingPersistence() }.exceptionOrNull() is java.io.IOException)
            assertTrue(harness.savedSelections.isEmpty())
            assertTrue(mirror.load()?.pendingSubmissions.isNullOrEmpty())
            assertNull(mirror.load()?.submission)
            harness.rejectSelectionSave = false
            controller.flushPendingPersistence()
            val saved = requireNotNull(mirror.load()).pendingSubmissions.single()
            assertEquals(client, saved.clientMessageId)
            assertEquals("read-only", harness.savedSelections["creation:${saved.creationClientId}"]?.permission)
            assertTrue(harness.createdSessions.isEmpty())
            // 验图后创建失败，原页编辑正文只换消息号，不丢权限或留下旧的待恢复图片。
            harness.failNextCreate = RemoteRpcException("RPC_TIMEOUT", outcome)
            upload.value = upload.value.copy(state = AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            controller.editDraft("核验后改稿")
            val retry = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertNotEquals(client, retry)
            assertEquals(saved.creationClientId, harness.createIds.first())
            harness.assertRetry(outcome, "read-only", retry, controller.state.value, "核验后改稿", "a")
            if (outcome == RemoteDeliveryOutcome.NOT_SENT) assertTrue(mirror.load()?.pendingSubmissions.isNullOrEmpty())
        } finally {
            harness.rejectSelectionSave = false
            controller.closeAndAwait()
            mirror.closeStore()
            harness.repository.close()
        }
    }

    @Test fun `重启后新消息与创建失败后移图的原稿各自保留权限`() = runTest {
        verifyImageRestart(null)
        verifyImageRestart(RemoteDeliveryOutcome.NOT_SENT)
        verifyImageRestart(RemoteDeliveryOutcome.UNKNOWN)
    }

    private suspend fun TestScope.verifyImageRestart(outcome: RemoteDeliveryOutcome?) {
        val harness = EncryptedDraftHarness(this, "separate_recovered_image_$outcome")
        val upload = preparingUpload("a")
        val coord = harness.preparingCoordinator(mapOf("a" to upload))
        val original = harness.openMirror()
        val first = harness.newController(original, coord)
        val image = enqueuePreparingDraft(first, harness, "原图片", "workspace-write")
        if (outcome != null) {
            harness.failNextCreate = RemoteRpcException("RPC_TIMEOUT", outcome)
            upload.value = upload.value.copy(state = AttachmentState.VERIFIED)
            runCurrent()
            first.removeAttachment("a")
        }
        first.closeAndAwait()
        original.closeStore()
        harness.repository.close()

        val mirror = harness.openMirror()
        val repo = harness.createRepository()
        val second = harness.newController(mirror, coord, repo)
        try {
            runCurrent()
            if (outcome != null) {
                assertTrue(second.state.value.attachments.isEmpty())
                val retry = requireNotNull(second.enqueueDraft())
                runCurrent()
                harness.assertRetry(outcome, "workspace-write", retry, second.state.value, "原图片")
                return
            }
            second.startDraftThread()
            second.editDraft("新消息")
            val text = requireNotNull(second.enqueueDraft())
            runCurrent()
            assertEquals(listOf("prompt:hs-1:$text"), harness.events)
            second.startDraftThread()
            second.retryPendingSubmissions()
            upload.value = AttachmentDraftState(AttachmentDraftId("a"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            assertEquals(listOf("perm:hs-2:/permission workspace-write", "prompt:hs-2:$image"), harness.events.drop(1))
        } finally {
            second.closeAndAwait()
            mirror.closeStore()
            repo.close()
        }
    }

    private fun preparingUpload(id: String) =
        MutableStateFlow(AttachmentDraftState(AttachmentDraftId(id), AttachmentState.LOCAL_PREPARING))

    private fun TestScope.enqueuePreparingDraft(
        controller: WorkbenchController, harness: EncryptedDraftHarness, text: String, preset: String, withModel: Boolean = false,
    ): String {
        controller.startDraftThread()
        harness.repository.metadata.selectDraftPermission(preset)
        if (withModel) harness.repository.metadata.selectDraftModel(RemoteModelSelection(ModelKey("chosen", "harness")))
        val image = AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        controller.addAttachment(LocalAttachmentSelection("$text.png", "image/png", image))
        runCurrent()
        controller.editDraft(text)
        return requireNotNull(controller.enqueueDraft())
    }

    private class EncryptedDraftHarness(private val test: TestScope, profile: String) {
        private val context = ApplicationProvider.getApplicationContext<Application>()
        private val scope = ConversationScope(profile, "endpoint", "account", "install")
        private val key = uploadTestKey(78)
        val createIds = mutableListOf<String>()
        val createdSessions = mutableListOf<String>()
        val events = mutableListOf<String>()
        val prompts = mutableListOf<Pair<String, String>>()
        val createCounter = AtomicInteger(0)
        var pauseNextCreate: CompletableDeferred<Unit>? = null
        var failNextCreate: Throwable? = null
        // 工作台两次尝试须沿用创建号。只有确认首次没有派发时，电脑才应再次收到创建请求。
        fun assertRetry(outcome: RemoteDeliveryOutcome, permission: String, retry: String,
            state: WorkbenchUiState, text: String, vararg attachments: String) {
            val id = createIds.first()
            assertEquals(listOf(id, id), createIds)
            if (outcome == RemoteDeliveryOutcome.NOT_SENT) {
                assertEquals(2, createCounter.get())
                assertEquals(listOf("perm:hs-2:/permission $permission", "prompt:hs-2:$retry"), events)
                return
            }
            assertEquals(1, createCounter.get())
            assertTrue(createdSessions.isEmpty() && events.isEmpty())
            val selection = requireNotNull(savedSelections["creation:$id"])
            assertTrue(selection.preparedOutcomeUnknown)
            assertEquals(permission, selection.permission)
            assertEquals(text, state.draft)
            assertEquals(attachments.toList(), state.attachments.map { it.id.value })
        }
        fun assertSelectionsBeforePrompt(clientA: String, clientB: String) {
            val a = prompts.single { it.second == clientA }.first
            val b = prompts.single { it.second == clientB }.first
            assertEquals(listOf("model:$a:chosen", "perm:$a:/permission read-only", "prompt:$a:$clientA"), events.filter { ":$a:" in it })
            assertEquals(listOf("perm:$b:/permission workspace-write", "prompt:$b:$clientB"), events.filter { ":$b:" in it })
        }
        var rejectSelectionSave = false
        val savedSelections = mutableMapOf<String, RemoteDraftSettings.Selection>()
        private val selectionStorage = object : RemoteDraftSettings.Storage {
            override suspend fun load() = savedSelections.toMap()
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
                if (rejectSelectionSave) throw java.io.IOException()
                savedSelections.clear(); savedSelections.putAll(records)
            }
        }
        private val channel = object : RemoteRpcChannel {
            override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "conn-$profile", 1)
            override val capabilities = setOf("harness.remote.v3")
            override val events = emptyFlow<RemoteRpcEvent>()
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                if (method != "harness.remote.call") return Json.of(emptyMap<String, Any>())
                val endpoint = JsonFields.string(params, "endpoint")
                val args = JsonFields.obj(JsonFields.field(JsonFields.obj(JsonFields.field(params, "payload")), "args"))
                return Json.of(mapOf("ok" to true, "value" to handle(endpoint, args)))
            }
            private suspend fun handle(endpoint: String?, args: JsonValue.JObject?): Any = when (endpoint) {
                "session/list" -> mapOf("items" to emptyList<Any>())
                "session/create" -> {
                    val idx = createCounter.incrementAndGet()
                    pauseNextCreate?.also { pauseNextCreate = null }?.await()
                    failNextCreate?.let { failNextCreate = null; throw it }
                    val sid = "hs-$idx"
                    createdSessions += sid
                    mapOf("sessionId" to sid, "title" to "会话$idx", "createdAt" to idx.toLong(), "updatedAt" to idx.toLong())
                }
                "session/selectModel" -> {
                    val request = JsonFields.obj(JsonFields.field(args, "request"))
                    val sid = JsonFields.string(request, "sessionId")
                    this@EncryptedDraftHarness.events += "model:$sid:${JsonFields.string(request, "model")}"
                    mapOf("selected" to request)
                }
                // 模拟电脑确认新会话的可写目录，重开后仍须从远端核验预选。
                "permissionPresets/catalog" -> mapOf("options" to listOf(mapOf("value" to "read-only"), mapOf("value" to "workspace-write")))
                "commands/execute" -> {
                    val sid = JsonFields.string(args, "agentId")!!
                    val line = JsonFields.string(args, "line")!!
                    this@EncryptedDraftHarness.events += "perm:$sid:$line"
                    mapOf("result" to mapOf("kind" to "success", "currentValue" to line.removePrefix("/permission ")))
                }
                "session/projections" -> mapOf("kind" to "sequenced", "asOfSeq" to 1, "values" to emptyMap<String, Any>())
                "session/prompt" -> {
                    val req = JsonFields.obj(JsonFields.field(args, "request"))
                    val sid = JsonFields.string(req, "sessionId")!!
                    val rid = JsonFields.string(req, "requestId")!!
                    prompts += sid to rid
                    this@EncryptedDraftHarness.events += "prompt:$sid:$rid"
                    mapOf("accepted" to true)
                }
                else -> emptyMap<String, Any>()
            }
            override suspend fun close() = Unit
        }
        private val ep = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("harness"), "ws")
        val repository = createRepository()

        fun createRepository() = RemoteConversationRepository(
            HarnessSessionCarrier(channel), RemoteWorkspace(AgentEndpoint(ep, "工作区"), "/ws"), test.backgroundScope, { null },
            attachmentContent = { _, _ -> listOf(Json.of(mapOf("type" to "text", "text" to "[img]")) as JsonValue.JObject) },
            draftSettings = RemoteDraftSettings(selectionStorage),
        ).also { repo ->
            val presets = listOf(PermissionPresetOption("read-only", "只读"), PermissionPresetOption("workspace-write", "读写"))
            repo.metadata.rememberPermission(SessionPermissionState(options = presets, supported = true))
        }

        fun openMirror() = EncryptedConversationMirror(context, scope, key, UnconfinedTestDispatcher(test.testScheduler))

        fun newController(
            mirror: EncryptedConversationMirror, coord: AttachmentDraftCoordinator?, targetRepo: RemoteConversationRepository = repository,
        ): WorkbenchController {
            val wrapped = object : ConversationRepository by targetRepo, GenerationTracker by targetRepo,
                EventCommitBarrier by targetRepo, MessageOutcomeQuery by targetRepo, DraftCreationSource {
                override fun enterDraft(discardPrevious: Boolean) = targetRepo.metadata.enterDraft(discardPrevious)
                override fun reserveDraftCreation(stillOwnsDraft: () -> Boolean): ConversationCreationDispatch? {
                    val dispatch = targetRepo.reserveDraftCreation(stillOwnsDraft = stillOwnsDraft) ?: return null
                    return object : ConversationCreationDispatch by dispatch {
                        override suspend fun createConversation(
                            scope: ConversationScope, clientConversationId: String, beforeDispatch: suspend () -> Unit,
                        ): Conversation {
                            createIds += clientConversationId
                            return dispatch.createConversation(scope, clientConversationId, beforeDispatch)
                        }
                    }
                }
            }
            return WorkbenchController(test, wrapped, object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            }, { scope }, attachmentCoordinator = coord, persistence = mirror,
                persistenceDispatcher = UnconfinedTestDispatcher(test.testScheduler),
                lazyDraftCreation = true, restoreLastThread = false, replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        }

        fun preparingCoordinator(uploads: Map<String, MutableStateFlow<AttachmentDraftState>>): AttachmentDraftCoordinator {
            val drafts = uploads.keys.associateWith { id ->
                AttachmentDraft(AttachmentDraftId(id), "$id.png", "image/png", 3L, "sha256:" + "0".repeat(64), AttachmentState.LOCAL_PREPARING)
            }
            val next = AtomicInteger(0)
            val ids = uploads.keys.toList()
            return object : AttachmentDraftCoordinator {
                override suspend fun prepare(selection: LocalAttachmentSelection) = drafts.getValue(ids[next.getAndIncrement() % ids.size])
                override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
                    SubmitIntentId("i_$draftId"), ClientMessageId("c_$draftId"), revision, "")
                override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
                override fun observe(draftId: String): Flow<AttachmentDraftState> = uploads.getValue(draftId)
                override fun retry(draftId: String) = Unit
                override suspend fun discard(draftId: String) = Unit
                override suspend fun releaseAfterSubmit(draftId: String) = Unit
                override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
                override fun restoredDrafts() = drafts.values.toList()
            }
        }
    }
}
