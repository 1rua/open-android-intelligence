package com.openandroidintelligence.mobile.push

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.workbench.DrawerSwitcherOptionRow
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun PushTargetTree(
    directory: PushTargetDirectory?,
    selected: Set<PushEndpoint>,
    enabled: Boolean,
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
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
            Text(stringResource(UiR.string.capability_push_targets), style = MaterialTheme.typography.labelMedium)
            val edit = PushTargetEdit(directory, account, selected, enabled, onChange)
            hosts.values.forEach { host ->
                key(host.deviceId) {
                    PushHostBranch(directory, host, saved.filter { it.hostDeviceId == host.deviceId }, edit)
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
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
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
        (found.keys + saved.map { it.workspaceId }).forEach { id ->
            key(id) {
                PushWorkspaceBranch(directory, found[id], saved.filter { it.workspaceId == id }, children, edit)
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
        (sessions + saved).distinctBy { it.identity }.forEach { entry ->
            val isOnline = entry.identity in currentIds
            val target = if (isOnline) entry else savedById[entry.identity] ?: entry
            key(entry.identity) {
                PushSessionOption(target, workspace?.agent?.host, isOnline,
                    edit.copy(enabled = edit.enabled && children.expanded))
            }
        }
    }
}

@Composable
private fun PushSessionOption(target: RemotePushTarget, host: PushTargetHost?, online: Boolean, edit: PushTargetEdit) {
    val name = pushTargetName(target.names.session, target.sessionId)
    val selected = target.endpoint() in edit.selected
    DrawerSwitcherOptionRow(
        label = name ?: stringResource(UiR.string.conv_browser_unnamed_thread),
        online = online,
        selected = selected,
        switching = false,
        enabled = edit.enabled && (online || selected),
        testTag = "push-target-session",
        offlineLabel = stringResource(UiR.string.capability_status_offline),
        onClick = { edit.toggle(target, host, online) },
    )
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
    Column {
        DrawerSwitcherOptionRow(
            label = label, online = online && !unavailable, selected = false,
            switching = status == PushBranchLoad.LOADING, enabled = parentExpanded,
            testTag = tag, expanded = expanded, offlineLabel = stringResource(
                if (unavailable) UiR.string.capability_app_unavailable else UiR.string.capability_status_offline,
            ),
            onClick = { expanded = !expanded },
        )
        ExpandableRegion(expanded = visible, modifier = Modifier.fillMaxWidth().padding(start = Dimensions.SpaceSmall)) {
            content(entries, PushBranchChildren(visible, status == PushBranchLoad.LOADED))
        }
    }
}

private fun logPushDirectoryUnavailable(failure: PushDirectoryUnavailable) {
    val causeType = failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName
    java.util.logging.Logger.getLogger("RemotePushDirectory").warning("PUSH_TARGET_DIRECTORY_UNAVAILABLE:$causeType")
}
