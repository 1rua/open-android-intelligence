package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessageTimelineStreamingTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun thinkingIndicatorExposesIndeterminateProgressEvenWhenSystemAnimationsAreOff() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(durationScale = 0f)) {
                    ThinkingIndicator()
                }
            }
        }
        compose.onNodeWithText("正在思考").assertIsDisplayed()
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        ).assertIsDisplayed()
    }

    @Test
    fun assistantStreamingMessageRendersStreamingStatusAndContent() {
        val entry = TimelineEntry(
            key = "msg_stream",
            sender = "assistant",
            text = "正在处理中...",
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
        )
        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }
        compose.onNodeWithText("正在输出…").assertIsDisplayed()
        compose.onNodeWithText("正在处理中...", substring = true).assertIsDisplayed()
    }

    @Test
    fun assistantStreamingBlankMessageRendersCursorWithoutCrashing() {
        val entry = TimelineEntry(
            key = "msg_stream_empty",
            sender = "assistant",
            text = "",
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
        )
        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }
        compose.onNodeWithText("正在输出…").assertIsDisplayed()
    }

    @Test
    fun assistantStreamingCodeBlockRendersCodeAndStreamingStatus() {
        val entry = TimelineEntry(
            key = "msg_stream_code",
            sender = "assistant",
            text = "Here is code:\n```kotlin\nval x = 42\n```",
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
        )
        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }
        compose.onNodeWithText("正在输出…").assertIsDisplayed()
        compose.onNodeWithText("kotlin").assertIsDisplayed()
        compose.onNodeWithText("val x = 42", substring = true).assertIsDisplayed()
    }

    @Test
    fun userMessageWithDeliveredStatusShowsAcceptedLabel() {
        val entry = TimelineEntry(
            key = "user_delivered",
            sender = "user",
            text = "帮我看下设备状态",
            isUser = true,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            messageStatus = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED,
        )
        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }
        compose.onNodeWithText("Agent 已接收").assertIsDisplayed()
    }
}

