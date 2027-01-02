package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantReadingCommand
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.AssistantTimelineEntryDto
import com.openandroidintelligence.conversation.assistant.encodeReadingProgressCommand
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class AssistantReadingBridgeTest {
    @Test fun 同一助理会话进度经真实桥接读写并受身份隔离() = verifySharedAssistantReading()

    @Test fun 助理只看到提问时工作台和助理可以恢复访问位置() = verifyQuestionOnlyAssistantReading()

    @Test fun 助理只看到提问的迟到回传在首答到达后仍生效并保留共享已读正文() =
        verifyDelayedAssistantVisit()

    @Test fun 同一回复追加时保留工作台已读前缀且正文更正后采用新的阅读位置() =
        verifyReadingPrefixAcrossRevisions()
}

/** 主界面记录前 100 字，助手从共享镜像读取位置，已取回的 500 字保持完整。 */
private fun verifySharedAssistantReading() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val text = "字".repeat(500)
    val conversationId = local(MAIN_SESSION)
    verifySharedOpening("请介绍实验结果", text)
    await { state.reading?.loading == false }
    val readyFrames = frames.size
    // 首次声明可见时会话已经取到正文和阅读位置；继续显示这一份投影。
    send("presence") { putBoolean("visible", true) }
    await { frames.size > readyFrames && state.reading?.loading == false }
    assertFalse(frames.drop(readyFrames).any { it.state.reading?.loading == true })
    send("presence") { putBoolean("visible", false) }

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

    send("presence") { putBoolean("visible", false) }
    val later = ConversationReadingProgress(listOf(mark.copy(offset = 180, prefixDigest = prefix(text, 180))))
    mainController.recordReadingProgress(conversationId, later, flush = true)
    val hiddenFrames = frames.size
    send("presence") { putBoolean("visible", true) }
    await { state.reading?.progress == later }
    frames.drop(hiddenFrames).forEach { frame ->
        assertFalse(frame.state.reading?.loading == true)
        assertEquals(listOf(row.id), frame.state.timeline.filter { it.text == text }.map { it.id })
    }
    sendReading(command)
    assertEquals(later, mainController.loadReadingProgress(conversationId))

    send("session.new")
    await { state.sessionId != target.sessionId }
    sendReading(command.copy(progress = ConversationReadingProgress(listOf(mark.copy(offset = 500, prefixDigest = prefix(text, 500))))))
    assertEquals(later, mainController.loadReadingProgress(conversationId))
}

/** 助理只看到用户提问时保存访问位置，两端随后都能恢复同一会话。 */
private fun verifyQuestionOnlyAssistantReading() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val conversationId = local(MAIN_SESSION)
    val question = "先解释这个结果"
    emitQuestion(question)
    await { state.timeline.any { it.sender == "user" && it.text == question } }
    send("presence") { putBoolean("visible", true) }
    await { state.reading?.loading == false }

    val reading = requireNotNull(state.reading)
    val target = AssistantReadingTarget(requireNotNull(state.sessionId), conversationId, reading.navigationEpoch)
    val visited = ConversationReadingProgress(emptyList())
    sendReading(AssistantReadingCommand(target, visited, flush = true))
    assertEquals(visited, mainController.loadReadingProgress(conversationId))

    send("presence") { putBoolean("visible", false) }
    val answer = "稍后收到的首个答复"
    emitReply(answer, seq = 2)
    await { state.timeline.any { it.text == answer } && mainController.containsMessage(answer) }
    send("presence") { putBoolean("visible", true) }
    await { state.reading?.progress == visited }
    assertEquals(listOf(question, answer), state.timeline.map { it.text })
}

/** 首答已被接收但尚未上屏，助理先前看到提问的记录仍在 IPC 队列中。 */
private fun verifyDelayedAssistantVisit() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val thread = local(MAIN_SESSION)
    val question = "请解释这个现象"
    val answer = "这是问题的首个回复"
    emitQuestion(question)
    send("presence") { putBoolean("visible", true) }
    await { state.timeline.any { it.text == question } && state.reading?.emptyConversation == true &&
        state.reading?.loading == false }
    val target = AssistantReadingTarget(requireNotNull(state.sessionId), thread, requireNotNull(state.reading).navigationEpoch)
    val visited = ConversationReadingProgress(emptyList())
    val delayed = AssistantReadingCommand(target, visited, flush = true)
    emitReply(answer, seq = 2)
    await { state.timeline.any { it.text == answer } && mainController.containsMessage(answer) }
    assertFalse(requireNotNull(state.reading).emptyConversation)

    sendReading(delayed)
    assertEquals(visited, mainController.loadReadingProgress(thread))

    val row = state.timeline.single { it.text == answer }
    val completed = ConversationReadingProgress(listOf(ReplyReadingMark(
        row.id, row.generationId, row.clientMessageId, answer.length, prefix(answer, answer.length),
        historySequence = row.historySequence, orderSequence = row.orderSequence, revision = row.presentationRevision,
    )))
    mainController.recordReadingProgress(thread, completed, flush = true)
    sendReading(delayed)
    assertEquals(completed, mainController.loadReadingProgress(thread))
    val previousRevision = state.revision
    send("presence") { putBoolean("visible", true) }
    await { state.revision > previousRevision }
    assertEquals(completed, state.reading?.progress)
    assertEquals(1, state.timeline.count { it.id == row.id })
}

