package com.openandroidintelligence.mobile

import android.util.Log
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.components.SettingsTone
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.authproduction.AndroidRemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.RemoteInstallationIdentityStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.security.GeneralSecurityException
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR

/** 登录后选择 Host 与 Agent。 */
@Composable
internal fun RemoteLoginAgentSelector(runtime: RemoteRuntime) {
    val agentConn by runtime.agentConnection.collectAsState()
    val soleOnlineHost = agentConn.hosts.singleOrNull { it.online }
    val selectedHostId = agentConn.selectedHostId
        ?: soleOnlineHost?.deviceId?.takeIf { agentConn.agentsForHost(it).isNotEmpty() }
    var autoDiscoveredHost by remember(agentConn.account?.origin, agentConn.account?.accountId) {
        mutableStateOf<String?>(null)
    }

    LaunchedEffect(agentConn.account, soleOnlineHost, selectedHostId, agentConn.agents.isEmpty(), agentConn.busy, agentConn.errorCode) {
        val sole = soleOnlineHost ?: return@LaunchedEffect
        if (agentConn.account != null &&
            selectedHostId == null &&
            agentConn.agents.isEmpty() &&
            !agentConn.busy &&
            agentConn.errorCode == null &&
            autoDiscoveredHost != sole.deviceId
        ) {
            autoDiscoveredHost = sole.deviceId
            runtime.inspectAvailableAgents(sole)
        }
    }

    RemoteHostAndAgentSections(
        runtime = runtime,
        agentConn = agentConn,
        selectedHostId = selectedHostId,
        agentSelectionHint = stringResource(UiR.string.remote_agent_select_hint),
    )
}

@Composable
private fun RemoteHostAndAgentSections(
    runtime: RemoteRuntime,
    agentConn: AgentConnectionState,
    selectedHostId: String? = agentConn.selectedHostId,
    agentSelectionHint: String? = null,
) {
    val agents = agentConn.agentsForHost(selectedHostId)
    SectionLabel(stringResource(UiR.string.remote_hosts))
    val hosts = agentConn.hosts
    if (hosts.isNotEmpty()) {
        SettingsSegmentedList(hosts.size, Modifier.selectableGroup()) { index ->
            val host = hosts[index]
            val isSelected = selectedHostId == host.deviceId
            SettingsListItem(
                headline = host.name,
                modifier = Modifier.testTag("remote-host-item:${host.deviceId}"),
                supporting = stringResource(if (host.online) UiR.string.common_status_online else UiR.string.common_status_offline),
                selected = isSelected,
                icon = if (isSelected) Icons.Default.Check else Icons.Default.Hub,
                enabled = !agentConn.busy && host.online,
                onClick = { runtime.discover(host) },
            )
        }
    }
    SettingsSegmentedList(1) {
        SettingsListItem(
            headline = stringResource(UiR.string.remote_refresh_hosts),
            modifier = Modifier.testTag("remote-refresh-hosts"),
            enabled = !agentConn.busy && agentConn.account != null,
            onClick = { runtime.refreshHosts() },
        )
    }

    SectionLabel(stringResource(UiR.string.remote_available_agents))
    if (agents.isEmpty()) {
        SettingsSegmentedList(1) {
            SettingsListItem(
                headline = stringResource(UiR.string.remote_agent_none_discovered),
                supporting = if (selectedHostId == null) stringResource(UiR.string.remote_agent_select_host_hint) else null,
            )
        }
    } else {
        SettingsSegmentedList(agents.size, Modifier.selectableGroup()) { index ->
            AgentOption(agents[index], agentConn, agentSelectionHint) { runtime.selectAgent(it) }
        }
    }
    if (selectedHostId != null && selectedHostId == agentConn.browsedHostId) {
        BackendFailureRows(agentConn.backendFailures)
    }
}

