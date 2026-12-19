package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage

abstract class ContextSanitizerFixture {
    internal fun msg(
        id: String = "m1",
        sender: String = "assistant",
        text: String = "hello",
        isMeta: Boolean = false,
        visibility: String? = null,
        messageType: String? = null,
    ) = TimelineMessage(
        id = id,
        sender = sender,
        parts = if (text.isEmpty()) emptyList() else listOf(MessagePart.Text(text)),
        timestamp = 1_000L,
        isMeta = isMeta,
        visibility = visibility,
        messageType = messageType,
    )

    internal fun textOf(message: TimelineMessage): String =
        message.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
}
