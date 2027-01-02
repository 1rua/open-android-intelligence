package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.ui.platform.testTag
import com.openandroidintelligence.conversation.ports.SkillAvailability
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 命令触发词类型：行首斜杠命令或行首/空白后的技能命令。 */
enum class CommandTriggerKind { SLASH, SKILL }

/** 输入草稿中处于活跃状态的命令触发词及其替换区间。 */
data class ActiveCommandToken(
    val kind: CommandTriggerKind,
    val prefix: String,
    val startIndex: Int,
    val endIndex: Int,
)

/** 规范化命令/技能前缀：保留已有 `/` 或 `$`，均缺失时补 `/`（兼容旧目录项）。 */
internal fun normalizeCommandPrefix(command: String): String =
    if (command.startsWith("/") || command.startsWith("$")) command else "/$command"

/**
 * 解析输入框中当前活跃的命令触发词：
 * 1. 优先识别末尾（最后一个空白之后，或整串）以 `$` 开头的技能命令，忽略词中 `$`；
 * 2. 无尾部 `$` 触发词时，若行首为 `/`，提取首个空白前的斜杠命令前缀。
 */
fun activeCommandToken(query: String): ActiveCommandToken? {
    if (query.isEmpty()) return null
    val tailStart = query.indexOfLast { it.isWhitespace() } + 1
    val tail = query.substring(tailStart)
    if (tail.startsWith("$")) {
        return ActiveCommandToken(CommandTriggerKind.SKILL, tail, tailStart, query.length)
    }
    if (query.startsWith("/")) {
        val prefixEnd = query.indexOfFirst { it.isWhitespace() }.takeIf { it >= 0 } ?: query.length
        return ActiveCommandToken(CommandTriggerKind.SLASH, query.substring(0, prefixEnd), 0, prefixEnd)
    }
    return null
}

/** 判断输入框当前是否存在活跃的 `/` 或 `$` 命令触发词。 */
fun hasActiveCommandQuery(query: String): Boolean = activeCommandToken(query) != null

/** 只提示当前 Agent 实际提供的命令。 */
fun resolveCommands(catalogState: Loadable<AgentCommandCatalog>): List<AgentCommand> =
    (catalogState as? Loadable.Ready)?.value?.commands.orEmpty()

/**
 * 根据活跃命令触发词执行忽略大小写的前缀匹配；`/` 仅匹配 `/` 项，`$` 仅匹配 `$` 项。
 */
fun filterCommands(
    commands: List<AgentCommand>,
    query: String,
): List<AgentCommand> {
    val token = activeCommandToken(query) ?: return emptyList()
    val sigil = if (token.kind == CommandTriggerKind.SKILL) "$" else "/"
    return commands.filter { command ->
        command.command.startsWith(sigil) && command.command.startsWith(token.prefix, ignoreCase = true)
    }
}

// 仅有技能时仍允许补读斜杠列表。已有斜杠命令时，拼写不匹配只提示原样发送。
private fun List<AgentCommand>.missingSlashCommands(query: String) =
    activeCommandToken(query)?.kind == CommandTriggerKind.SLASH && none { it.command.startsWith("/") }

/**
 * 斜杠命令补全悬浮窗。
 *
 * 视觉：`surfaceContainerHigh` 浮层 + 标准菜单圆角，最大高度
 * [Dimensions.CommandMenuHeight]；出现/消失是 M3 淡化 + 4dp 上浮（M11），
 * 过滤结果本身即时更新、不逐项做动画。
 */
@Composable
fun CommandAutocompletePopup(
    catalogState: Loadable<AgentCommandCatalog>,
    query: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = hasActiveCommandQuery(query),
    onDismissRequest: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
) {
    val commands = remember(catalogState) {
        resolveCommands(catalogState)
    }
    val missingSlash = catalogState is Loadable.Ready && commands.missingSlashCommands(query)
    val skills = (catalogState as? Loadable.Ready)?.value?.takeIf {
        activeCommandToken(query)?.kind == CommandTriggerKind.SKILL
    }
    val catalogStatus = commandStatus(catalogState, missingSlash, skills)
    val retryAvailable = canRetryCatalog(catalogState, missingSlash, skills)
    CommandAutocompletePopup(
        commands = commands,
        partialSkills = skills?.skillsTruncated == true,
        query = query,
        onSelect = onSelect,
        modifier = modifier,
        visible = visible,
        onDismissRequest = onDismissRequest,
        catalogStatus = catalogStatus,
        onRetry = onRetry,
        retryAvailable = retryAvailable,
    )
}

