package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantReadingCommand
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.encodeReadingProgressCommand
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals

/** 主界面记录前 100 字，助手从共享镜像读取位置，已取回的 500 字保持完整。 */
internal fun verifySharedAssistantReading() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val text = "字".repeat(500)
    val conversationId = local(MAIN_SESSION)
    emitReply(text)
    await { state.timeline.any { it.text == text } && mainController.containsReply(text) }
    val row = state.timeline.single { it.text == text }
    val mark = ReplyReadingMark(row.id, row.generationId, row.clientMessageId, 100, prefix(text, 100),
        historySequence = row.historySequence, orderSequence = row.orderSequence, revision = row.presentationRevision)
    val initial = ConversationReadingProgress(listOf(mark))
    mainController.recordReadingProgress(conversationId, initial, flush = true)
    send("presence") { putBoolean("visible", true) }
    await { state.reading?.progress == initial }
    assertEquals(text, state.timeline.single { it.id == row.id }.text)

    val target = AssistantReadingTarget(requireNotNull(state.sessionId), conversationId, requireNotNull(state.reading).navigationEpoch)
    val next = ConversationReadingProgress(listOf(mark.copy(offset = 150, prefixDigest = prefix(text, 150))))
    val command = AssistantReadingCommand(target, next, flush = true)
    sendReading(command, token = "old-bridge-token")
    assertEquals(initial, mainController.loadReadingProgress(conversationId))
    sendReading(command.copy(target = target.copy(navigationEpoch = target.navigationEpoch + 1)))
    assertEquals(initial, mainController.loadReadingProgress(conversationId))
    sendReading(command.copy(progress = ConversationReadingProgress(listOf(mark.copy(offset = 200)))))
    assertEquals(initial, mainController.loadReadingProgress(conversationId))

    sendReading(command)
    assertEquals(next, mainController.loadReadingProgress(conversationId))
    send("session.new")
    await { state.sessionId != target.sessionId }
    sendReading(command.copy(progress = ConversationReadingProgress(listOf(mark.copy(offset = 500, prefixDigest = prefix(text, 500))))))
    assertEquals(next, mainController.loadReadingProgress(conversationId))
}

private fun com.openandroidintelligence.conversation.state.WorkbenchController.containsReply(text: String) =
    (state.value.displayedTimeline as? Loadable.Ready)?.value.orEmpty().any { it.text == text }

private fun AssistantScreenImportBridgeFixture.Bridge.sendReading(command: AssistantReadingCommand, token: String? = null) =
    send(ASSISTANT_READING_PROGRESS_COMMAND) {
        putString(ASSISTANT_READING_PROGRESS_PAYLOAD_KEY, encodeReadingProgressCommand(command))
        token?.let { putString("token", it) }
    }

private fun prefix(text: String, offset: Int): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()))
