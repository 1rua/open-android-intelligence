package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.inTimelineOrder
import com.openandroidintelligence.conversation.model.mergeLocalSendAtoms
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpPiStartupInteropTest {
    private val question = OutgoingMessage(ClientMessageId("first"), "当前目录有哪些文件？")
    private val announcement = "pi v1.2.3\n---\n\n## Skills\n- demo/SKILL.md\n"

    @Test fun `先写入本地首问再收到启动清单时清单始终排在首问之前且同文回答保留`() = runTest {
        val rows = linkedMapOf<String, TimelineMessage>()
        withNewSession(onMessage = { rows[it.id] = it }) { host, repo, id, _ ->
            // 新建会话之前本机已显示首问，尚未取得受理号和轮次号。
            val prompt = pendingQuestion(id)
            host.announce(announcement, hostTurnActive = false)
            runCurrent()
            val opening = rows.values.single()
            val pending = mergeLocalSendAtoms(rows.values.toList(), listOf(prompt))
            assertEquals(listOf("assistant", "user"), pending.map { it.sender })
            assertTrue(opening.timestamp > prompt.timestamp && opening.historySequence == null)

            host.answer(announcement)
            val receipt = repo.submitMessage(id, question)
            runCurrent()
            val accepted = prompt.accepted(receipt.messageId).copy(generationId = receipt.generationId)
            val ordered = mergeLocalSendAtoms(rows.values.toList(), listOf(accepted))
            assertEquals(listOf("assistant", "user", "assistant"), ordered.map { it.sender })
            assertEquals(opening.id, ordered.first().id)
            assertTrue(ordered.last().id != opening.id && ordered.last().parts == opening.parts)
            assertEquals(ordered.map { it.id }, ordered.inTimelineOrder().map { it.id })
        }
    }

    private fun pendingQuestion(id: String) = LocalSendAtom(
        ConversationId(id), question.clientMessageId, listOf(MessagePart.Text(question.text)),
        timestamp = 100L, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
    )

    @Test fun `Pi 启动清单不占用生成轮次且实际首问只派发一次`() = runTest {
        withNewSession { host, repo, id, replies ->
            host.announce(announcement, hostTurnActive = false)
            runCurrent()
            val stateBeforePrompt = repo.generationState.value
            val repliesBeforePrompt = replies.values.toList()

            host.answer("当前目录只有一个文件。")
            repo.submitMessage(id, question)
            runCurrent()

            assertEquals(listOf(question.text), host.prompts)
            assertEquals(GenerationState.IDLE, stateBeforePrompt)
            // 同文也可能来自其他客户端。显示为独立的静态消息，不能把它当成正在生成的回答。
            assertEquals(listOf(announcement.trimEnd()), repliesBeforePrompt)
            assertTrue(repo.pendingDeliveries(id).isEmpty())
            assertEquals(GenerationState.COMPLETED, repo.generationState.value)
            assertEquals(listOf(announcement.trimEnd(), "当前目录只有一个文件。"), replies.values.toList())
        }
    }

    @Test fun `重开已保存预建回执的草稿时开场清单不能阻塞首发`() = runTest {
        val host = PiHost()
        val carrier = AcpSessionCarrier(host, "pi")
        val id = RemoteLocalIds.encode("history")
        val storage = object : RemoteDraftSettings.Storage {
            private var saved = mapOf("creation:first" to RemoteDraftSettings.Selection(
                null, null, preparedSession = RemoteSessionRow("history", "", 0, 0),
            ))
            override suspend fun load() = saved
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) { saved = records }
        }
        val repo = RemoteConversationRepository(
            carrier, carrier.workspaces().single(), backgroundScope, { id }, draftSettings = RemoteDraftSettings(storage),
        )
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            assertEquals(id, repo.createIsolatedConversation(scope, "first").id.value)
            repo.readRecentHistory(id)
            runCurrent()
            host.announce(announcement, hostTurnActive = false)
            runCurrent()
            assertEquals(GenerationState.IDLE, repo.generationState.value)
            host.answer("已收到")
            repo.submitMessage(id, question)
            runCurrent()
            assertEquals(listOf(question.text), host.prompts)
        } finally {
            repo.close()
        }
    }

    @Test fun `旧 Host 缺少轮次活动标记时首发前同文消息仍按真实回复处理`() = runTest {
        withNewSession { host, repo, _, replies ->
            host.announce(announcement, hostTurnActive = null)
            runCurrent()

            assertEquals(GenerationState.RUNNING, repo.generationState.value)
            // 助手正文沿用现有的首尾空白清理规则。
            assertEquals(listOf(announcement.trimEnd()), replies.values.toList())
        }
    }

    @Test fun `Pi 首问派发后助手逐字返回启动公告仍保留原文`() = runTest {
        withNewSession { host, repo, id, replies ->
            host.answer(announcement)
            repo.submitMessage(id, question)
            runCurrent()

            assertEquals(listOf(question.text), host.prompts)
            assertEquals(GenerationState.COMPLETED, repo.generationState.value)
            assertEquals(listOf(announcement.trimEnd()), replies.values.toList())
        }
    }

    @Test fun `活动轮次和普通开场即使提到启动目录也必须展示`() = runTest {
        for ((text, active) in listOf(announcement to true, (announcement + "这些技能可用。\n") to false)) {
            withNewSession { host, repo, _, replies ->
                host.announce(text, hostTurnActive = active)
                runCurrent()
                assertEquals(GenerationState.RUNNING, repo.generationState.value)
                assertEquals(listOf(text.trimEnd()), replies.values.toList())
            }
        }
    }

    @Test fun `离线缓冲重放的第一条同文回答仍有自己的身份`() = runTest {
        withNewSession { host, _, _, replies ->
            host.announce(announcement, hostTurnActive = false, replayed = true)
            runCurrent()
            assertEquals(listOf(announcement.trimEnd()), replies.values.toList())
        }
    }

    @Test fun `新会话只识别一次完整公告且不会吞掉相同内容的后续开场`() = runTest {
        val startup = announcement + "\n## Extensions\n- npm:example\n  - index.ts\n"
        val rows = linkedMapOf<String, TimelineMessage>()
        withNewSession(onMessage = { rows[it.id] = it }) { host, repo, id, replies ->
            val prompt = pendingQuestion(id)
            host.announce(startup, hostTurnActive = false)
            runCurrent()
            assertEquals(GenerationState.IDLE, repo.generationState.value)
            host.announce(startup, hostTurnActive = false)
            runCurrent()
            assertEquals(GenerationState.RUNNING, repo.generationState.value)
            assertEquals(listOf(startup.trimEnd(), startup.trimEnd()), replies.values.toList())
            // 第二条是独立外部回复，内容完全相同也不能跟着公告前移。
            val ordered = mergeLocalSendAtoms(rows.values.toList(), listOf(prompt))
            assertEquals(listOf("assistant", "user", "assistant"), ordered.map { it.sender })
            assertEquals(replies.keys.toList(), ordered.filter { it.sender == "assistant" }.map { it.id })
        }
    }

    private suspend fun TestScope.withNewSession(
        onMessage: (TimelineMessage) -> Unit = {},
        test: suspend (PiHost, RemoteConversationRepository, String, Map<String, String>) -> Unit,
    ) {
        val host = PiHost()
        val carrier = AcpSessionCarrier(host, "pi")
        val replies = linkedMapOf<String, String>()
        val repo = RemoteConversationRepository(
            carrier, carrier.workspaces().single(), backgroundScope, { RemoteLocalIds.encode("new") },
            onEvent = { _, event ->
                if (event is VerifiedConversationEvent.TimelineUpsert) {
                    val row = event.message
                    onMessage(row)
                    if (row.sender == "assistant") {
                        replies[row.id] = row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
                    }
                }
            },
        )
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            val id = repo.createConversation(scope, "new-local").id.value
            repo.readRecentHistory(id)
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            test(host, repo, id, replies)
        } finally {
            repo.close()
        }
    }

    /** 复用严格的请求校验和终态回包，只补 Pi 创建响应及已打开流上的原始事件。 */
    private class PiHost(private val host: AcpPromptInteropTest.Host = AcpPromptInteropTest.Host("pi")) :
        RemoteRpcChannel by host {
        private var subscription: JsonValue.JObject? = null
        val prompts get() = host.prompts.map { it.requiredArray("prompt").single().requiredText("text") }

        override suspend fun invoke(
            method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long,
        ): JsonValue {
            val result = host.invoke(method, params, requestId, timeoutMs)
            if (method == "agent.acp.stream.open") subscription = params
            if (method != "agent.acp.call" || params.text("method") != "session/new") return result
            return obj("sessionId" to result.requiredText("sessionId"), "modes" to obj(
                "currentModeId" to "off", "availableModes" to listOf(obj("id" to "off", "name" to "Off")),
            ))
        }

        suspend fun announce(text: String, hostTurnActive: Boolean?, replayed: Boolean = false) {
            val opened = checkNotNull(subscription)
            val frame = obj("method" to "session/update", "params" to obj(
                "sessionId" to opened.requiredText("sessionId"), "update" to chunk(text),
            ))
            // 旧版完全省略活动标记，不能把缺失写成 false。
            val streamId = if (replayed) "session:" + opened.requiredText("sessionId") else opened.requiredText("streamId")
            val data = if (hostTurnActive == null) obj("streamId" to streamId, "frame" to frame)
            else if (replayed) obj("streamId" to streamId, "frame" to frame, "hostTurnActive" to hostTurnActive, "replayed" to true)
            else obj("streamId" to streamId, "frame" to frame, "hostTurnActive" to hostTurnActive)
            host.events.emit(RemoteRpcEvent("agent.acp.frame", data))
        }

        fun answer(text: String) {
            host.promptEchoes = listOf(chunk(text))
        }

        private fun chunk(text: String) = obj(
            "sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to text),
        )
    }
}
