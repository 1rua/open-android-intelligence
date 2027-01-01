package com.openandroidintelligence.mobile.assistant

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import com.openandroidintelligence.assistant.AssistantScreenImportIpc
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentPreviewFrame
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestSupport
import com.openandroidintelligence.mobile.SwappableWorkspaceHandles
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.util.ReflectionHelpers

/** 使用真实助手桥接服务，账号与远端连接沿用运行时测试夹具。 */
internal fun withAssistantScreenImportBridge(
    conversationId: String? = null,
    wrapUploads: ((AttachmentDraftCoordinator) -> AttachmentDraftCoordinator)? = null,
    test: suspend AssistantScreenImportBridgeFixture.Bridge.() -> Unit,
) {
    val fixture = AssistantScreenImportBridgeFixture()
    fixture.setup()
    try {
        runBlocking { fixture.withBridge(conversationId, wrapUploads, test) }
    } finally {
        fixture.teardown()
    }
}

internal fun verifyQuickSendWaitsForScreenPipe() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    send("presence") { putBoolean("visible", true) }
    withPausedScreenRead("slow-screen", png("slow-screen", Color.BLUE)) {
        send("send") {
            putString("text", "圈选图片随正文发送")
            putString("sendRequestId", "send-screen")
        }
        assertNull(state.sendReceipt)
        assertTrue(state.attachments.isEmpty())
    }
    await { state.sendReceipt?.requestId == "send-screen" }
    val clientId = requireNotNull(state.sendReceipt?.clientMessageId)
    val sent = frames.first { frame -> frame.state.timeline.any { it.clientMessageId == clientId } }
    val attachment = sent.state.timeline.single { it.clientMessageId == clientId }.attachments.single()
    assertTrue(attachment.draftId in sent.previewIds)
}

internal class AssistantScreenImportBridgeFixture : RemoteRuntimeRedesignTestSupport() {
    suspend fun withBridge(
        conversationId: String?,
        wrapUploads: ((AttachmentDraftCoordinator) -> AttachmentDraftCoordinator)?,
        test: suspend Bridge.() -> Unit,
    ) {
        openPrimary()
        wrapUploads?.let(::wrapAttachmentCoordinator)
        val intent = Intent(context, AssistantBridgeService::class.java)
        val instance = AssistantBridgeService().also { it.runtimeForTest = runtime }
        val service = ServiceController.of(instance, intent).create()
        try {
            val bridge = Bridge(Messenger(service.get().onBind(intent)), context.cacheDir, runtime::reattachAssistantSession,
                requireNotNull(runtime.controller.value), ::emitConversationRecord)
            bridge.send("connect")
            bridge.await { bridge.state.sessionReady }
            if (conversationId != null) {
                bridge.controller.openThread(conversationId)
                bridge.await { bridge.state.activeThread == conversationId }
            }
            test(bridge)
        } finally {
            service.destroy()
        }
    }

