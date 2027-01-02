package com.openandroidintelligence.conversation.workbench

import android.os.Bundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

/** 三个入口使用同一份带会话身份的问答动作。 */
typealias AgentQuestionActionHandler = (conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction) -> Unit

internal object AgentQuestionCardTags {
    const val ROOT = "agent_question_card"
    const val STATUS = "agent_question_status"
    const val PROGRESS = "agent_question_progress"
    const val SUBMIT = "agent_question_submit"
    const val CANCEL = "agent_question_cancel"
    fun customChoice(questionId: String) = "agent_question_custom_choice:$questionId"
    fun customInput(questionId: String) = "agent_question_custom_input:$questionId"
}

/** 敏感答案仅用掩码呈现，绝不回显明文或写入可恢复 Bundle。 */
internal const val SECRET_ANSWER_MASK = "••••"

/** 草稿跟随列表项身份，提交、确认或重试过程中保持可恢复。 */
private val questionDraftSaver = Saver<Map<String, AgentQuestionAnswer>, Bundle>(
    save = { drafts ->
        Bundle().apply {
            drafts.forEach { (id, answer) ->
                putBundle(id, Bundle().apply {
                    putStringArrayList("options", ArrayList(answer.selectedOptionIds))
                    putString("text", answer.customText)
                })
            }
        }
    },
    restore = { bundle ->
        bundle.keySet().mapNotNull { id ->
            bundle.getBundle(id)?.let { answer ->
                id to AgentQuestionAnswer(id, answer.getStringArrayList("options").orEmpty(), answer.getString("text"))
            }
        }.toMap()
    },
)

@Composable
internal fun AgentQuestionCardView(
    card: AgentQuestionCard,
    actionsAvailable: Boolean,
    onAction: ((AgentQuestionAction) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val current = questionControls(card, actionsAvailable, onAction != null)
    val secretIds = remember(card.form) {
        card.form.questions.filter { it.isSecret }.mapTo(hashSetOf()) { it.id }
    }
    var savedDrafts by rememberSaveable(card.conversationId, card.id.value, card.requestedAt, stateSaver = questionDraftSaver) {
        mutableStateOf(emptyMap<String, AgentQuestionAnswer>())
    }
    // 敏感题目草稿仅保存在纯内存中，禁止写入 Android 可恢复 Bundle。
    var secretDrafts by remember(card.conversationId, card.id.value, card.requestedAt) {
        mutableStateOf(emptyMap<String, AgentQuestionAnswer>())
    }
    val drafts = remember(savedDrafts, secretDrafts, secretIds) {
        savedDrafts.filterKeys { it !in secretIds } + secretDrafts
    }

    Surface(
        modifier = modifier.fillMaxWidth().testTag(AgentQuestionCardTags.ROOT),
        shape = RoundedCornerShape(AppRadius.Medium),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceMedium),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            QuestionHeader(card, current, actionsAvailable)
            if (current.showForm) {
                QuestionForm(card, drafts, current.editable) { answer ->
                    if (answer.questionId in secretIds) secretDrafts = secretDrafts + (answer.questionId to answer)
                    else savedDrafts = savedDrafts + (answer.questionId to answer)
                }
            }
            if (current.pending || current.queuedRetry) {
                QuestionActions(card, drafts, current, onAction)
            } else if (card.state == AgentQuestionState.ANSWERED) {
                AnswerSummary(card)
            }
        }
    }
}

private class QuestionControls(
    val pending: Boolean,
    val expired: Boolean,
    val queuedRetry: Boolean,
    val showForm: Boolean,
    val editable: Boolean,
    val cancellable: Boolean,
)

@Composable
private fun questionControls(card: AgentQuestionCard, available: Boolean, hasHandler: Boolean): QuestionControls {
    val pending = card.state == AgentQuestionState.PENDING
    val expired = questionDeadlineReached(card.deadlineAtMillis.takeIf { pending })
    val queuedRetry = card.state == AgentQuestionState.QUEUED && card.canEditAnswers
    val enabled = available && hasHandler && !expired
    return QuestionControls(
        pending, expired, queuedRetry,
        showForm = pending || queuedRetry || card.state == AgentQuestionState.SUBMITTING,
        editable = enabled && card.canEditAnswers && !card.replyUnsupported,
        cancellable = enabled && pending && card.canCancel,
    )
}