@Composable
fun CommandAutocompletePopup(
    commands: List<AgentCommand>,
    query: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = hasActiveCommandQuery(query),
    onDismissRequest: (() -> Unit)? = null,
    catalogStatus: String? = null,
    onRetry: (() -> Unit)? = null,
    retryAvailable: Boolean = false,
    partialSkills: Boolean = false,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    var dismissedLocally by remember { mutableStateOf(false) }
    var lastQuery by remember { mutableStateOf(query) }

    if (query != lastQuery) {
        if (shouldResetCommandDismissal(lastQuery, query)) dismissedLocally = false
        lastQuery = query
    }

    val isVisible = visible && !dismissedLocally && hasActiveCommandQuery(query)
    val risePx = with(LocalDensity.current) { CommandMenuRise.roundToPx() }

    AnimatedVisibility(
        visible = isVisible,
        enter = commandMenuEnterTransition(reduced, risePx),
        exit = commandMenuExitTransition(reduced, risePx),
        modifier = modifier,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceMedium)
                .heightIn(max = Dimensions.CommandMenuHeight),
        ) {
            val matchedCommands = remember(commands, query) { filterCommands(commands, query) }
            CommandAutocompletePopupContent(
                catalogStatus = catalogStatus,
                matchedCommands = matchedCommands,
                partialSkills = partialSkills,
                retryAvailable = retryAvailable,
                onRetry = onRetry,
                onSelect = { selectedCmd ->
                    dismissedLocally = true
                    onSelect(selectedCmd)
                    onDismissRequest?.invoke()
                },
            )
        }
    }
}

internal fun shouldResetCommandDismissal(lastQuery: String, query: String): Boolean {
    val current = activeCommandToken(query) ?: return true
    val previous = activeCommandToken(lastQuery) ?: return true
    return previous.kind != current.kind ||
        previous.startIndex != current.startIndex ||
        query.length < lastQuery.length
}

private fun commandMenuEnterTransition(reduced: Boolean, risePx: Int): EnterTransition =
    if (reduced) {
        // 减少动态也要有一次淡化：直接出现比 150ms 渐变更生硬，也更难察觉上下文变化。
        fadeIn(animationSpec = MotionSpecs.reducedFade())
    } else {
        fadeIn(animationSpec = MotionSpecs.effectsFast(false)) + slideInVertically(
            animationSpec = MotionSpecs.spatialFast(false),
            initialOffsetY = { risePx },
        )
    }

private fun commandMenuExitTransition(reduced: Boolean, risePx: Int): ExitTransition =
    if (reduced) {
        fadeOut(animationSpec = MotionSpecs.reducedFade())
    } else {
        fadeOut(animationSpec = MotionSpecs.effectsFast(false)) + slideOutVertically(
            animationSpec = MotionSpecs.spatialFast(false),
            targetOffsetY = { risePx },
        )
    }

@Composable
private fun CommandAutocompletePopupContent(
    catalogStatus: String?,
    matchedCommands: List<AgentCommand>,
    partialSkills: Boolean,
    retryAvailable: Boolean,
    onRetry: (() -> Unit)?,
    onSelect: (String) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(Dimensions.SpaceSmall),
    ) {
        when {
            catalogStatus != null -> CommandCatalogStatusRow(catalogStatus, retryAvailable, onRetry)
            matchedCommands.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceCompact),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(UiR.string.conv_command_menu_no_match),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            ) {
                if (partialSkills) item { Text(stringResource(UiR.string.conv_menu_partial)) }
                items(matchedCommands, key = { it.command }) { command ->
                    CommandItemRow(command = command, onSelect = onSelect)
                }
            }
        }
    }
}

