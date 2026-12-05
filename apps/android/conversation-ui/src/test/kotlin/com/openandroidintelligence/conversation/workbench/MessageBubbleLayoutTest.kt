package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.*
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageBubbleLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun shortMessagesWrapIndependentlyOfLongMessagesAndMetadata() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    MessageTimeline(listOf(entry("short", "好"), entry("long", "很长的内容 ".repeat(24))))
                }
            }
        }
        val short = compose.onNodeWithTag("message-bubble:short").getUnclippedBoundsInRoot()
        val long = compose.onNodeWithTag("message-bubble:long").getUnclippedBoundsInRoot()
        assertTrue(short.width < long.width / 2)
        assertTrue(long.width.value <= 360f * 0.86f + 1)
        assertEquals(long.right.value, short.right.value, 1f)
    }

    @Test
    @Config(sdk = [31, 35], qualifiers = "w1280dp-h960dp-mdpi")
    fun tabletMessagesRetainTheAbsoluteWidthLimit() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(1000.dp)) {
                    MessageTimeline(listOf(entry("wide", "长消息 ".repeat(180)), entry("short", "好")))
                }
            }
        }
        compose.onNodeWithTag("message-bubble:wide").assertWidthIsEqualTo(640.dp)
        assertTrue(compose.onNodeWithTag("message-bubble:short").getUnclippedBoundsInRoot().width < 100.dp)
    }

    @Test fun streamedAssistantBubbleFillsAvailableWidthConsistently() {
        val text = mutableStateOf("好")
        val streaming = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    TimelineRow(entry("agent", text.value, user = false).copy(isStreaming = streaming.value), { _, _ -> })
                }
            }
        }
        fun bounds() = compose.onNodeWithTag("message-bubble:agent").getUnclippedBoundsInRoot()
        val initial = bounds()
        assertEquals(360f, initial.width.value, 1f)
        compose.runOnIdle { text.value = "这是一段逐渐增长的回复" }
        val grown = bounds()
        assertEquals(360f, grown.width.value, 1f)
        assertEquals(initial.left.value, grown.left.value, 0.5f)
        assertEquals(initial.right.value, grown.right.value, 0.5f)
        compose.runOnIdle { streaming.value = false }
        // Removing the small streaming cursor must not resize the full-width bubble.
        assertEquals(grown.width.value, bounds().width.value, 1f)
    }

    @Test fun landscapePortraitAndExtremeImagesKeepTheirRatioWithinBothLimits() {
        val sizes = listOf(400 to 200, 200 to 400, 16 to 1600, 1600 to 16)
        val selected = mutableStateOf(0)
        val attachments = sizes.mapIndexed { index, (width, height) ->
            TimelineAttachment("image$index", "image$index.png", "image/png", previewBytes = png(width, height),
                localState = AttachmentLocalState.SAVED)
        }
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    TimelineRow(entry("image", "").copy(attachments = listOf(attachments[selected.value])), { _, _ -> })
                }
            }
        }
        sizes.forEachIndexed { index, (width, height) ->
            compose.runOnIdle { selected.value = index }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("attachment-image:image$index", useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty() }
            val bounds = compose.onNodeWithTag("attachment-image:image$index", useUnmergedTree=true).getUnclippedBoundsInRoot()
            val ratio = width.toFloat() / height
            val expectedWidth = minOf(360f * 0.86f, 320f * ratio)
            assertEquals(expectedWidth, bounds.width.value, 1f)
            assertEquals(expectedWidth / ratio, bounds.height.value, 1f)
            assertTrue(bounds.width.value <= 360f * 0.86f + 1)
            assertTrue(bounds.height.value <= 321)
            compose.onNodeWithTag("message-bubble:image").assertDoesNotExist()
        }
    }

    @Test
    @Config(sdk=[31,35], qualifiers="w411dp-h891dp-420dpi")
    fun extremeImagesHave48DpTransparentTouchTargetsWithoutStretchingTheirVisuals() {
        val sizes=listOf(16 to 1600,1600 to 16)
        val selected=mutableStateOf(0)
        val opened=mutableListOf<String>()
        val attachments=sizes.mapIndexed { index,(width,height) ->
            TimelineAttachment("thin$index","thin$index.png","image/png",previewBytes=png(width,height),localState=AttachmentLocalState.SAVED)
        }
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(300.dp).background(Color.Magenta)) {
                    TimelineRow(entry("image","").copy(attachments=listOf(attachments[selected.value])),{_,_->},
                        onOpenAttachmentPreview={ opened+=it })
                }
            }
        }
        sizes.forEachIndexed { index,(width,height) ->
            compose.runOnIdle { selected.value=index }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("attachment-image-target:thin$index").fetchSemanticsNodes().isNotEmpty() }
            val target=compose.onNodeWithTag("attachment-image-target:thin$index")
            val image=compose.onNodeWithTag("attachment-image:thin$index",useUnmergedTree=true).getUnclippedBoundsInRoot()
            val bounds=target.getUnclippedBoundsInRoot()
            assertTrue(bounds.width>=48.dp && bounds.height>=48.dp)
            val expectedWidth=minOf(300f*0.86f,320f*width/height)
            assertEquals(expectedWidth,image.width.value,1f)
            assertEquals(expectedWidth*height/width,image.height.value,1f)
            // A touch outside the aspect-fitted image must still open exactly this attachment.
            target.performTouchInput { click(if (width<height) Offset(1f,center.y) else Offset(center.x,1f)) }
            assertEquals("thin$index",opened.last())
        }
        assertEquals(listOf("thin0","thin1"),opened)
    }

    @Test fun fileDownloadIsBelowTheCardBesideItsStatusAndRetainsTheAttachmentIdentity() {
        var downloaded: String? = null
        val caption = mutableStateOf("")
        val filename = "很长的附件文件名称".repeat(8) + ".zip"
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(300.dp)) {
                    TimelineRow(entry("file", caption.value).copy(attachments = listOf(
                        TimelineAttachment("file1", filename, "application/zip", localState = AttachmentLocalState.SAVED),
                    )), { _, _ -> }, onDownloadAttachment = { downloaded = it })
                }
            }
        }
        compose.onNodeWithTag("message-bubble:file").assertDoesNotExist()
        listOf("", "附件说明").forEach { text ->
            compose.runOnIdle { caption.value = text }
            val name = compose.onNodeWithText(filename).getUnclippedBoundsInRoot()
            val download = compose.onNodeWithText("下载").getUnclippedBoundsInRoot()
            val status = compose.onNodeWithText("Agent 已接收").getUnclippedBoundsInRoot()
            assertTrue(download.top >= name.bottom)
            assertEquals(((download.top + download.bottom) / 2).value, ((status.top + status.bottom) / 2).value, 1f)
        }
        compose.onNodeWithText("附件说明").assertIsDisplayed()
        compose.onNodeWithText("下载").performClick()
        assertEquals("file1", downloaded)
    }

    @Test fun mixedImageTextAndMarkdownCodeStayVisibleWithinTheMessageLimit() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(300.dp)) {
                    TimelineRow(entry("mixed", "说明\n```kotlin\n" + "val text = 1; ".repeat(50) +
                        "\n```\n\n> | 项目 | 状态 |\n> | --- | --- |\n> | 文件 | 正常 |", user = false)
                        .copy(attachments = listOf(TimelineAttachment("img", "preview.png", "image/png", previewBytes = png(400, 200)))),
                        { _, _ -> })
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("attachment-image:img", useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("说明").assertIsDisplayed()
        compose.onNodeWithContentDescription("复制代码").assertIsDisplayed()
        compose.onNodeWithText("项目").assertIsDisplayed()
        compose.onNodeWithText("正常").assertIsDisplayed()
        val bubble = compose.onNodeWithTag("message-bubble:mixed").getUnclippedBoundsInRoot()
        assertEquals(300f, bubble.width.value, 1f)
    }

    @Test fun singleAssistantMessageWithExecutionStepsAlignsProcessCardAndFinalBubbleAsFullWidthSiblings() {
        val text = "<tool_call name=\"bash\">ls</tool_call><tool_result>ok</tool_result>\n最终回答内容"
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    TimelineRow(entry("single-exec", text, user = false), { _, _ -> })
                }
            }
        }
        val processBounds = compose.onNodeWithTag(processRevealKey("single-exec")).getUnclippedBoundsInRoot()
        val bubbleBounds = compose.onNodeWithTag("message-bubble:single-exec").getUnclippedBoundsInRoot()

        assertEquals(360f, processBounds.width.value, 1f)
        assertEquals(360f, bubbleBounds.width.value, 1f)
        assertEquals(processBounds.left.value, bubbleBounds.left.value, 0.5f)
        assertEquals(processBounds.right.value, bubbleBounds.right.value, 0.5f)
        assertTrue(
            "过程卡应位于最终气泡上方且不嵌套在气泡内：processBottom=${processBounds.bottom}, bubbleTop=${bubbleBounds.top}",
            processBounds.bottom <= bubbleBounds.top + 1.dp,
        )
    }

    @Test fun approvalCardAlignsToFullAvailableWidth() {
        val approvalEntry = entry("apr-row", "", user = false).copy(
            approval = ApprovalCardState.Waiting(
                ApprovalRequest(
                    approvalId = ApprovalId("apr-1"),
                    conversationId = null,
                    command = "echo hi",
                    reason = "测试全宽对齐",
                    severity = null,
                    options = listOf(
                        ApprovalOption(ApprovalChoice.ONCE, "允许一次", ApprovalOptionStyle.PRIMARY),
                        ApprovalOption(ApprovalChoice.DENY, "拒绝", ApprovalOptionStyle.DANGER),
                    ),
                    timeoutSeconds = 60L,
                    requestedAt = System.currentTimeMillis(),
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    TimelineRow(approvalEntry, { _, _ -> })
                }
            }
        }
        val cardBounds = compose.onNodeWithTag(ApprovalCardTags.ROOT).getUnclippedBoundsInRoot()
        assertEquals(360f, cardBounds.width.value, 1f)
    }

    private fun entry(id: String, text: String, user: Boolean = true) = TimelineEntry(
        id, if (user) "user" else "assistant", text, user, 1, false, null,
        messageStatus = if (user) AgentMessageStatus.DELIVERED else null,
    )

    private fun png(width: Int, height: Int): ByteArray = ByteArrayOutputStream().use { output ->
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        output.toByteArray()
    }
}