/** 两个窗口交错提交实际显示的位置，同一条回复先追加再收到宿主更正。 */
private fun verifyReadingPrefixAcrossRevisions() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val thread = local(MAIN_SESSION)
    val question = "请写下观察结果"
    emitQuestion(question)
    await { state.timeline.any { it.text == question } && mainController.containsMessage(question) }
    send("presence") { putBoolean("visible", true) }
    await { state.reading?.loading == false }

    val target = AssistantReadingTarget(requireNotNull(state.sessionId), thread, requireNotNull(state.reading).navigationEpoch)
    val body = "观察记录".repeat(30)
    val original = receiveVersion(2, body)
    val displayed = original.readingMark(offset = 100)
    mainController.recordReadingProgress(thread, ConversationReadingProgress(listOf(displayed)), flush = true)

    val appended = receiveVersion(3, body + "后续测量结果")
    assertEquals(original.id, appended.id)
    assertTrue(appended.presentationRevision > original.presentationRevision)
    sendReading(AssistantReadingCommand(target, ConversationReadingProgress(listOf(appended.readingMark(20))), flush = true))
    val kept = requireNotNull(mainController.loadReadingProgress(thread)).marks.single()
    assertEquals(100, kept.offset)
    assertEquals(displayed.prefixDigest, kept.prefixDigest)

    val corrected = receiveVersion(4, "更正后的记录".repeat(20))
    assertEquals(original.id, corrected.id)
    assertTrue(corrected.presentationRevision > appended.presentationRevision)
    val correctMark = corrected.readingMark(offset = 20)
    sendReading(AssistantReadingCommand(target, ConversationReadingProgress(listOf(correctMark)), flush = true))
    assertEquals(correctMark, requireNotNull(mainController.loadReadingProgress(thread)).marks.single())
    val displayedRevision = state.revision
    send("presence") { putBoolean("visible", true) }
    await { state.revision > displayedRevision }
    assertEquals(correctMark, state.reading?.progress?.marks?.single())
    assertEquals(listOf(original.id), state.timeline.filter { it.sender == "assistant" }.map { it.id })
}

private suspend fun AssistantScreenImportBridgeFixture.Bridge.receiveVersion(sequence: Int, body: String): AssistantTimelineEntryDto {
    emitReply(body, seq = sequence, messageId = "revised-reply", turn = 1)
    await { state.timeline.any { it.text == body } && mainController.containsMessage(body) }
    return state.timeline.single { it.text == body }
}

private fun AssistantTimelineEntryDto.readingMark(offset: Int) = ReplyReadingMark(
    id, generationId, clientMessageId, offset, prefix(text, offset),
    historySequence = historySequence, orderSequence = orderSequence, revision = presentationRevision,
)

// 同一条实时提问只注入一次。两个窗口必须分别保留且只显示一条。
private suspend fun AssistantScreenImportBridgeFixture.Bridge.verifySharedOpening(question: String, text: String) {
    emitQuestion(question)
    await { state.timeline.any { it.text == question } && mainController.containsMessage(question) }
    emitReply(text, seq = 2)
    await { state.timeline.any { it.text == text } && mainController.containsMessage(text) }
    assertEquals(1, state.timeline.count { it.sender == "user" && it.text == question })
    val mainRows = (mainController.state.value.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
    assertEquals(1, mainRows.count { it.isUser && it.text == question })
}

private fun WorkbenchController.containsMessage(text: String) =
    (state.value.displayedTimeline as? Loadable.Ready)?.value.orEmpty().any { it.text == text }

private fun AssistantScreenImportBridgeFixture.Bridge.sendReading(command: AssistantReadingCommand, token: String? = null) =
    send(ASSISTANT_READING_PROGRESS_COMMAND) {
        putString(ASSISTANT_READING_PROGRESS_PAYLOAD_KEY, encodeReadingProgressCommand(command))
        token?.let { putString("token", it) }
    }

private fun prefix(text: String, offset: Int): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()))