@Composable
private fun CommandCatalogStatusRow(
    catalogStatus: String,
    retryAvailable: Boolean,
    onRetry: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Dimensions.SpaceCompact, end = Dimensions.SpaceTiny, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = catalogStatus,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (retryAvailable && onRetry != null) {
            TextButton(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text(stringResource(UiR.string.conv_command_menu_catalog_retry)) }
        }
    }
}

@Composable
fun CommandItemRow(
    command: AgentCommand,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = if (command.remoteAction) actionDescription(command.command) else command.description
    ListItem(
        onClick = { onSelect(command.command) },
        modifier = modifier.testTag("chat-command-item:${command.command}").fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
            .semantics { role = Role.Button },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        supportingContent = if (description.isBlank()) null else ({ Text(description) }),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Text(
                text = command.command,
                style = AppTextStyles.Mono,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )
            val hint = command.argumentHint
            if (!hint.isNullOrBlank()) {
                Text(hint, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun canRetryCatalog(state: Loadable<*>, missingSlash: Boolean, skills: AgentCommandCatalog?) =
    missingSlash || state is Loadable.Empty || (state as? Loadable.Failed)?.retryable == true ||
        skills?.skillAvailability in setOf(SkillAvailability.EMPTY, SkillAvailability.FAILED)

@Composable
private fun commandStatus(state: Loadable<*>, missingSlash: Boolean, skills: AgentCommandCatalog?): String? =
    when (state) {
        Loadable.Idle -> stringResource(UiR.string.conv_command_menu_catalog_idle)
        Loadable.Loading -> stringResource(UiR.string.conv_command_menu_catalog_loading)
        Loadable.Empty -> stringResource(UiR.string.conv_command_menu_catalog_empty)
        is Loadable.Failed -> stringResource(UiR.string.conv_command_menu_catalog_failed, state.code)
        is Loadable.Ready -> when {
            missingSlash -> stringResource(UiR.string.conv_command_menu_no_match)
            skills != null -> skillMessage(skills)
            else -> null
        }
    }

@Composable
private fun skillMessage(catalog: AgentCommandCatalog): String? = when (catalog.skillAvailability) {
    SkillAvailability.UNSUPPORTED -> stringResource(UiR.string.conv_menu_unsupported)
    SkillAvailability.NEEDS_SESSION -> stringResource(UiR.string.conv_menu_needs_session)
    SkillAvailability.EMPTY -> stringResource(UiR.string.conv_menu_empty)
    SkillAvailability.FAILED -> stringResource(UiR.string.conv_menu_failed, catalog.skillFailure.orEmpty())
    null -> null
}

@Composable
private fun actionDescription(command: String): String = when (command) {
    "/status" -> stringResource(UiR.string.conv_menu_status)
    "/permission" -> stringResource(UiR.string.conv_menu_permission)
    "/fork" -> stringResource(UiR.string.conv_menu_fork)
    "/goal" -> stringResource(UiR.string.conv_menu_goal)
    "/diff" -> stringResource(UiR.string.conv_menu_diff)
    "/compact" -> stringResource(UiR.string.conv_menu_compact)
    "/review" -> stringResource(UiR.string.conv_menu_review)
    "/skills" -> stringResource(UiR.string.conv_menu_skills)
    else -> ""
}

/** 兼容已有的列表入口。 */
@Composable
fun CommandMenu(
    catalogState: Loadable<AgentCommandCatalog>,
    query: String,
    onSelect: (String) -> Unit,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    visible: Boolean = hasActiveCommandQuery(query),
    onDismissRequest: (() -> Unit)? = null,
) {
    CommandAutocompletePopup(
        catalogState = catalogState,
        query = query,
        onSelect = onSelect,
        modifier = modifier,
        visible = visible,
        onDismissRequest = onDismissRequest,
        onRetry = onRetry,
    )
}

/** 命令菜单出现/消失时的上浮位移（M11：4dp）。 */
private val CommandMenuRise = 4.dp
