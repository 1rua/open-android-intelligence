package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun DrawerHostMenuCard(
    hostMenu: DrawerHostMenuState,
    onSelectHost: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSwitchingHost = hostMenu.switchingHostId != null
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth().testTag("drawer-host-menu"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            DrawerHostMenuHeader(
                refreshing = hostMenu.refreshing,
                isSwitchingHost = isSwitchingHost,
                onRefreshHosts = hostMenu.onRefreshHosts,
            )
            if (hostMenu.hosts.isEmpty()) {
                Text(
                    text = stringResource(UiR.string.drawer_host_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = DrawerSwitcherListMaxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
                ) {
                    hostMenu.hosts.forEach { host ->
                        DrawerSwitcherOptionRow(
                            label = host.name,
                            online = host.online,
                            selected = host.selected,
                            switching = hostMenu.switchingHostId == host.id,
                            enabled = host.online && !isSwitchingHost,
                            testTag = "drawer-host-option:${host.id}",
                            onClick = { onSelectHost(host.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerHostMenuHeader(
    refreshing: Boolean,
    isSwitchingHost: Boolean,
    onRefreshHosts: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(UiR.string.drawer_host_switcher_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        onRefreshHosts?.let { refresh ->
            IconButton(
                onClick = refresh,
                enabled = !refreshing && !isSwitchingHost,
                modifier = Modifier.size(DrawerCardActionSize).testTag("drawer-host-refresh"),
            ) {
                if (refreshing) {
                    CircularProgressIndicator(modifier = Modifier.size(DrawerInlineProgressSize), strokeWidth = Dimensions.StrokeStitch)
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(UiR.string.drawer_host_refresh_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(Dimensions.SmallIcon),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DrawerAgentSwitcherTrigger(
    agentMenu: DrawerAgentMenuState?,
    online: Boolean,
    expanded: Boolean,
    canExpand: Boolean,
    reduceMotion: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSwitching = agentMenu?.switchingAgentId != null
    val effectiveEnabled = online && (agentMenu?.enabled == true)
    val agents = agentMenu?.agents.orEmpty()
    val isSingleAgent = !isSwitching && effectiveEnabled && agents.size == 1
    val isOfflineOrEmpty = !isSwitching && (!effectiveEnabled || agents.isEmpty())
    val displayText = resolveAgentTriggerLabel(agentMenu, online, canExpand, isSingleAgent, isSwitching)
    val triggerCd = stringResource(UiR.string.drawer_agent_switcher_cd, displayText)
    val chevronRotation = rememberExpandChevronRotation(expanded, reduceMotion, "drawer-agent-chevron", 180f, 0f)
    val palette = agentTriggerPalette(expanded, canExpand, isSingleAgent || isSwitching, isOfflineOrEmpty)

    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = palette.container,
        modifier = modifier
            .clip(RoundedCornerShape(AppRadius.Card))
            .clickable(enabled = canExpand, role = Role.Button, onClick = onToggleExpand)
            .semantics { contentDescription = triggerCd }
            .testTag("drawer-agent-switcher"),
    ) {
        DrawerAgentTriggerRow(
            displayText = displayText,
            isSwitching = isSwitching,
            emphasized = canExpand || isSingleAgent,
            canExpand = canExpand,
            expanded = expanded,
            chevronRotation = chevronRotation,
            palette = palette,
        )
    }
}

private data class AgentTriggerPalette(val container: Color, val content: Color, val icon: Color)

@Composable
private fun DrawerAgentTriggerRow(
    displayText: String,
    isSwitching: Boolean,
    emphasized: Boolean,
    canExpand: Boolean,
    expanded: Boolean,
    chevronRotation: Float,
    palette: AgentTriggerPalette,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (isSwitching) {
            CircularProgressIndicator(
                modifier = Modifier.size(DrawerInlineProgressSize).testTag("drawer-agent-switching-indicator"),
                strokeWidth = Dimensions.StrokeStitch,
            )
        } else {
            Icon(Icons.Default.Hub, contentDescription = null, tint = palette.icon, modifier = Modifier.size(Dimensions.SmallIcon))
        }
        Text(
            text = displayText,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
            color = palette.content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (canExpand) {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = stringResource(if (expanded) UiR.string.drawer_collapse_cd else UiR.string.drawer_expand_cd),
                tint = palette.content,
                modifier = Modifier.testTag("drawer-agent-chevron").size(Dimensions.SmallIcon).graphicsLayer { rotationZ = chevronRotation },
            )
        }
    }
}

@Composable
private fun resolveAgentTriggerLabel(
    agentMenu: DrawerAgentMenuState?,
    online: Boolean,
    canExpand: Boolean,
    isSingleAgent: Boolean,
    isSwitching: Boolean,
): String {
    if (isSwitching) {
        val targetLabel = findSwitchingAgentLabel(agentMenu)
        return if (targetLabel != null) stringResource(UiR.string.drawer_agent_switching_to, targetLabel)
        else stringResource(UiR.string.drawer_agent_switching)
    }
    val activeLabel = resolveActiveAgentMenuLabel(agentMenu)
    return when {
        activeLabel != null -> activeLabel
        canExpand -> stringResource(UiR.string.drawer_agent_select_placeholder)
        isSingleAgent -> agentMenu?.agents?.singleOrNull()?.label.orEmpty()
        !online || agentMenu?.enabled == false -> stringResource(UiR.string.drawer_agent_offline)
        else -> stringResource(UiR.string.drawer_agent_empty)
    }
}

private fun findSwitchingAgentLabel(agentMenu: DrawerAgentMenuState?): String? {
    val id = agentMenu?.switchingAgentId ?: return null
    return agentMenu.agents.firstOrNull { it.id == id }?.label?.takeIf(String::isNotBlank)
}

private fun resolveActiveAgentMenuLabel(agentMenu: DrawerAgentMenuState?): String? {
    val agents = agentMenu?.agents.orEmpty()
    return agentMenu?.activeAgentLabel?.trim()?.takeIf(String::isNotEmpty)
        ?: agents.firstOrNull { it.selected }?.label
        ?: agents.singleOrNull()?.label
}

@Composable
private fun agentTriggerPalette(
    expanded: Boolean,
    canExpand: Boolean,
    isFlat: Boolean,
    isOfflineOrEmpty: Boolean,
): AgentTriggerPalette {
    val content = when {
        expanded -> MaterialTheme.colorScheme.onSecondaryContainer
        isOfflineOrEmpty -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
        else -> MaterialTheme.colorScheme.onSurface
    }
    return AgentTriggerPalette(
        container = agentTriggerContainerColor(expanded, canExpand, isFlat),
        content = content,
        icon = agentTriggerIconColor(expanded, canExpand, isOfflineOrEmpty),
    )
}

@Composable
private fun agentTriggerContainerColor(expanded: Boolean, canExpand: Boolean, isFlat: Boolean): Color = when {
    expanded -> MaterialTheme.colorScheme.secondaryContainer
    canExpand -> MaterialTheme.colorScheme.surfaceContainerHigh
    isFlat -> MaterialTheme.colorScheme.surfaceContainer
    else -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.6f)
}

@Composable
private fun agentTriggerIconColor(expanded: Boolean, canExpand: Boolean, isOfflineOrEmpty: Boolean): Color = when {
    expanded -> MaterialTheme.colorScheme.onSecondaryContainer
    canExpand -> MaterialTheme.colorScheme.primary
    isOfflineOrEmpty -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun DrawerAgentMenuCard(
    agents: List<DrawerAgentOption>,
    switchingAgentId: String?,
    onSelectAgent: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSwitching = switchingAgentId != null
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.testTag("drawer-agent-menu"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Text(
                text = stringResource(UiR.string.drawer_agent_switcher_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = DrawerSwitcherListMaxHeight)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            ) {
                agents.forEach { agent ->
                    DrawerSwitcherOptionRow(
                        label = agent.label,
                        online = agent.online,
                        selected = agent.selected,
                        switching = false,
                        enabled = agent.online && !isSwitching,
                        testTag = "drawer-agent-option:${agent.id}",
                        onClick = { onSelectAgent(agent.id) },
                    )
                }
            }
        }
    }
}

/** 抽屉与推送目标共用同一选项样式，支持附加原地展开箭头。 */
@Composable
fun DrawerSwitcherOptionRow(
    label: String,
    online: Boolean,
    selected: Boolean,
    switching: Boolean,
    enabled: Boolean,
    testTag: String,
    expanded: Boolean? = null,
    offlineLabel: String? = null,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val textColor = when {
        selected -> MaterialTheme.colorScheme.onSecondaryContainer
        online -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadius.Card))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Box(
                modifier = Modifier
                    .size(DrawerStatusDot)
                    .clip(CircleShape)
                    .background(if (online) stateColors.success else MaterialTheme.colorScheme.outline),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            DrawerSwitcherOptionAccessories(online, selected, switching, expanded, offlineLabel)
        }
    }
}

@Composable
private fun DrawerSwitcherOptionAccessories(
    online: Boolean,
    selected: Boolean,
    switching: Boolean,
    expanded: Boolean?,
    offlineLabel: String?,
) {
    if (switching) {
        CircularProgressIndicator(modifier = Modifier.size(DrawerInlineProgressSize), strokeWidth = Dimensions.StrokeStitch)
    } else {
        if (!online && (offlineLabel != null || !selected)) {
            Text(offlineLabel ?: stringResource(UiR.string.common_status_offline),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.SmallIcon))
        }
    }
    if (expanded != null) DrawerSwitcherDisclosureChevron(expanded)
}

@Composable
private fun DrawerSwitcherDisclosureChevron(expanded: Boolean) {
    val rotation = rememberExpandChevronRotation(expanded, LocalMotionPolicy.current.isReduced, "drawer-option-chevron")
    Icon(
        Icons.Default.ExpandMore,
        contentDescription = stringResource(if (expanded) UiR.string.drawer_collapse_cd else UiR.string.drawer_expand_cd),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(Dimensions.SmallIcon).graphicsLayer { rotationZ = rotation },
    )
}

private val DrawerCardActionSize = 32.dp
private val DrawerSwitcherListMaxHeight = 220.dp