@Composable
private fun AgentOption(
    agent: DiscoveredAgent,
    state: AgentConnectionState,
    hint: String?,
    onSelect: (DiscoveredAgent) -> Unit,
) {
    val selected = state.activeAgent == agent.key
    val statusHint = when {
        state.switchingAgent == agent.key -> stringResource(UiR.string.remote_agent_switching)
        selected -> stringResource(UiR.string.remote_agent_active)
        !agent.hostOnline -> stringResource(UiR.string.common_status_offline)
        else -> hint
    }
    SettingsListItem(
        headline = agent.backendName,
        modifier = Modifier.testTag("remote-agent-item:${agent.key.backendId.value}"),
        supporting = statusHint,
        selected = selected,
        icon = if (selected) Icons.Default.Check else Icons.Default.Hub,
        enabled = agent.hostOnline && state.switchingAgent == null,
        onClick = { onSelect(agent) },
    )
}

@Composable
private fun BackendFailureRows(failures: Map<String, String>) {
    if (failures.isEmpty()) return
    val entries = failures.entries.toList()
    SettingsSegmentedList(entries.size) { index ->
        val (backend, code) = entries[index]
        SettingsListItem(backend, supporting = remoteConnectionFailureText(code), tone = SettingsTone.DANGER)
    }
}

/** 保留连接、助手、账号、安全四组结构，只替换有真实来源的 Remote 连接数据。 */
@Composable
internal fun RemoteConnectionSettingsScreen(
    runtime: RemoteRuntime,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val agentConn by runtime.agentConnection.collectAsState()
    val client by runtime.accountRuntime.state.collectAsState()
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val installation = remember(context) { RemoteInstallationIdentityStore(context) }
    var deviceName by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(installation) { deviceName = withContext(Dispatchers.IO) { runCatching { installation.deviceName() }.getOrNull() } }
    SettingsPageScaffold(stringResource(UiR.string.conn_screen_title), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel(stringResource(UiR.string.conn_section_current_connection))
            SettingsSegmentedList(
                {
                    SettingsListItem(
                        stringResource(UiR.string.conn_server_address_title),
                        supporting = agentConn.account?.origin ?: stringResource(UiR.string.conn_server_address_none),
                    )
                },
                {
                    SettingsListItem(
                        stringResource(UiR.string.remote_client_role),
                        modifier = Modifier.testTag("remote-client-status"), supporting = remoteClientLabel(client),
                    )
                },
                { PhoneConnectionStatus(runtime, agentConn) },
                { RemoteHostStandbySetting(runtime, agentConn.account) },
                {
                    RemoteDeviceNameSetting(deviceName) { name ->
                        withContext(Dispatchers.IO) {
                            installation.migrateActiveAccount(RemoteCredentialVault(context), AndroidRemoteIdentityProtector())
                            installation.updateDeviceName(name)
                        }
                        deviceName = name.trim()
                    }
                },
                { SettingsNavigationItem(stringResource(UiR.string.conn_item_diagnostics), onClick = onOpenDiagnostics) },
            )
            RemoteHostAndAgentSections(runtime, agentConn)
            AccountManagement(agentConn.account?.accountId) { confirmLogout = true }
            SectionLabel(stringResource(UiR.string.conn_section_security))
            RemoteTransportSecurityCard(agentConn.account?.origin, client)
        }
    }
    if (confirmLogout) {
        RemoteLogoutConfirmDialog(
            onConfirm = { confirmLogout = false; runtime.logout() },
            onDismiss = { confirmLogout = false },
        )
    }
}

/** 主机列表保留浏览选中态。受控连接只显示实际正在探测的电脑。 */
@Composable
internal fun PhoneConnectionStatus(runtime: RemoteRuntime, state: AgentConnectionState) {
    if (!BuildConfig.ALLOW_PHONE_CONTROL) return
    val phone = runtime.remotePhone ?: return
    val current by phone.connected.collectAsState()
    val id = current?.takeIf { it.account == state.account }?.hostId
    val name = state.hosts.firstOrNull { it.deviceId == id }?.name?.takeIf(String::isNotBlank)
    SettingsListItem(
        stringResource(UiR.string.remote_host_role),
        modifier = Modifier.testTag("remote-phone-status"),
        supporting = name ?: id ?: stringResource(UiR.string.remote_role_stopped),
    )
}

