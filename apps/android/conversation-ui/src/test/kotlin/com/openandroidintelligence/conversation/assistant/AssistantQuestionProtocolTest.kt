package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantQuestionProtocolTest {
    // 旧帧的同号题不能共享可保存的输入，异常问卷也不应影响同帧其他卡片。
    @Test fun `同一题号同时声明敏感和普通时只跳过冲突卡片`() {
        val invalid = card.copy(id = AgentQuestionId("duplicate"))
        val frame = JSONObject(encodeState(AssistantStateDto(activeThread = "thread", agentQuestions = listOf(invalid, card))))
        val questions = frame.getJSONArray("agentQuestions").getJSONObject(0).getJSONObject("form").getJSONArray("questions")
        val original = questions.getJSONObject(0)
        questions.put(JSONObject(original.toString()))
        original.put("isSecret", true)
        assertEquals(listOf(card), requireNotNull(decodeState(frame.toString())).agentQuestions)
    }

    // 旧帧恢复和再次转发都要遵守当前问卷的可见范围。
    @Test fun `旧同步帧携带敏感选择时只恢复同一问卷中已确认的普通答案`() {
        val key = AgentQuestionItem("key", "验证方式", options = listOf(
            AgentQuestionOption("one", "第一项"), AgentQuestionOption("two", "第二项"),
        ), isSecret = true)
        val mixed = card.copy(form = card.form.copy(questions = card.form.questions + key))
        val frame = JSONObject(encodeState(AssistantStateDto(activeThread = "thread", agentQuestions = listOf(mixed))))
        val row = frame.getJSONArray("agentQuestions").getJSONObject(0)
        // 旧版将敏感选项原样写入，且旧帧可能带有已从问卷撤下的题目。
        row.put("state", "ANSWERED").put("answers", org.json.JSONArray("""[
            {"questionId":"multi","selectedOptionIds":["zh","en"],"customText":"补充\n第二行"},
            {"questionId":"key","selectedOptionIds":["two"]},
            {"questionId":"removed","selectedOptionIds":[],"customText":"旧答案"}
        ]"""))
        val restored = requireNotNull(decodeState(frame.toString())).agentQuestions.single()
        assertEquals(AgentQuestionState.ANSWERED, restored.state)
        assertEquals(answer.answers, restored.answers)
        val forwarded = encodeState(AssistantStateDto(activeThread = "thread", agentQuestions = listOf(restored)))
        val answers = JSONObject(forwarded).getJSONArray("agentQuestions").getJSONObject(0).getJSONArray("answers")
        assertEquals(1, answers.length())
        assertEquals("multi", answers.getJSONObject(0).getString("questionId"))
        row.put("state", "RECEIVED")
        assertTrue(requireNotNull(decodeState(frame.toString())).agentQuestions.single().answers.isEmpty())
    }

    @Test fun `状态帧保留完整问卷和回答且丢弃其他会话投影`() {
        val pending = card.copy(retryableError = true, canCancel = true, deadlineAtMillis = 1234L)
        val answered = card.copy(id = AgentQuestionId("answered"), nextTurn = true, nativeCallId = "call",
            anchorMessageId = "record").answered(answer.answers)
        val restored = decodeState(encodeState(AssistantStateDto(
            activeThread = "thread", questionNavigationEpoch = 9L,
            agentQuestions = listOf(pending, answered, card.copy(conversationId = "other")),
            agentQuestionsTruncated = true,
        )))!!
        assertEquals(9L, restored.questionNavigationEpoch)
        assertEquals(listOf(pending, answered), restored.agentQuestions)
        assertTrue(restored.agentQuestionsTruncated)
        assertTrue(restored.timeline.isEmpty())
        val legacy = decodeState("""{"version":2,"activeThread":"thread"}""")!!
        assertNull(legacy.questionNavigationEpoch)
        assertTrue(legacy.agentQuestions.isEmpty())
    }

    @Test fun `无法识别的状态只能查看且不会开启作答或取消`() {
        val encoded = JSONObject(encodeState(AssistantStateDto(
            activeThread = "thread", agentQuestions = listOf(card.copy(canCancel = true)),
        )))
        encoded.getJSONArray("agentQuestions").getJSONObject(0).put("state", "HOST_FUTURE_STATE")
        val decoded = decodeState(encoded.toString())!!.agentQuestions.single()
        assertEquals(AgentQuestionState.CONFIRMING, decoded.state)
        assertFalse(decoded.canSubmit)
        assertFalse(decoded.canCancel)
    }

    @Test fun `回答和取消命令保留来源身份且拒绝无效内容`() {
        val request = AssistantQuestionCommand("session", "thread", 9L, card.id, answer)
        val payload = encodeQuestionCommand(request)!!
        assertEquals(request, decodeQuestionCommand(payload))
        val cancel = request.copy(action = AgentQuestionAction.Cancel)
        assertEquals(cancel, decodeQuestionCommand(encodeQuestionCommand(cancel)!!))
        assertNull(decodeQuestionCommand(JSONObject(payload).put("action", "other").toString()))
        assertNull(decodeQuestionCommand(JSONObject(payload).put("action", "cancel").toString()))
        assertNull(decodeQuestionCommand(JSONObject(payload).put("navigationEpoch", "9").toString()))
        assertNull(decodeQuestionCommand(JSONObject(payload).put("sessionId", "").toString()))
        val oversized = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("multi",
            customText = "字".repeat(AssistantWireBudget.MAX_PAYLOAD_BYTES))))
        assertNull(encodeQuestionCommand(request.copy(action = oversized)))
    }

    @Test fun `线上预算优先保留待答问卷且不拆题或选项`() {
        val settled = card.copy(id = AgentQuestionId("settled")).answered(answer.answers)
        val single = budgetAssistantQuestions(listOf(card), AssistantWireBudget.MAX_PAYLOAD_BYTES)
        val projection = budgetAssistantQuestions(listOf(card, settled), single.encodedSize)
        assertEquals(listOf(card), projection.cards)
        assertTrue(projection.truncated)
        assertEquals(single.encodedSize, projection.encodedSize)
        val insufficient = budgetAssistantQuestions(listOf(card), single.encodedSize - 1)
        assertTrue(insufficient.cards.isEmpty())
        assertTrue(insufficient.truncated)
    }

    @Test fun `敏感问答保留isSecret标记且已答同步帧不回传明文`() {
        val secretCard = card.copy(
            id = AgentQuestionId("secret-q"),
            form = AgentQuestionForm("密钥", listOf(AgentQuestionItem("key", "API Key", allowsCustom = true, isSecret = true))),
        ).answered(listOf(AgentQuestionAnswer("key", customText = "sk-top-secret")))
        val encoded = encodeState(AssistantStateDto(activeThread = "thread", agentQuestions = listOf(secretCard, card)))
        assertFalse("已答同步帧绝不得出现敏感明文", encoded.contains("sk-top-secret"))
        val decoded = decodeState(encoded)!!.agentQuestions
        val decodedSecret = decoded.first { it.id.value == "secret-q" }
        assertTrue(decodedSecret.form.questions.single().isSecret)
        assertEquals(AgentQuestionState.ANSWERED, decodedSecret.state)
        assertTrue(decodedSecret.answers.isEmpty())
        assertFalse(decoded.first { it.id.value == "question" }.form.questions.single().isSecret)

        // 旧消息缺少 isSecret 字段时反序列化默认 false。
        val legacyJson = JSONObject(encoded).apply {
            getJSONArray("agentQuestions").getJSONObject(0).getJSONObject("form").getJSONArray("questions").getJSONObject(0).remove("isSecret")
        }
        assertFalse(decodeState(legacyJson.toString())!!.agentQuestions.first().form.questions.single().isSecret)
    }

    private val card = AgentQuestionCard(
        AgentQuestionId("question"), "thread", AgentQuestionForm("配置\n详情", listOf(AgentQuestionItem(
            "multi", "请选择语言", "语言", "选项包含附加说明", listOf(
                AgentQuestionOption("zh", "中文", "说明：\"保留引号\""), AgentQuestionOption("en", "English"),
            ), multiple = true, allowsCustom = true,
        ))), requestedAt = 42L, canSubmit = true,
    )
    private val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("multi", listOf("zh", "en"), "补充\n第二行")))
}
