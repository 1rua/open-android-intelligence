package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantScreenImportPreviewTest {
    @get:Rule val compose = createComposeRule()

    private val screenWindow = AssistantScreenPreviewTestWindow(compose)

    @Test fun restoredDraftInAReopenedWindowCannotClaimTheNewScreenshotBeforeItsReceipt() = screenWindow.withWindow { bridge, previews ->
        val restored = screenWindow.screenshot("draft-old")
        val imported = screenWindow.screenshot("draft-new")
        val newImage = screenWindow.submitScreen(bridge, Color.BLUE)

        bridge.publish(restored)
        screenWindow.attachment(restored).assertExists()
        assertNull("重开窗口后回填的旧草稿没有本次截图", previews.thumbnail(restored.localKey))

        bridge.publish(restored, imported)
        screenWindow.attachment(imported).assertExists()
        assertNull("只收到状态时，仍不知道这张截图属于哪条草稿", previews.thumbnail(imported.localKey))

        bridge.confirm(request = 0, draftId = imported.draftId)
        compose.waitForIdle()
        assertArrayEquals(newImage, previews.thumbnail(imported.localKey))
        assertNull(previews.thumbnail(restored.localKey))
    }

    @Test fun receiptBeforeAttachmentStateKeepsThePreviewAtTheAuthoritativeDraftId() = screenWindow.withWindow { bridge, previews ->
        val restored = screenWindow.screenshot("draft-old")
        val imported = screenWindow.screenshot("draft-new")
        val newImage = screenWindow.submitScreen(bridge, Color.BLUE)

        bridge.confirm(request = 0, draftId = imported.draftId)
        compose.waitForIdle()
        screenWindow.attachment(imported).assertDoesNotExist()
        bridge.publish(restored)
        screenWindow.attachment(restored).assertExists()
        assertNull(previews.thumbnail(restored.localKey))

        bridge.publish(restored, imported)
        screenWindow.attachment(imported).assertExists()
        assertArrayEquals(newImage, previews.thumbnail(imported.localKey))
    }

    @Test fun secondReceiptArrivingFirstKeepsTwoSameNameScreenshotsSeparate() = screenWindow.withWindow { bridge, previews ->
        val first = screenWindow.screenshot("draft-first")
        val second = screenWindow.screenshot("draft-second")
        val red = screenWindow.submitScreen(bridge, Color.RED)
        val blue = screenWindow.submitScreen(bridge, Color.BLUE)

        bridge.confirm(request = 1, draftId = second.draftId)
        bridge.publish(second, first)
        screenWindow.attachment(second).assertExists()
        assertArrayEquals(blue, previews.thumbnail(second.localKey))
        assertNull(previews.thumbnail(first.localKey))

        bridge.confirm(request = 0, draftId = first.draftId)
        compose.waitForIdle()
        assertArrayEquals(red, previews.thumbnail(first.localKey))
        assertArrayEquals(blue, previews.thumbnail(second.localKey))
    }

    @Test fun fastSendKeepsTheScreenshotThroughAnAuthoritativeAttachmentIdChange() =
        screenWindow.withWindow(expanded = true) { bridge, _ ->
            val draft = screenWindow.screenshot("draft-local")
            val preview = screenWindow.submitScreen(bridge, Color.BLUE)
            // 发送后第一帧可以直接是时间线，输入栏从未公布这个草稿。
            bridge.publishImage("local-message", draft, pending = true)
            bridge.confirm(request = 0, draftId = draft.draftId)
            assertTimelineImage(draft.draftId)

            val accepted = screenWindow.screenshot("remote-attachment")
            bridge.publishImage("accepted-message", accepted, pending = false, preview = preview)
            assertTimelineImage(accepted.draftId)
        }

    @Test fun hidingTheSessionClearsReceivedThumbnailsAndIgnoresLateFrames() =
        screenWindow.withWindow(expanded = true) { bridge, previews ->
            val image = screenWindow.screenshot("gallery-image")
            val thumbnail = screenWindow.png(Color.GREEN)
            bridge.publishImage("accepted-message", image, pending = false, preview = thumbnail)
            assertTimelineImage(image.draftId)
            val received = requireNotNull(previews.thumbnail(image.draftId))

            compose.runOnIdle { bridge.client.setPresence(false) }
            assertArrayEquals(ByteArray(received.size), received)
            bridge.publishImage("accepted-message", image, pending = false, preview = thumbnail)
            assertNull(previews.thumbnail(image.draftId))

            compose.runOnIdle { bridge.client.setPresence(true) }
            bridge.publishImage("accepted-message", image, pending = false, preview = thumbnail)
            assertArrayEquals(thumbnail, previews.thumbnail(image.draftId))
            bridge.sessionId = "new-session"
            bridge.publishImage("another-message", image, pending = false)
            assertNull(previews.thumbnail(image.draftId))
        }

    private fun assertTimelineImage(id: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("attachment-image:$id", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("attachment-image:$id", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun rejectedImportAndLateResultAfterSessionChangeCannotClaimAnotherPreview() = screenWindow.withWindow { bridge, previews ->
        val removed = screenWindow.screenshot("draft-rejected")
        val next = screenWindow.screenshot("draft-new-session")
        screenWindow.submitScreen(bridge, Color.RED)
        bridge.confirm(request = 0, draftId = null)
        compose.waitForIdle()
        assertNull(previews.thumbnail(removed.localKey))
        assertEquals(0, previews.bytes)

        screenWindow.submitScreen(bridge, Color.BLUE)
        bridge.sessionId = "another-session"
        bridge.publish(next)
        screenWindow.attachment(next).assertExists()
        bridge.confirm(request = 1, draftId = next.draftId)
        compose.waitForIdle()
        assertNull(previews.thumbnail(next.localKey))
    }
}

/** 通过真实助手客户端收发 Messenger，测试端只控制主进程消息的顺序。 */
internal class AssistantScreenPreviewTestWindow(private val compose: ComposeContentTestRule) {
    fun withWindow(expanded: Boolean = false, test: (ScreenBridge, AssistantLocalPreviews) -> Unit) {
        val previews = AssistantLocalPreviews()
        val bridge = ScreenBridge(previews)
        val controller = AssistantSessionUiController(
            if (expanded) AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION)
            else AssistantUiState.Visible(),
        )
        try {
            compose.setContent { AssistantSessionContent(bridge.client, controller, previews, resetOnEntry = false) }
            compose.runOnIdle { bridge.connect() }
            // Messenger 消息在 Robolectric 的主线程队列中，需要显式推进。
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(bridge.sessionId, bridge.client.state.value.sessionId)
            test(bridge, previews)
        } finally {
            compose.runOnIdle { bridge.client.dispose() }
            previews.close()
        }
    }

    fun submitScreen(bridge: ScreenBridge, color: Int): ByteArray {
        val expectedCount = bridge.requests.size + 1
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = encodePng(bitmap)
        compose.runOnIdle {
            // 两次圈选可以从同一块舞台复用本地预览键，主进程的草稿 ID 则各自独立。
            bridge.previews.put(SELECTION_KEY, bytes)
            bridge.client.attachScreen(bitmap, previewKey = SELECTION_KEY)
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            bridge.requests.size == expectedCount
        }
        return bytes
    }

    fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try { encodePng(bitmap) } finally { bitmap.recycle() }
    }

    private fun encodePng(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { output ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        output.toByteArray()
    }

    fun attachment(draft: AssistantAttachmentDto) =
        compose.onNodeWithTag(AssistantCompactBarTags.attachment(draft.draftId))

    fun screenshot(id: String) = AssistantAttachmentDto(id, "assist-screen.png", "image/png", true, id)

    class ScreenBridge(val previews: AssistantLocalPreviews) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val client = AssistantBridgeClient(this, screenPreviews = previews)
        val requests = mutableListOf<AssistantScreenImportIpc.Request>()
        var sessionId = "reopened-session"
        private lateinit var connection: ServiceConnection
        private lateinit var reply: Messenger
        private var revision = 0L
        private val service = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.data.getString("command")) {
                "connect" -> {
                    reply = message.replyTo
                    sendState(emptyList())
                }
                AssistantScreenImportIpc.COMMAND -> requests += requireNotNull(AssistantScreenImportIpc.readRequest(message.data))
            }
            true
        })

        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            this.connection = connection
            return true
        }

        override fun unbindService(connection: ServiceConnection) = Unit

        fun connect() {
            client.connect()
            connection.onServiceConnected(ComponentName(this, "TestScreenBridge"), service.binder)
        }

        fun publish(vararg attachments: AssistantAttachmentDto) {
            sendState(attachments.toList())
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun publishImage(key: String, image: AssistantAttachmentDto, pending: Boolean, preview: ByteArray? = null) {
            val entry = TimelineEntry(
                key = key, sender = "user", text = "请看图片", isUser = true, timestamp = 1L,
                pendingAcceptance = pending, batchGroupId = null, localPlaceholder = pending,
                clientMessageId = ClientMessageId("same-submission"),
                attachments = listOf(TimelineAttachment(image.draftId, image.filename, image.mediaType, preview)),
            )
            val state = AssistantStateDto(
                revision = ++revision, connected = true, sessionReady = true, sessionId = sessionId,
                activeThread = "thread",
            )
            reply.send(requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(entry), null)))
            shadowOf(Looper.getMainLooper()).idle()
        }

        private fun sendState(attachments: List<AssistantAttachmentDto>) {
            val state = AssistantStateDto(
                revision = ++revision, connected = true, sessionReady = true, sessionId = sessionId,
                activeThread = "thread", attachments = attachments,
            )
            reply.send(Message.obtain().apply {
                data = Bundle().apply {
                    putInt("version", ASSISTANT_BRIDGE_VERSION)
                    putString("token", TOKEN)
                    putString("state", encodeState(state))
                }
            })
        }

        fun confirm(request: Int, draftId: String?) {
            reply.send(AssistantScreenImportIpc.resultMessage(requests[request], TOKEN, draftId))
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private companion object {
        const val SELECTION_KEY = "assistant-screen-selection"
        const val TOKEN = "screen-test-token"
    }
}