    /** 经真实协议订阅注入宿主消息，同一会话的工作台与助理应收到同一条消息。 */
    private suspend fun emitConversationRecord(record: JsonValue.JObject) {
        val channel = connection.channel(PRIMARY)
        val stream = channel.awaitStream("session/follow") {
            it.args.child("request")?.child("address").text("sessionId") == MAIN_SESSION
        }
        // 假宿主的历史页为空。共享流已打开并不代表工作台与助理都已订阅，过早注入的消息无法回放。
        val repository = requireNotNull(runtime.repository)
        check(runtime.surfaceRepository === repository)
        val events = ReflectionHelpers.getField<Any>(repository, "eventSubscribers")
        val subscribers = ReflectionHelpers.getField<List<*>>(events, "subscribers")
        withTimeout(5_000L) {
            while (subscribers.size < 2) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10L)
            }
        }
        channel.emitFrame(stream, record)
    }

    /** 通过工作区替换附件端口，保留真实桥接、工作台与原上传实现。 */
    private fun wrapAttachmentCoordinator(wrap: (AttachmentDraftCoordinator) -> AttachmentDraftCoordinator) {
        val workspace = ReflectionHelpers.getField<SwappableWorkspaceHandles>(runtime, "swappableWorkspace")
        val uploads = ReflectionHelpers.getField<AttachmentDraftCoordinator>(workspace.attachments, "delegate")
        workspace.attachments.attach(wrap(uploads))
    }

    class Bridge(
        private val commands: Messenger,
        private val cacheDir: File,
        private val controllerFor: (String) -> WorkbenchController?,
        private val primary: WorkbenchController? = null,
        private val emitRecord: (suspend (JsonValue.JObject) -> Unit)? = null,
    ) {
        val controller: WorkbenchController get() = requireNotNull(controllerFor(requireNotNull(state.sessionId)))
        val mainController: WorkbenchController get() = requireNotNull(primary)
        suspend fun emitReply(text: String, seq: Int, messageId: String = "reply-$seq", turn: Int? = null) =
            requireNotNull(emitRecord)(obj("type" to "event", "event" to obj(
                "seq" to seq, "type" to "assistant/message", "data" to obj(
                    "turn" to turn,
                    "message" to obj("id" to messageId, "content" to listOf(obj("type" to "text", "text" to text))),
                ),
            )))

        suspend fun emitQuestion(text: String) {
            val target = local(MAIN_SESSION)
            // 账号订阅和会话选择都可能早于首屏。等工作台与助理桥接分别确认空历史，再注入唯一的首问。
            await {
                val main = mainController.state.value
                val mainReady = main.activeThreadId == target && main.historyHydrated &&
                    main.timeline == Loadable.Empty && main.streamHealth == StreamHealth.LIVE
                mainReady && state.activeThread == target && state.reading?.emptyConversation == true && state.timeline.isEmpty()
            }
            requireNotNull(emitRecord)(obj("type" to "event", "event" to obj(
                "seq" to 1, "type" to "user/message", "data" to obj(
                    "id" to "question", "source" to obj("kind" to "user"),
                    "content" to listOf(obj("type" to "text", "text" to text)),
                ),
            )))
        }

        var state = AssistantStateDto(sessionReady = false)
            private set
        var previews: Map<String, ByteArray> = emptyMap()
            private set
        val frames = mutableListOf<Frame>()
        val results = mutableMapOf<String, AssistantScreenImportIpc.Result>()
        private var token: String? = null
        private val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            val body = message.data
            val frame = body.getString("state")?.let(::decodeState)
            if (frame != null) {
                val ids = (frame.attachments + frame.timeline.flatMap { it.attachments }).map { it.draftId }.toSet()
                previews = AssistantAttachmentPreviewFrame.read(body, ids)
                state = frame
                frames += Frame(frame, previews.keys.toSet())
                token = body.getString("token")
            } else {
                val result = AssistantScreenImportIpc.readResult(body, token, state.sessionId)
                result?.let { results[it.request.requestId] = it }
            }
            true
        })

        fun png(name: String, color: Int): File {
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            return try {
                cacheDir.resolve("screen-$name.png").apply {
                    outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun invalidPng(): File = cacheDir.resolve("not-a-screenshot").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        suspend fun importPng(requestId: String, file: File, expectedCount: Int): String {
            sendScreen(requestId, file)
            await { requestId in results && state.attachments.size == expectedCount }
            // 真实草稿列表给出 ID。回执必须指向这次新增的草稿，不能指向之前同名的图片。
            val expected = state.attachments.last().draftId
            assertEquals(expected, results.getValue(requestId).draftId)
            return expected
        }

        suspend fun await(predicate: () -> Boolean) = withTimeout(5_000L) {
            while (!predicate()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10L)
            }
        }

        suspend fun fillLastSlotWhileReadingScreen(): List<String> {
            val file = png("slot-race", Color.BLUE)
            repeat(MAX_COMPOSER_ATTACHMENTS - 1) { index ->
                importPng("existing-$index", file, expectedCount = index + 1)
            }
            await { state.attachmentSlotAvailable == true }

            val paused = PausedScreenRead(file)
            try {
                sendScreen("screen-waiting", paused, file.length().toInt())
                await { paused.readStarted }
                importPng("slot-winner", file, expectedCount = MAX_COMPOSER_ATTACHMENTS)
                assertEquals(false, state.attachmentSlotAvailable)
                return state.attachments.map { it.draftId }
            } finally {
                paused.allowRead()
            }
        }

        suspend fun withPausedScreenRead(requestId: String, file: File, whileReading: suspend () -> Unit) {
            val paused = PausedScreenRead(file)
            try {
                sendScreen(requestId, paused, file.length().toInt())
                await { paused.readStarted }
                whileReading()
            } finally {
                paused.allowRead()
            }
        }

        fun sendScreen(requestId: String, file: File, filename: String = FILENAME) = sendScreen(
            requestId, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.length().toInt(), filename,
        )

        private fun sendScreen(
            requestId: String, content: ParcelFileDescriptor, size: Int, filename: String = FILENAME,
        ) {
            val request = AssistantScreenImportIpc.Request(requestId, requireNotNull(state.sessionId))
            send(AssistantScreenImportIpc.COMMAND) {
                AssistantScreenImportIpc.writeRequest(this, request)
                putParcelable("content", content)
                putInt("size", size)
                putString("filename", filename)
            }
        }

        fun send(command: String, fill: Bundle.() -> Unit = {}) {
            commands.send(Message.obtain().apply {
                replyTo = reply
                data = Bundle().apply {
                    putInt("version", ASSISTANT_BRIDGE_VERSION)
                    putString("command", command)
                    putString("token", token)
                    fill()
                }
            })
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    data class Frame(val state: AssistantStateDto, val previewIds: Set<String>)

    /** 仅暂停截图管道读端，让另一次真实导入先占用最后一个槽位。 */
    private class PausedScreenRead(file: File) :
        ParcelFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
        private val reading = CountDownLatch(1)
        private val ready = CountDownLatch(1)
        val readStarted: Boolean get() = reading.count == 0L

        fun allowRead() = ready.countDown()

        override fun getFileDescriptor(): FileDescriptor {
            reading.countDown()
            check(ready.await(8, TimeUnit.SECONDS)) { "SCREEN_READ_NOT_RELEASED" }
            return super.getFileDescriptor()
        }
    }

    private companion object {
        const val FILENAME = "assist-screen.png"
    }
}
