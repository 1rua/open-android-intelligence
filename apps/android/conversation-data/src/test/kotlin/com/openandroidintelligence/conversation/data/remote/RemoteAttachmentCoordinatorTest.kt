package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * 验证 RemoteAttachmentCoordinator 图片多模态内容块传输、后端白名单移除以及非图片附件回退上传。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteAttachmentCoordinatorTest : RemoteRepositoryFixture() {
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )

    @Test
    fun `同一工作区重连保留临时附件和进行中的本地校验`() = runTest {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val staging = object : LocalAttachmentStagingStore {
            val deleted = mutableListOf<String>()
            override fun stage(selection: LocalAttachmentSelection, onBytesStaged: (Long) -> Unit, isCancelled: () -> Boolean): StagedAttachmentContent {
                onBytesStaged(2)
                started.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
                check(!isCancelled())
                return StagedAttachmentContent("local", png.size.toLong(), "hash")
            }
            override fun openStream(stagedId: String) = ByteArrayInputStream(png)
            override fun delete(stagedId: String) { deleted += stagedId }
            override fun cleanupExpired(nowMillis: Long, maxAgeMillis: Long) = Unit
            override fun cleanup() = Unit
        }
        val recovery = Recovery()
        val state = RemoteAttachmentCoordinator.DraftState()
        val oldScope = CoroutineScope(Job() + Dispatchers.IO)
        val old = RemoteAttachmentCoordinator(TestCarrier("dsh"), oldScope, staging, recovery, draftState = state)
        val draft = old.prepare(LocalAttachmentSelection("image.png", "image/png", AttachmentContentSource { ByteArrayInputStream(byteArrayOf()) }, recoverAfterRestart = false))
        try {
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            oldScope.cancel()
            val next = RemoteAttachmentCoordinator(TestCarrier("dsh"), backgroundScope, staging, recovery, draftState = state)
            assertEquals(2L, next.observe(draft.id.value).first().transferredBytes)
            finish.countDown()
            next.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
            assertEquals(draft.id, next.restoredDrafts().single().id)
            assertTrue(recovery.records.isEmpty())
            assertTrue(RemoteAttachmentCoordinator(TestCarrier("dsh"), backgroundScope, staging, recovery).restoredDrafts().isEmpty())
            assertEquals("image", next.promptContent(RemoteLocalIds.encode("session"), draft.id.value).single().text("type"))
            val observer = next.observe(draft.id.value)
            next.discard(draft.id.value)
            assertEquals(listOf("local"), staging.deleted)
            assertEquals(AttachmentState.TERMINAL_FAILURE, next.observe(draft.id.value).first().state)
            assertEquals(AttachmentState.TERMINAL_FAILURE, observer.first().state)
        } finally {
            finish.countDown()
            oldScope.cancel()
            state.close()
        }
    }

    private class Recovery(var records: List<RecoveredAttachmentDraft> = emptyList()) : AttachmentDraftRecoveryStore {
        override fun load() = records
        override fun save(records: List<RecoveredAttachmentDraft>) { this.records = records }
    }

    private class Staging(val files: MutableMap<String, ByteArray> = mutableMapOf()) : LocalAttachmentStagingStore {
        val deleted = mutableListOf<String>()
        val opens = mutableListOf<String>()
        fun put(stagedId: String, bytes: ByteArray) { files[stagedId] = bytes }
        override fun stage(selection: LocalAttachmentSelection, onBytesStaged: (Long) -> Unit, isCancelled: () -> Boolean): StagedAttachmentContent {
            val bytes = selection.contentSource.openStream().use { it.readBytes() }
            val id = "staged_${files.size + 1}"
            files[id] = bytes
            return StagedAttachmentContent(id, bytes.size.toLong(), "hash_${files.size}")
        }
        override fun openStream(stagedId: String): ByteArrayInputStream {
            opens.add(stagedId)
            return ByteArrayInputStream(files[stagedId] ?: error("FILE_NOT_FOUND: $stagedId"))
        }
        override fun delete(stagedId: String) { deleted += stagedId }
        override fun cleanupExpired(nowMillis: Long, maxAgeMillis: Long) = Unit
        override fun cleanup() = Unit
    }

    private class DummyChannel(override val capabilities: Set<String> = emptySet()) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val events = emptyFlow<RemoteRpcEvent>()
        val calls = mutableListOf<String>()
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method
            val upload = params.requiredText("uploadId")
            return when (method) {
                "workspace.upload.open" -> {
                    val total = params.number("totalBytes") ?: 20L
                    obj("uploadId" to upload, "chunkBytes" to total.toInt().coerceAtLeast(1))
                }
                "workspace.upload.chunk" -> {
                    val count = params.text("data")?.let { Base64.getDecoder().decode(it).size.toLong() } ?: 20L
                    val offset = (params.number("offset") ?: 0L) + count
                    obj("uploadId" to upload, "receivedBytes" to offset)
                }
                "workspace.upload.commit" -> {
                    val name = "archive.zip"
                    obj("bytes" to 20L, "name" to name, "path" to "./$name")
                }
                "workspace.upload.abort" -> obj()
                else -> error("UNEXPECTED_CALL: $method")
            }
        }
        override suspend fun close() = Unit
    }

    private class TestCarrier(
        override val backend: String,
        override val channel: RemoteRpcChannel = DummyChannel(),
    ) : RemoteSessionCarrier {
        override val capabilities: Set<com.openandroidintelligence.conversation.remote.SessionCapability> =
            setOf(com.openandroidintelligence.conversation.remote.SessionCapability.SEND, com.openandroidintelligence.conversation.remote.SessionCapability.STREAM)
        override suspend fun workspaces(): List<RemoteWorkspace> = emptyList()
        override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage = RemoteSessionPage(emptyList())
        override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow = RemoteSessionRow("1", "", 0, 0)
        override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage = RemoteHistoryPage(emptyList())
        override fun follow(sessionId: String) = emptyFlow<JsonValue>()
        override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue = obj()
        override suspend fun interrupt(sessionId: String, generationId: String): JsonValue = obj()
        override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue = obj()
        override suspend fun models(sessionId: String): RemoteModelCatalog = RemoteModelCatalog(emptyList(), emptyMap())
        override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection = selection
    }

    /** 只替换远端 RPC，在提交时还原真实分片。 */
    private class ImageChannel(val limits: JsonValue? = null) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1", "agent.acp.v1", "agent.acp.hermes.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<String>()
        private val bytes = ByteArrayOutputStream()
        lateinit var sent: JsonValue
        val projections = ArrayDeque<JsonValue>()
        var beforeTransfer = {}
        val uploaded = CompletableDeferred<Unit>()
        var expectedBytes = 0L

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method
            when {
                method == "harness.remote.call" -> return harnessResponse(params)
                method == "codex.app.call" -> assertEquals("thread/resume", params.text("method"))
                method.endsWith(".stream.open") || method.endsWith(".stream.close") -> Unit
                method.endsWith(".transfer.open") -> {
                    expectedBytes = requireNotNull(params.number("totalBytes"))
                    beforeTransfer()
                    bytes.reset()
                }
                method.endsWith(".transfer.chunk") -> bytes.write(Base64.getDecoder().decode(params.requiredText("data")))
                method.endsWith(".transfer.commit") -> {
                    assertEquals(expectedBytes, bytes.size().toLong())
                    sent = RemoteWireJson.decode(bytes.toByteArray())
                    uploaded.complete(Unit)
                    return obj("kind" to "inline", "response" to obj())
                }
                method.endsWith(".transfer.close") -> Unit
                else -> error("不应调用 $method")
            }
            return obj()
        }
        private fun harnessResponse(params: JsonValue.JObject): JsonValue {
            if (params.text("endpoint") == "session/list") return obj("items" to emptyList<String>())
            assertEquals("session/projections", params.text("endpoint"))
            if (projections.isNotEmpty()) return projections.removeFirst()
            return obj("values" to if (limits == null) obj() else obj("imageLimits" to limits))
        }

        override suspend fun close() = Unit
    }

    private suspend fun CoroutineScope.imageContent(
        carrier: RemoteSessionCarrier, bytes: ByteArray = png, mimeType: String = "image/png",
    ): List<JsonValue> {
        val coordinator = RemoteAttachmentCoordinator(carrier, this, Staging(), Recovery())
        val selection = LocalAttachmentSelection("sample.png", mimeType, AttachmentContentSource { ByteArrayInputStream(bytes) })
        val draft = coordinator.prepare(selection)
        coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
        return coordinator.promptContent(RemoteLocalIds.encode("session"), draft.id.value)
    }

    @Test
    fun `真实协调器与三种载体的图片分片仅发送各自允许的字段和原始字节`() = runTest {
        val channel = ImageChannel()
        val carriers = listOf(AcpSessionCarrier(channel, "hermes"), HarnessSessionCarrier(channel), CodexSessionCarrier(channel))
        val data = Base64.getEncoder().encodeToString(png)
        for (carrier in carriers) {
            val content = backgroundScope.imageContent(carrier)
            carrier.prompt("session", "message", content)
            val sent = channel.sent
            val block = when (carrier) {
                is HarnessSessionCarrier -> sent.at("payload")?.at("args")?.at("request")?.requiredArray("content")
                is CodexSessionCarrier -> sent.at("params")?.requiredArray("input")
                else -> sent.at("params")?.requiredArray("prompt")
            }?.single()?.objectValue()?.fields?.toMap()
            val expected = when (carrier) {
                is HarnessSessionCarrier -> obj("type" to "image", "mediaType" to "image/png", "data" to data, "name" to "sample.png")
                is CodexSessionCarrier -> obj("type" to "image", "mediaType" to "image/png", "data" to data)
                else -> obj("type" to "image", "mimeType" to "image/png", "data" to data)
            }
            assertEquals(carrier.backend, expected.fields.toMap(), block)
        }
    }

    @Test
    fun `ACP只允许宿主声明支持图片的后端且每条至多四张`() = runTest {
        for (backend in listOf("cursor", "opencode", "pi", "claude", "unknown")) {
            val channel = ImageChannel()
            val error = assertFailsWith<RemoteSessionException> {
                backgroundScope.imageContent(AcpSessionCarrier(channel, backend))
            }
            assertEquals("IMAGE_ATTACHMENT_UNSUPPORTED", error.code)
            assertTrue(channel.calls.isEmpty())
        }
        for (backend in listOf("hermes", "antigravity", "kimi")) {
            val carrier = AcpSessionCarrier(ImageChannel(), backend)
            val image = backgroundScope.imageContent(carrier).single()
            carrier.validateImagePayloads(List(4) { image } + obj("type" to "text", "text" to "说明"))
            assertEquals("ATTACHMENT_COUNT_EXCEEDED", assertFailsWith<RemoteSessionException> {
                carrier.validateImagePayloads(List(5) { image })
            }.code)
        }
    }

    private fun limits(maxCount: Int = 2, maxTotal: Int = 136, types: List<String> = listOf("image/png")) = obj(
        "maxImageBytes" to 512, "maxImagesPerMessage" to maxCount, "maxMessageImageBytes" to maxTotal,
        "maxImagePixels" to 100, "maxImageDimension" to 10, "mediaTypes" to types,
    )

    @Test
    fun `多张高清原图只在分片传输时逐张重读且保留真实字节`() = runTest {
        val channel = ImageChannel()
        val staging = Staging()
        val carrier = CodexSessionCarrier(channel)
        val workspace = RemoteWorkspace(AgentEndpoint(key("workspace", "codex"), "工作区"), "workspace")
        val coordinator = RemoteAttachmentCoordinator(carrier, backgroundScope, staging, Recovery())
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local },
            attachmentContent = coordinator::promptContent, isImageAttachment = coordinator::isImage)
        val originals = listOf(png.copyOf(1_052_739), png.copyOf(1_052_740))
        try {
            val ids = originals.map { original ->
                val draft = coordinator.prepare(LocalAttachmentSelection("one.png", "image/png",
                    AttachmentContentSource { original.inputStream() }))
                coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
                draft.id.value
            }
            channel.beforeTransfer = { staging.opens.clear() }
            repo.submitMessage(OutgoingMessage(ClientMessageId("large"), "原图", ids))
            channel.uploaded.await()
            val images = channel.sent.at("params")!!.requiredArray("input").drop(1)
            assertEquals(2, images.size)
            originals.zip(images).forEach { (original, image) ->
                assertArrayEquals(original, Base64.getDecoder().decode(image.requiredText("data")))
                assertEquals(setOf("type", "mediaType", "data"), image.objectValue().fields.map { it.first }.toSet())
            }
            assertEquals(listOf("staged_1", "staged_2"), staging.opens)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `分片开始后暂存内容损坏不可提交且明确未送达`() = runTest {
        val channel = ImageChannel()
        val staging = Staging()
        val carrier = CodexSessionCarrier(channel)
        val workspace = RemoteWorkspace(AgentEndpoint(key("workspace", "codex"), "工作区"), "workspace")
        val coordinator = RemoteAttachmentCoordinator(carrier, backgroundScope, staging, Recovery())
        val failed = CompletableDeferred<PendingDelivery>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local },
            attachmentContent = coordinator::promptContent, isImageAttachment = coordinator::isImage,
            onEvent = { _, event -> if (event is VerifiedConversationEvent.PendingDeliveryUpdated) failed.complete(event.delivery) })
        try {
            val draft = coordinator.prepare(LocalAttachmentSelection("image.png", "image/png",
                AttachmentContentSource { png.copyOf(512 * 1024).inputStream() }))
            coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
            channel.beforeTransfer = { staging.files.getValue("staged_1")[300] = 1 }
            repo.submitMessage(OutgoingMessage(ClientMessageId("changed"), "upload", listOf(draft.id.value)))
            val delivery = failed.await()
            assertEquals(PendingDeliveryState.FAILED, delivery.state)
            assertEquals("ENCRYPTED_ATTACHMENT_CORRUPTED", delivery.failure?.code)
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", delivery.errorCode)
            assertFalse(channel.uploaded.isCompleted)
            assertTrue(channel.calls.contains("codex.app.transfer.close"))
        } finally {
            repo.close()
        }
    }

    @Test
    fun `DSH超出宿主图片数量时不读取附件也不开订阅`() = runTest {
        val channel = ImageChannel(limits(maxCount = 1))
        val workspace = RemoteWorkspace(AgentEndpoint(key("workspace", "harness"), "工作区"), "workspace")
        val repo = RemoteConversationRepository(HarnessSessionCarrier(channel), workspace, backgroundScope, { local },
            attachmentContent = { _, _ -> error("不应读取已超限的附件") }, isImageAttachment = { true })
        try {
            val failure = assertFailsWith<RemoteSessionException> {
                repo.submitMessage(OutgoingMessage(ClientMessageId("id"), "text", listOf("1", "2")))
            }
            assertEquals("ATTACHMENT_COUNT_EXCEEDED", failure.code)
            assertEquals(listOf("harness.remote.call"), channel.calls)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `DSH按当前连接的会话限额精确计算补位字节和数量`() = runTest {
        val channel = ImageChannel(limits())
        val carrier = HarnessSessionCarrier(channel)
        val first = backgroundScope.imageContent(carrier)
        val second = backgroundScope.imageContent(carrier)
        assertEquals(68, png.size)
        carrier.validateImagePayloads(first + second + obj("type" to "text", "text" to "说明"))
        assertEquals("ATTACHMENT_COUNT_EXCEEDED", assertFailsWith<RemoteSessionException> {
            carrier.validateImagePayloads(first + second + first)
        }.code)
        assertEquals(listOf("harness.remote.call"), channel.calls)
        val stricter = HarnessSessionCarrier(ImageChannel(limits(maxTotal = 135)))
        val block = backgroundScope.imageContent(stricter)
        assertEquals("IMAGE_TOO_LARGE", assertFailsWith<RemoteSessionException> {
            stricter.validateImagePayloads(block + block)
        }.code)
        val unrestricted = HarnessSessionCarrier(ImageChannel())
        val original = backgroundScope.imageContent(unrestricted).single()
        unrestricted.validateImagePayloads(List(5) { original })
    }

    @Test
    fun `DSH缺失或迁移中的投影不固化默认限额且快捷控制可刷新宿主声明`() = runTest {
        val channel = ImageChannel()
        val carrier = HarnessSessionCarrier(channel)
        channel.projections.addAll(listOf(
            JsonValue.JNull,
            obj("kind" to "cached", "values" to obj()),
            obj("kind" to "sequenced", "values" to obj("imageLimits" to limits(maxCount = 1))),
            obj("kind" to "sequenced", "values" to obj("imageLimits" to limits(maxCount = 0))),
        ))
        repeat(2) { backgroundScope.imageContent(carrier) }
        val image = backgroundScope.imageContent(carrier)
        assertEquals("ATTACHMENT_COUNT_EXCEEDED", assertFailsWith<RemoteSessionException> {
            carrier.validateImagePayloads(image + image)
        }.code)
        carrier.readQuickControlSnapshot("session")
        assertEquals("IMAGE_ATTACHMENT_UNSUPPORTED", assertFailsWith<RemoteSessionException> {
            backgroundScope.imageContent(carrier)
        }.code)
        assertTrue(channel.projections.isEmpty())
        assertEquals(5, channel.calls.size)
    }

    @Test
    fun `DSH禁用图片或声明空格式时拒绝原图且文本仍可发送`() = runTest {
        for (limits in listOf(limits(maxCount = 0), limits(types = emptyList()))) {
            val carrier = HarnessSessionCarrier(ImageChannel(limits))
            assertEquals("IMAGE_ATTACHMENT_UNSUPPORTED", assertFailsWith<RemoteSessionException> {
                backgroundScope.imageContent(carrier)
            }.code)
            carrier.validateImagePayloads(listOf(obj("type" to "text", "text" to "说明")))
        }
    }

    @Test
    fun `恢复草稿校验真实图片头且拒绝空流或无效尺寸`() = runTest {
        val channel = ImageChannel()
        val carrier = CodexSessionCarrier(channel)
        val invalid = png.copyOf().also { it.fill(0, 16, 20) }
        val failures = listOf(
            byteArrayOf() to "IMAGE_FORMAT_UNSUPPORTED",
            "伪装的图片".toByteArray() to "IMAGE_FORMAT_UNSUPPORTED",
            invalid to "IMAGE_DIMENSIONS_INVALID",
            png.copyOf(12) to "IMAGE_FORMAT_UNSUPPORTED",
            png.copyOf(33) to "IMAGE_FORMAT_UNSUPPORTED",
            "GIF89a\u0001\u0000\u0001\u0000".toByteArray() to "IMAGE_FORMAT_UNSUPPORTED",
            "RIFF\u0011\u0000\u0000\u0000WEBPVP8L\u0005\u0000\u0000\u0000/".toByteArray().copyOf(25) to "IMAGE_FORMAT_UNSUPPORTED",
        )
        for ((bytes, code) in failures) {
            assertEquals(code, assertFailsWith<RemoteSessionException> {
                backgroundScope.imageContent(carrier, bytes)
            }.code)
        }
        assertTrue(channel.calls.isEmpty())
    }

    @Test
    fun `只有起止标记却没有扫描数据的JPEG不得直接发送`() = runTest {
        val bytes = "ffd8ffc0000b080001000101011100ffdaffd9".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val failure = assertFailsWith<RemoteSessionException> {
            backgroundScope.imageContent(CodexSessionCarrier(ImageChannel()), bytes, "image/jpeg")
        }
        assertEquals("IMAGE_FORMAT_UNSUPPORTED", failure.code)
    }

    @Test
    fun `含空注释扩展的合法GIF保留原始字节`() = runTest {
        val bytes = "47494638396101000100800000000000ffffff21fe002c00000000010001000002014c003b"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val content = backgroundScope.imageContent(CodexSessionCarrier(ImageChannel()), bytes, "image/gif")
        assertArrayEquals(bytes, Base64.getDecoder().decode(content.single().requiredText("data")))
    }

    @Test
    fun `图片格式按真实字节识别且不会破坏动图`() = runTest {
        val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")
        val block = backgroundScope.imageContent(CodexSessionCarrier(ImageChannel()), gif, "image/png").single()
        assertEquals("image/gif", block.text("mediaType"))
        assertArrayEquals(gif, Base64.getDecoder().decode(block.requiredText("data")))
    }

    @Test
    fun `非图片附件若不支持workspace上传依然报错`() = runTest {
        val channel = DummyChannel(capabilities = emptySet())
        val carrier = TestCarrier(backend = "dsh", channel = channel)
        val staging = Staging()
        val recovery = Recovery()
        val coordinator = RemoteAttachmentCoordinator(carrier, backgroundScope, staging, recovery)

        val fileBytes = "text content".toByteArray()
        val selection = LocalAttachmentSelection(
            filename = "document.txt",
            mediaType = "text/plain",
            contentSource = AttachmentContentSource { ByteArrayInputStream(fileBytes) },
        )
        val draft = coordinator.prepare(selection)
        coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }

        try {
            coordinator.promptContent(RemoteLocalIds.encode("session_txt"), draft.id.value)
            fail("非图片文件在不支持 workspace.upload 时应抛出 RemoteSessionException")
        } catch (e: RemoteSessionException) {
            assertEquals("WORKSPACE_UPLOAD_UNSUPPORTED", e.code)
        }
    }

    @Test
    fun `非图片附件在支持workspace上传时正常走分块流程`() = runTest {
        val channel = DummyChannel(capabilities = setOf("workspace.upload.v1"))
        val carrier = TestCarrier(backend = "dsh", channel = channel)
        val staging = Staging()
        val recovery = Recovery()
        val coordinator = RemoteAttachmentCoordinator(carrier, backgroundScope, staging, recovery)

        val fileBytes = "regular file payload".toByteArray() // 20 bytes
        val selection = LocalAttachmentSelection(
            filename = "archive.zip",
            mediaType = "application/zip",
            contentSource = AttachmentContentSource { ByteArrayInputStream(fileBytes) },
        )
        val draft = coordinator.prepare(selection)
        coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }

        val content = coordinator.promptContent(RemoteLocalIds.encode("session_zip"), draft.id.value)
        assertTrue(channel.calls.contains("workspace.upload.open"))
        assertTrue(channel.calls.contains("workspace.upload.chunk"))
        assertTrue(channel.calls.contains("workspace.upload.commit"))
        assertEquals("./archive.zip", content.single().text("text"))
    }
}