/** 开关只写入本次账号授权，手机动作仍由本机权限决定。 */
@Composable
internal fun RemoteHostStandbySetting(runtime: RemoteRuntime, account: RemoteActiveAccount?) {
    if (!BuildConfig.ALLOW_PHONE_CONTROL) return
    val connection = runtime.accountRuntime
    val active by connection.account.collectAsState()
    val failure by connection.clientFailureSnapshot.collectAsState()
    val standby by connection.hostStandbyEnabled.collectAsState()
    val scope = rememberCoroutineScope()
    var pending by remember(account) { mutableStateOf(false) }
    var failed by remember(account) { mutableStateOf(false) }
    val current = account != null && account == active
    val checked = current && standby
    val description = stringResource(if (checked) UiR.string.remote_control_enabled else UiR.string.remote_control_disabled)
    SettingsSwitchItem(
        headline = stringResource(UiR.string.remote_allow_background),
        supporting = if (failed) description + "\n" + stringResource(UiR.string.common_status_failed) else description,
        checked = checked,
        enabled = current && standbyEditable(failure?.account == account, checked, pending),
        onCheckedChange = { requested ->
            if (account != null && !pending) {
                pending = true
                failed = false
                scope.launch {
                    try { failed = !runtime.setPhoneStandby(account, requested) }
                    finally { pending = false }
                }
            }
        },
    )
}

private fun standbyEditable(failed: Boolean, checked: Boolean, pending: Boolean) = (!failed || checked) && !pending

@Composable
private fun AccountManagement(accountId: String?, onLogout: () -> Unit) {
    SectionLabel(stringResource(UiR.string.conn_section_account_management))
    SettingsSegmentedList(if (accountId == null) 1 else 2) { index ->
        if (index == 0) {
            SettingsListItem(
                stringResource(UiR.string.conn_item_current_account), icon = Icons.Default.Person,
                supporting = accountId ?: stringResource(UiR.string.conn_account_status_not_logged_in),
            )
        } else {
            SettingsListItem(stringResource(UiR.string.common_action_logout), tone = SettingsTone.DANGER, onClick = onLogout)
        }
    }
}

@Composable
private fun RemoteTransportSecurityCard(
    origin: String?,
    client: RemoteAccountConnectionState,
) {
    SettingsSegmentedList(1) {
        val connected = client == RemoteAccountConnectionState.CONNECTED
        val address = origin?.let(ServiceAddress::parse).takeIf { connected }
        SettingsListItem(
            stringResource(UiR.string.conn_item_transport_encryption),
            supporting = stringResource(
                when {
                    address == null -> UiR.string.conn_encryption_none
                    address.scheme.equals("https", ignoreCase = true) -> UiR.string.conn_encryption_system_ca
                    else -> UiR.string.conn_encryption_http_warning
                },
            ),
        )
    }
}

@Composable
private fun RemoteLogoutConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(UiR.string.conn_dialog_logout_title)) },
        text = { Text(stringResource(UiR.string.conn_dialog_logout_message)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(UiR.string.common_action_logout)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.common_action_cancel)) } },
    )
}

