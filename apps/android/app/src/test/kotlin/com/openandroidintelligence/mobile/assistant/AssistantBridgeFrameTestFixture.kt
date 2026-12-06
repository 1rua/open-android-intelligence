package com.openandroidintelligence.mobile.assistant

import android.os.Message
import android.os.TransactionTooLargeException
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import org.junit.Assert.assertEquals

internal fun sendStateWithFallback(
    token: String,
    state: AssistantStateDto,
    entries: List<TimelineEntry>,
    protectedReplyId: String?,
    workbenchState: WorkbenchUiState? = null,
    attachmentSlotAvailable: Boolean? = null,
): List<Message> {
    val frames = mutableListOf<Message>()
    sendAssistantStateFrame(
        token, state, entries, protectedReplyId,
        send = {
            frames += it
            if (frames.size == 1) throw TransactionTooLargeException()
        },
        workbenchState = workbenchState,
        attachmentSlotAvailable = attachmentSlotAvailable,
    ) { error("容量受限不能移除客户端") }

    assertEquals(2, frames.size)
    frames.forEach { frame ->
        assertEquals(setOf("version", "token", "state"), frame.data.keySet())
        assertEquals(ASSISTANT_BRIDGE_VERSION, frame.data.getInt("version"))
        assertEquals(token, frame.data.getString("token"))
    }
    return frames
}