@Composable
private fun QuestionHeader(card: AgentQuestionCard, current: QuestionControls, actionsAvailable: Boolean) {
    val showForm = current.showForm
    val title = questionTitle(card, showForm)
    Text(
        text = title ?: stringResource(UiR.string.agent_question_title),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        maxLines = if (showForm) Int.MAX_VALUE else 2,
        overflow = if (showForm) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
    Text(
        text = stringResource(questionStatus(card, current.expired, actionsAvailable)),
        modifier = Modifier.testTag(AgentQuestionCardTags.STATUS).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color = if (current.pending && card.retryableError && (current.editable || current.cancellable)) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (card.state == AgentQuestionState.SUBMITTING) {
        LinearProgressIndicator(Modifier.fillMaxWidth().testTag(AgentQuestionCardTags.PROGRESS))
    }
}

@Composable
private fun QuestionActions(
    card: AgentQuestionCard,
    drafts: Map<String, AgentQuestionAnswer>,
    current: QuestionControls,
    onAction: ((AgentQuestionAction) -> Unit)?,
) {
    val answers = card.form.questions.map { item ->
        val answer = drafts[item.id] ?: AgentQuestionAnswer(item.id)
        answer.copy(customText = answer.customText?.takeUnless(String::isBlank))
    }
    if (card.canSubmit && !card.replyUnsupported) {
        Button(
            modifier = Modifier.fillMaxWidth().testTag(AgentQuestionCardTags.SUBMIT),
            enabled = current.editable && card.form.accepts(answers),
            onClick = { onAction?.invoke(AgentQuestionAction.Answer(answers)) },
        ) {
            Text(stringResource(if (current.queuedRetry) UiR.string.agent_question_resubmit else UiR.string.agent_question_submit))
        }
    }
    if (current.cancellable) {
        TextButton(
            modifier = Modifier.fillMaxWidth().testTag(AgentQuestionCardTags.CANCEL),
            onClick = { onAction?.invoke(AgentQuestionAction.Cancel) },
        ) { Text(stringResource(UiR.string.agent_question_cancel)) }
    }
}

private fun questionTitle(card: AgentQuestionCard, showForm: Boolean): String? {
    return card.form.title?.takeUnless(String::isBlank)
        ?: if (showForm) null else card.form.questions.firstOrNull()?.let { it.title?.takeUnless(String::isBlank) ?: it.prompt }
}

@Composable
private fun AnswerSummary(card: AgentQuestionCard) {
    val answers = remember(card.answers) { card.answers.associateBy { it.questionId } }
    val title = questionTitle(card, showForm = false)
    card.form.questions.forEachIndexed { index, question ->
        val answer = answers[question.id] ?: return@forEachIndexed
        // 外部恢复的历史卡也不能把敏感选项标题或自定义内容带入摘要。
        val text = if (question.isSecret) SECRET_ANSWER_MASK else {
            val options = question.options.filter { it.id in answer.selectedOptionIds }.map { it.title }
            (options + listOfNotNull(answer.customText?.takeUnless(String::isBlank))).joinToString(" · ")
        }
        if (text.isBlank()) return@forEachIndexed
        if (index != 0 || question.prompt != title) {
            Text(question.prompt, style = MaterialTheme.typography.bodyMedium)
        }
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun QuestionForm(
    card: AgentQuestionCard,
    drafts: Map<String, AgentQuestionAnswer>,
    editable: Boolean,
    onChange: (AgentQuestionAnswer) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
        card.form.questions.forEachIndexed { index, item ->
            key(item.id) {
                if (index > 0) HorizontalDivider()
                QuestionField(item, drafts[item.id] ?: AgentQuestionAnswer(item.id), editable, onChange)
            }
        }
    }
}

@Composable
private fun QuestionField(
    item: AgentQuestionItem,
    answer: AgentQuestionAnswer,
    editable: Boolean,
    onChange: (AgentQuestionAnswer) -> Unit,
) {
    val customChoice = item.allowsCustom && item.options.isNotEmpty() && !item.multiple
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        item.title?.takeUnless(String::isBlank)?.let { title ->
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.labelLarge)
        }
        Text(item.prompt, style = MaterialTheme.typography.bodyMedium)
        item.detail?.takeUnless(String::isBlank)?.let { detail ->
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (item.options.isNotEmpty()) {
            QuestionChoices(item, answer, editable, customChoice, onChange)
        }
        if (item.allowsCustom && (!customChoice || answer.customText != null)) {
            QuestionCustomInput(item, answer, editable, onChange)
        }
    }
}

@Composable
private fun QuestionCustomInput(
    item: AgentQuestionItem,
    answer: AgentQuestionAnswer,
    editable: Boolean,
    onChange: (AgentQuestionAnswer) -> Unit,
) {
    OutlinedTextField(
        value = answer.customText.orEmpty(),
        onValueChange = { text -> onChange(answer.copy(customText = text)) },
        enabled = editable,
        label = { Text(stringResource(UiR.string.agent_question_custom_answer)) },
        visualTransformation = if (item.isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (item.isSecret) {
            KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password)
        } else KeyboardOptions.Default,
        modifier = Modifier.fillMaxWidth().testTag(AgentQuestionCardTags.customInput(item.id)),
    )
}

@Composable
private fun QuestionChoices(
    item: AgentQuestionItem,
    answer: AgentQuestionAnswer,
    editable: Boolean,
    customChoice: Boolean,
    onChange: (AgentQuestionAnswer) -> Unit,
) {
    val count = item.options.size + if (customChoice) 1 else 0
    Column(
        if (item.multiple) Modifier else Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        item.options.forEachIndexed { index, option ->
            val selected = option.id in answer.selectedOptionIds
            QuestionChoice(option.title, option.description, item.multiple, selected, editable, index, count) {
                val ids = when {
                    !item.multiple -> listOf(option.id)
                    selected -> answer.selectedOptionIds - option.id
                    else -> answer.selectedOptionIds + option.id
                }
                onChange(answer.copy(selectedOptionIds = ids, customText = answer.customText.takeIf { item.multiple }))
            }
        }
        if (customChoice) {
            QuestionChoice(
                title = stringResource(UiR.string.agent_question_custom_choice),
                description = null,
                multiple = false,
                selected = answer.customText != null,
                enabled = editable, index = item.options.size, count = count,
                modifier = Modifier.testTag(AgentQuestionCardTags.customChoice(item.id)),
            ) { onChange(answer.copy(selectedOptionIds = emptyList(), customText = answer.customText.orEmpty())) }
        }
    }
}

@Composable
private fun QuestionChoice(
    title: String,
    description: String?,
    multiple: Boolean,
    selected: Boolean,
    enabled: Boolean,
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
) {
    val row = modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
    val shapes = ListItemDefaults.segmentedShapes(index, count)
    val detail = description?.takeUnless(String::isBlank)?.let {
        @Composable { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (multiple) {
        SegmentedListItem(
            checked = selected, onCheckedChange = { onSelect() }, shapes = shapes, enabled = enabled,
            modifier = row, supportingContent = detail,
            leadingContent = { Checkbox(checked = selected, onCheckedChange = null, enabled = enabled) },
        ) { Text(title, style = MaterialTheme.typography.bodyMedium) }
    } else {
        SegmentedListItem(
            selected = selected, onClick = onSelect, shapes = shapes, enabled = enabled,
            modifier = row, supportingContent = detail,
            leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        ) { Text(title, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun questionDeadlineReached(deadlineAtMillis: Long?): Boolean {
    if (deadlineAtMillis == null) return false
    var expired by remember(deadlineAtMillis) { mutableStateOf(System.currentTimeMillis() >= deadlineAtMillis) }
    LaunchedEffect(deadlineAtMillis) {
        while (!expired) {
            val remaining = deadlineAtMillis - System.currentTimeMillis()
            if (remaining <= 0) expired = true else delay(remaining)
        }
    }
    return expired
}

private fun questionStatus(card: AgentQuestionCard, expired: Boolean, actionsAvailable: Boolean): Int = when (card.state) {
    AgentQuestionState.PENDING -> pendingQuestionLabel(card, expired, actionsAvailable)
    AgentQuestionState.SUBMITTING -> UiR.string.agent_question_submitting
    AgentQuestionState.RECEIVED -> UiR.string.agent_question_received
    AgentQuestionState.CONFIRMING -> UiR.string.agent_question_confirming
    AgentQuestionState.QUEUED -> if (card.nextTurn) UiR.string.agent_question_queued_next_turn else UiR.string.agent_question_queued
    AgentQuestionState.ANSWERED -> UiR.string.agent_question_answered
    AgentQuestionState.CANCELLED -> UiR.string.agent_question_cancelled
    AgentQuestionState.CLOSED -> UiR.string.agent_question_closed
}

private fun pendingQuestionLabel(card: AgentQuestionCard, expired: Boolean, actionsAvailable: Boolean): Int = when {
    !card.id.value.startsWith(REPLY_QUESTION_PREFIX) -> pendingStatus(card, expired, actionsAvailable)
    !card.canSubmit -> UiR.string.agent_question_reply_readonly
    !actionsAvailable -> UiR.string.agent_question_offline
    else -> UiR.string.agent_question_reply_message
}

private fun pendingStatus(card: AgentQuestionCard, expired: Boolean, actionsAvailable: Boolean): Int = when {
    expired -> UiR.string.agent_question_deadline_reached
    card.replyUnsupported -> UiR.string.agent_question_reply_unsupported
    !actionsAvailable -> UiR.string.agent_question_offline
    card.retryableError && (card.canSubmit || card.canCancel) -> UiR.string.agent_question_retryable
    card.nextTurn && card.canSubmit -> UiR.string.agent_question_next_turn
    else -> UiR.string.agent_question_pending
}
