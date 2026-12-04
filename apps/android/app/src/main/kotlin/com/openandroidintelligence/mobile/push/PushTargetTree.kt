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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.workbench.DrawerSwitcherOptionRow
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun PushTargetTree(
    directory: PushTargetDirectory?,
    selected: Set<PushEndpoint>,
    enabled: Boolean,
    onChange: (Set<PushEndpoint>) -> Unit,
) {
    if (directory == null) return
    val snapshot by directory.hosts.collectAsState(initial = PushTargetHosts(null))
    val account = snapshot.account ?: return
    val saved = selected.mapNotNull { it.remoteTarget }.filter { it.origin == account.origin && it.accountId == account.accountId }
    val hosts = snapshot.hosts.filter { it.account == account }.associateBy { it.deviceId }.toMutableMap()
    saved.forEach { entry ->
        hosts.putIfAbsent(entry.hostDeviceId, PushTargetHost(account, entry.hostDeviceId, entry.names.host, false))
    }
    if (hosts.isEmpty()) return

    key(account) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
            Text(stringResource(UiR.string.capability_push_targets), style = MaterialTheme.typography.labelMedium)
            val edit = PushTargetEdit(selected, enabled, onChange)
            hosts.values.forEach { host ->
                key(host.deviceId) {
                    PushHostBranch(directory, host, saved.filter { it.hostDeviceId == host.deviceId }, edit)
                }
            }
        }
    }
}

private data class PushTargetEdit(
    val selected: Set<PushEndpoint>,
    val enabled: Boolean,
    val onChange: (Set<PushEndpoint>) -> Unit,
)

@Composable
private fun PushHostBranch(directory: PushTargetDirectory, host: PushTargetHost, saved: List<RemotePushTarget>, edit: PushTargetEdit) {
    val name = pushTargetName(host.name, host.deviceId) ?: pushTargetName(saved.firstOrNull()?.names?.host, host.deviceId)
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
        ) { agents, expanded ->
            val found = agents.associateBy { it.backend }
            (found.keys + saved.map { it.backend }).forEach { backend ->
                key(backend) {
                    PushAgentBranch(directory, found[backend], saved.filter { it.backend == backend }, expanded, edit)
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
    visible: Boolean,
    edit: PushTargetEdit,
) {
    val name = pushTargetName(agent?.name) ?: pushTargetName(saved.firstOrNull()?.names?.agent)
    PushDirectoryBranch(
        label = name ?: stringResource(UiR.string.capability_push_unnamed_agent),
        online = agent != null,
        tag = "push-target-agent",
        lookup = agent,
        parentExpanded = visible,
        load = { if (agent != null) directory.workspaces(agent) else emptyList() },
    ) { workspaces, expanded ->
        val found = workspaces.associateBy { it.id }
        (found.keys + saved.map { it.workspaceId }).forEach { id ->
            key(id) {
                PushWorkspaceBranch(directory, found[id], saved.filter { it.workspaceId == id }, expanded, edit)
            }
        }
    }
}

@Composable
private fun PushWorkspaceBranch(
    directory: PushTargetDirectory,
    workspace: PushTargetWorkspace?,
    saved: List<RemotePushTarget>,
    visible: Boolean,
    edit: PushTargetEdit,
) {
    val cached = saved.firstOrNull()
    val name = pushTargetName(workspace?.name) ?: cached?.let { pushTargetName(it.names.workspace, it.workspaceId) }
    PushDirectoryBranch(
        label = name ?: stringResource(UiR.string.capability_push_unnamed_workspace),
        online = workspace != null,
        tag = "push-target-workspace",
        lookup = workspace,
        parentExpanded = visible,
        load = { if (workspace != null) directory.sessions(workspace) else emptyList() },
    ) { sessions, expanded ->
        val online = sessions.associateBy { it.identity }
        (sessions + saved).distinctBy { it.identity }.forEach { target ->
            key(target.identity) {
                PushSessionOption(target, online.containsKey(target.identity), edit.copy(enabled = edit.enabled && expanded))
            }
        }
    }
}

@Composable
private fun PushSessionOption(target: RemotePushTarget, online: Boolean, edit: PushTargetEdit) {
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
        onClick = { edit.onChange(edit.selected.withPushTarget(target)) },
    )
}

@Composable
private fun <T> PushDirectoryBranch(
    label: String,
    online: Boolean,
    tag: String,
    lookup: Any?,
    parentExpanded: Boolean = true,
    load: suspend () -> List<T>,
    content: @Composable (List<T>, Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var entries by remember(lookup, online) { mutableStateOf(emptyList<T>()) }
    var loading by remember(lookup) { mutableStateOf(false) }
    var unavailable by remember(lookup, online) { mutableStateOf(false) }
    val visible = expanded && parentExpanded
    LaunchedEffect(lookup, visible, online) {
        if (!visible || !online) return@LaunchedEffect
        loading = true
        try {
            entries = load()
            unavailable = false
        } catch (failure: PushDirectoryUnavailable) {
            logPushDirectoryUnavailable(failure)
            entries = emptyList()
            unavailable = true
        } finally {
            loading = false
        }
    }
    Column {
        DrawerSwitcherOptionRow(
            label = label, online = online && !unavailable, selected = false, switching = loading, enabled = parentExpanded,
            testTag = tag, expanded = expanded, offlineLabel = stringResource(
                if (unavailable) UiR.string.capability_app_unavailable else UiR.string.capability_status_offline,
            ),
            onClick = { expanded = !expanded },
        )
        ExpandableRegion(expanded = visible, modifier = Modifier.fillMaxWidth().padding(start = Dimensions.SpaceSmall)) {
            content(entries, visible)
        }
    }
}

private fun logPushDirectoryUnavailable(failure: PushDirectoryUnavailable) {
    val causeType = failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName
    java.util.logging.Logger.getLogger("RemotePushDirectory").warning("PUSH_TARGET_DIRECTORY_UNAVAILABLE:$causeType")
}
