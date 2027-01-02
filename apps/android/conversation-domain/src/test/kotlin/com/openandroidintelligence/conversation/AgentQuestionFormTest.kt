package com.openandroidintelligence.conversation

import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentQuestionFormTest {
    private val options = listOf(AgentQuestionOption("甲", "红色"), AgentQuestionOption("乙", "绿色"))
    private val form = AgentQuestionForm(questions = listOf(
        AgentQuestionItem("一", "主色", options = options),
        AgentQuestionItem("二", "其他颜色", options = options, multiple = true),
        AgentQuestionItem("三", "备注"),
    ))
    private val valid = listOf(
        AgentQuestionAnswer("一", listOf("甲")),
        AgentQuestionAnswer("二", listOf("乙", "甲"), "黄色"),
        AgentQuestionAnswer("三", customText = "明亮"),
    )

    @Test fun `敏感题可以正常作答但调试文本不能携带自填内容或所选项`() {
        val ordinary = AgentQuestionItem("name", "Name?")
        val secret = AgentQuestionItem("key", "Key?", isSecret = true)
        val answers = listOf(AgentQuestionAnswer("key", customText = "private-value"),
            AgentQuestionAnswer("name", customText = "guest"))
        val fields = AgentQuestionForm(questions = listOf(ordinary, secret))
        assertFalse(ordinary.isSecret)
        assertTrue(fields.accepts(answers))
        assertTrue(fields.displayAnswers(answers) == listOf(answers.last()))
        val card = AgentQuestionCard(AgentQuestionId("id"), "thread", fields, 1L).answered(answers)
        assertTrue(card.answers == listOf(answers.last()))
        assertFalse("private-value" in card.toString())
        assertFalse("private-option" in AgentQuestionAnswer("key", listOf("private-option")).toString())
    }

    @Test fun `按题目校验选择和文本且避免遗失或串答`() {
        assertTrue(form.accepts(valid))
        assertTrue(form.accepts(valid.reversed()))
        assertFalse(form.accepts(valid.dropLast(1)))
        assertFalse(form.accepts(listOf(valid[0], valid[0], valid[2])))
        assertFalse(form.accepts(listOf(valid[0].copy(customText = "米色"), valid[1], valid[2])))
        assertFalse(form.accepts(listOf(valid[0], valid[1].copy(selectedOptionIds = listOf("乙", "乙")), valid[2])))
        assertFalse(form.accepts(listOf(valid[0], valid[1].copy(selectedOptionIds = listOf("未知选项")), valid[2])))
        assertFalse(form.accepts(listOf(valid[0], valid[1], valid[2].copy(customText = "  "))))
    }
}
