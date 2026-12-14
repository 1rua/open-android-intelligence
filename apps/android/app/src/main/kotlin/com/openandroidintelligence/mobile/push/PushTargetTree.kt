package com.openandroidintelligence.mobile.push

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.mobile.settings.SettingsCardDivider
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val TargetStatusDotSize = 8.dp
private val TargetProgressSize = 16.dp

@Composable
internal fun PushTargetTree(
    directory: PushTargetDirectory?,
    selected: Set<PushEndpoint>,
    enabled: Boolean,
    showTopDivider: Boolean = false,
    onChange: (Set<PushEndpoint>) -> Unit,
) {
    if (directory == null) return
    val snapshot by directory.hosts.collectAsState(initial = directory.currentHosts())
    val account = snapshot.account ?: return
    val saved = selected.mapNotNull { it.remoteTarget }.filter { it.origin == account.origin && it.accountId == account.accountId }
    val hosts = snapshot.hosts.filter { it.account == account }.associateBy { it.deviceId }.toMutableMap()
    saved.forEach { entry ->
        hosts.putIfAbsent(entry.hostDeviceId, PushTargetHost(account, entry.hostDeviceId, entry.names.host, false))
    }
    if (hosts.isEmpty()) return

    key(directory, account) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            if (showTopDivider) SettingsCardDivider()
            Text(
                text = stringResource(UiR.string.capability_push_targets),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val edit = PushTargetEdit(directory, account, selected, enabled, onChange)
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                hosts.values.forEach { host ->
                    key(host.deviceId) {
                        PushHostBranch(directory, host, saved.filter { it.hostDeviceId == host.deviceId }, edit)
                    }
                }
            }
        }
    }
}

private data class PushTargetEdit(
    val directory: PushTargetDirectory,
    val account: RemoteActiveAccount,
    val selected: Set<PushEndpoint>,
    val enabled: Boolean,
    val onChange: (Set<PushEndpoint>) -> Unit,
) {
    fun toggle(target: RemotePushTarget, host: PushTargetHost?, online: Boolean) {
        if (!enabled) return
        val current = directory.currentHosts()
        if (current.account != account) return
        // 点击可能发生在网络或账号已经变化、树尚未重绘时。
        if (target.endpoint() !in selected && (!online || host == null || !current.isCurrentOnline(host))) return
        onChange(selected.withPushTarget(target))
    }
}

private data class PushBranchChildren(val expanded: Boolean, val current: Boolean)

@Composable
private fun PushHostBranch(directory: PushTargetDirectory, host: PushTargetHost, saved: List<RemotePushTarget>, edit: PushTargetEdit) {
    val name = branchName(host.name, saved.firstOrNull()?.names?.host, host.online, host.deviceId)
    PushDirectoryBranch(
        label = name ?: stringResource(UiR.string.capability_push_unnamed_host),
        online = host.online,
        tag = "push-target-host",
        lookup = host,
        load = { directory.agents(host) },
    ) { agents, children ->
        val found = agents.associateBy { it.backend }
        (found.keys + saved.map { it.backend }).forEach { backend ->
            key(backend) {
                PushAgentBranch(directory, found[backend], saved.filter { it.backend == backend }, children, edit)
            }
        }
    }
}

@Composable
private fun PushAgentBranch(
    directory: PushTargetDirectory,
    agent: PushTargetAgent?,
    saved: List<RemotePushTarget>,
    parent: PushBranchChildren,
    edit: PushTargetEdit,
) {
    val online = parent.current && agent != null
    val name = branchName(agent?.name, saved.firstOrNull()?.names?.agent, online)
    PushDirectoryBranch(
        label = name ?: stringResource(UiR.string.capability_push_unnamed_agent),
        online = online,
        tag = "push-target-agent",
        lookup = agent,
        parentExpanded = parent.expanded,
        load = { if (agent != null) directory.workspaces(agent) else emptyList() },
    ) { workspaces, children ->
        val found = workspaces.associateBy { it.id }
        // 同一助理的所有工作区共用一个目标会话选择组。
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            (found.keys + saved.map { it.workspaceId }).forEach { id ->
                key(id) {
                    PushWorkspaceBranch(directory, found[id], saved.filter { it.workspaceId == id }, children, edit)
                }
            }
        }
    }
}

@Composable
private fun PushWorkspaceBranch(
    directory: PushTargetDirectory,
    workspace: PushTargetWorkspace?,
    saved: List<RemotePushTarget>,
    parent: PushBranchChildren,
    edit: PushTargetEdit,
) {
    val cached = saved.firstOrNull()
    val online = parent.current && workspace != null
    val name = branchName(workspace?.name, cached?.names?.workspace, online, workspace?.id ?: cached?.workspaceId.orEmpty())
    PushDirectoryBranch(
        label = name ?: stringResource(UiR.string.capability_push_unnamed_workspace),
        online = online,
        tag = "push-target-workspace",
        lookup = workspace,
        parentExpanded = parent.expanded,
        load = { if (workspace != null) directory.sessions(workspace) else emptyList() },
    ) { sessions, children ->
        val currentIds = if (children.current) sessions.mapTo(mutableSetOf()) { it.identity } else emptySet()
        val savedById = saved.associateBy { it.identity }
        val rows = (sessions + saved).distinctBy { it.identity }
        rows.forEachIndexed { index, entry ->
            val isOnline = entry.identity in currentIds
            val target = if (isOnline) entry else savedById[entry.identity] ?: entry
            key(entry.identity) {
                PushSessionOption(
                    target, workspace?.agent?.host, isOnline,
                    edit.copy(enabled = edit.enabled && children.expanded),
                    ListItemDefaults.segmentedShapes(index, rows.size),
                )
            }
        }
    }
}