/** 改名只更新安装资料，注册时携带；不为改名保留账号级令牌。 */
@Composable
internal fun RemoteDeviceNameSetting(name: String?, onSave: suspend (String) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsListItem(stringResource(UiR.string.remote_device_name), supporting = name,
        enabled = name != null && !saving, onClick = { draft = name.orEmpty(); failed = false; editing = true })
    if (editing) AlertDialog(
        onDismissRequest = { if (!saving) editing = false },
        title = { Text(stringResource(UiR.string.remote_device_name)) },
        text = {
            OutlinedTextField(value = draft, onValueChange = { draft = it; failed = false }, singleLine = true,
                    enabled = !saving, modifier = Modifier.testTag("remote-device-name-input"),
                    label = { Text(stringResource(UiR.string.remote_device_name)) },
                    isError = failed,
                    supportingText = { Text(stringResource(if (failed) UiR.string.remote_device_name_save_failed else UiR.string.remote_device_name_effect)) })
        },
        confirmButton = { TextButton(enabled = !saving && runCatching { RemoteInstallationIdentityStore.normalizeName(draft) }.isSuccess,
            onClick = {
                saving = true
                scope.launch {
                    try {
                        if (saveRemoteDeviceName(draft, onSave)) editing = false else failed = true
                    } finally {
                        saving = false
                    }
                }
            }) { Text(stringResource(UiR.string.common_action_save)) } },
        dismissButton = { TextButton(enabled = !saving, onClick = { editing = false }) { Text(stringResource(UiR.string.common_action_cancel)) } },
    )
}

private const val REMOTE_SETTINGS_LOG_TAG = "RemoteConnectionSettings"

private suspend fun saveRemoteDeviceName(
    draft: String,
    onSave: suspend (String) -> Unit,
): Boolean = try {
    onSave(draft)
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (cause: IllegalArgumentException) {
    Log.w(REMOTE_SETTINGS_LOG_TAG, "REMOTE_DEVICE_NAME_SAVE_FAILED", cause)
    false
} catch (cause: IllegalStateException) {
    Log.w(REMOTE_SETTINGS_LOG_TAG, "REMOTE_DEVICE_NAME_SAVE_FAILED", cause)
    false
} catch (cause: IOException) {
    Log.w(REMOTE_SETTINGS_LOG_TAG, "REMOTE_DEVICE_NAME_SAVE_FAILED", cause)
    false
} catch (cause: GeneralSecurityException) {
    Log.w(REMOTE_SETTINGS_LOG_TAG, "REMOTE_DEVICE_NAME_SAVE_FAILED", cause)
    false
} catch (cause: SecurityException) {
    Log.w(REMOTE_SETTINGS_LOG_TAG, "REMOTE_DEVICE_NAME_SAVE_FAILED", cause)
    false
}

@Composable
internal fun RemoteConnectionDiagnosticsScreen(runtime: RemoteRuntime, presentation: SettingsPresentation, onBack: () -> Unit) {
    val agentConn by runtime.agentConnection.collectAsState()
    val client by runtime.accountRuntime.state.collectAsState()
    SettingsPageScaffold(stringResource(UiR.string.conn_item_diagnostics), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel(stringResource(UiR.string.conn_section_status_diagnostics))
            SettingsSegmentedList(
                { SettingsListItem(stringResource(UiR.string.remote_client_role), supporting = remoteClientLabel(client)) },
                { PhoneConnectionStatus(runtime, agentConn) },
                {
                    SettingsListItem(
                        stringResource(UiR.string.conn_item_current_agent),
                        supporting = runtime.connectedAgentName ?: stringResource(UiR.string.conn_agent_not_fetched),
                    )
                },
            )
            agentConn.errorCode?.let { code ->
                SettingsSegmentedList(1) {
                    SettingsListItem(
                        stringResource(UiR.string.conn_status_failed),
                        supporting = remoteConnectionFailureText(code), tone = SettingsTone.DANGER,
                    )
                }
            }
            BackendFailureRows(agentConn.backendFailures)
        }
    }
}

@Composable
private fun remoteClientLabel(state: RemoteAccountConnectionState): String = stringResource(when (state) {
    RemoteAccountConnectionState.SIGNED_OUT -> UiR.string.remote_role_signed_out
    RemoteAccountConnectionState.READY -> UiR.string.remote_role_ready
    RemoteAccountConnectionState.CONNECTING -> UiR.string.remote_role_connecting
    RemoteAccountConnectionState.CONNECTED -> UiR.string.remote_role_connected
    RemoteAccountConnectionState.DISCONNECTED -> UiR.string.remote_role_disconnected
})