@Composable
private fun PushSessionOption(
    target: RemotePushTarget,
    host: PushTargetHost?,
    online: Boolean,
    edit: PushTargetEdit,
    shapes: ListItemShapes,
) {
    val name = pushTargetName(target.names.session, target.sessionId)
    val selected = target.endpoint() in edit.selected
    SegmentedListItem(
        modifier = Modifier.testTag("push-target-session"),
        selected = selected,
        enabled = edit.enabled && (online || selected),
        shapes = shapes,
        onClick = { edit.toggle(target, host, online) },
        leadingContent = { PushTargetLeadingIndicator(online, selected) },
        supportingContent = if (online) null else {
            { Text(stringResource(UiR.string.capability_status_offline)) }
        },
    ) { Text(name ?: stringResource(UiR.string.conv_browser_unnamed_thread)) }
}

private fun branchName(discovered: String?, saved: String?, online: Boolean, vararg identifiers: String): String? {
    val discoveredName = pushTargetName(discovered, *identifiers)
    val savedName = pushTargetName(saved, *identifiers)
    return if (online) discoveredName ?: savedName else savedName ?: discoveredName
}

private enum class PushBranchLoad { INITIAL, LOADING, LOADED, UNAVAILABLE }

@Composable
private fun <T> PushDirectoryBranch(
    label: String,
    online: Boolean,
    tag: String,
    lookup: Any?,
    parentExpanded: Boolean = true,
    load: suspend () -> List<T>,
    content: @Composable (List<T>, PushBranchChildren) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    // 离线时保留已展开的目录缓存，新结果核验成功前只展示离线项。
    var entries by remember { mutableStateOf(emptyList<T>(), referentialEqualityPolicy()) }
    val visible = expanded && parentExpanded
    var status by remember(lookup, visible, online) { mutableStateOf(PushBranchLoad.INITIAL) }
    LaunchedEffect(lookup, visible, online) {
        if (!visible || !online) return@LaunchedEffect
        status = PushBranchLoad.LOADING
        try {
            val loaded = load()
            currentCoroutineContext().ensureActive()
            entries = loaded
            status = PushBranchLoad.LOADED
        } catch (failure: PushDirectoryUnavailable) {
            currentCoroutineContext().ensureActive()
            logPushDirectoryUnavailable(failure)
            status = PushBranchLoad.UNAVAILABLE
        }
    }
    val unavailable = status == PushBranchLoad.UNAVAILABLE
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    val offlineLabel = stringResource(if (unavailable) UiR.string.capability_app_unavailable else UiR.string.capability_status_offline)
    Column(Modifier.fillMaxWidth()) {
        PushTargetNodeRow(
            label = label, online = online && !unavailable,
            loading = status == PushBranchLoad.LOADING, enabled = parentExpanded, testTag = tag,
            expanded = expanded, offlineLabel = offlineLabel, onClick = { expanded = !expanded },
        )
        ExpandableRegion(expanded = visible, modifier = Modifier.fillMaxWidth().pushBranchGuideLine(guideColor)) {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                content(entries, PushBranchChildren(visible, status == PushBranchLoad.LOADED))
            }
        }
    }
}

/** 为展开后的推送目标子层级提供统一缩进与左侧竖向引导线。 */
private fun Modifier.pushBranchGuideLine(guideColor: Color): Modifier = this
    .padding(start = Dimensions.SpaceSmall)
    .drawBehind {
        val stroke = Dimensions.StrokeHairline.toPx()
        val verticalInset = Dimensions.SpaceTiny.toPx()
        if (size.height > verticalInset * 2f) {
            drawLine(
                color = guideColor,
                start = Offset(stroke, verticalInset),
                end = Offset(stroke, size.height - verticalInset),
                strokeWidth = stroke,
            )
        }
    }
    .padding(start = Dimensions.SpaceCompact)

/** 目录只负责展开与收起，选中状态由叶子会话独占。 */
@Composable
private fun PushTargetNodeRow(
    label: String,
    online: Boolean,
    loading: Boolean,
    enabled: Boolean,
    testTag: String,
    expanded: Boolean,
    offlineLabel: String,
    onClick: () -> Unit,
) {
    val rotation = rememberExpandChevronRotation(expanded, LocalMotionPolicy.current.isReduced, "push-target-chevron")
    SegmentedListItem(
        modifier = Modifier.testTag(testTag).semantics { role = Role.Button },
        onClick = onClick,
        enabled = enabled,
        shapes = ListItemDefaults.segmentedShapes(0, 1),
        leadingContent = { PushTargetLeadingIndicator(online, selected = false) },
        supportingContent = if (online) null else { { Text(offlineLabel) } },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (loading) AppLoadingIndicator(modifier = Modifier.size(TargetProgressSize))
                Icon(
                    imageVector = Icons.Default.ExpandMore,
                    contentDescription = stringResource(if (expanded) UiR.string.drawer_collapse_cd else UiR.string.drawer_expand_cd),
                    modifier = Modifier.size(Dimensions.SmallIcon).graphicsLayer { rotationZ = rotation },
                )
            }
        },
    ) { Text(label) }
}

@Composable
private fun PushTargetLeadingIndicator(online: Boolean, selected: Boolean) {
    if (selected) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        return
    }
    val dotColor = if (online) LocalAppStateColors.current.success else MaterialTheme.colorScheme.outline
    Box(
        modifier = Modifier.size(TargetStatusDotSize).clip(CircleShape).background(dotColor),
    )
}

private fun logPushDirectoryUnavailable(failure: PushDirectoryUnavailable) {
    val causeType = failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName
    java.util.logging.Logger.getLogger("RemotePushDirectory").warning("PUSH_TARGET_DIRECTORY_UNAVAILABLE:$causeType")
}
