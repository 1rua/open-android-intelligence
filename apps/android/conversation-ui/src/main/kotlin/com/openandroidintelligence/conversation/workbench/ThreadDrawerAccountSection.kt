package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import com.openandroidintelligence.design.components.AppLoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR
import java.util.Locale

@Composable
internal fun DrawerAccountRow(
    username: String,
    gatewayLabel: String,
    online: Boolean,
    agentName: String?,
    avatar: ImageBitmap?,
    onChangeAvatar: (() -> Unit)?,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute?,
    hostMenu: DrawerHostMenuState?,
    hostExpanded: Boolean,
    canExpandHosts: Boolean,
    reduceMotion: Boolean,
    onToggleHostMenu: () -> Unit,
    showConnectionStatus: Boolean = true,
) {
    val activeHostLabel = hostMenu?.activeHostName?.trim()?.takeIf(String::isNotEmpty)
        ?: gatewayLabel.removePrefix("https://")
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        DrawerAccountAvatar(username = username, avatar = avatar, onChangeAvatar = onChangeAvatar)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = username,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hostMenu != null) {
                DrawerHostSwitcherTrigger(
                    hostMenu = hostMenu,
                    activeHostLabel = activeHostLabel,
                    hostExpanded = hostExpanded,
                    canExpandHosts = canExpandHosts,
                    reduceMotion = reduceMotion,
                    onToggleHostMenu = onToggleHostMenu,
                )
            } else {
                Text(
                    text = activeHostLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Dimensions.SpaceTiny),
                )
            }
            val agentContext = conciseDrawerAgentContext(agentName, hostMenu?.activeHostName)
            if (showConnectionStatus) {
                DrawerConnectionStatusRow(agentContext, online, streamHealth, transportRoute)
            } else if (agentContext != null) {
                Text(agentContext, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Dimensions.SpaceTiny))
            }
        }
    }
}

@Composable
private fun DrawerAccountAvatar(
    username: String,
    avatar: ImageBitmap?,
    onChangeAvatar: (() -> Unit)?,
) {
    val avatarCd = stringResource(
        if (onChangeAvatar != null) UiR.string.conv_drawer_cd_change_avatar
        else UiR.string.conv_drawer_cd_account_avatar,
    )
    val content: @Composable () -> Unit = {
        if (avatar != null) {
            Image(
                bitmap = avatar,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = accountInitial(username),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
    val avatarStyle = Modifier.size(DrawerAvatarSize).clip(CircleShape)
        .background(MaterialTheme.colorScheme.primaryContainer).semantics { contentDescription = avatarCd }
    if (onChangeAvatar == null) {
        Box(avatarStyle, contentAlignment = Alignment.Center) { content() }
    } else {
        IconButton(onClick = onChangeAvatar, shapes = IconButtonDefaults.shapes()) {
            Box(avatarStyle, contentAlignment = Alignment.Center) { content() }
        }
    }
}

@Composable
private fun DrawerHostSwitcherTrigger(
    hostMenu: DrawerHostMenuState,
    activeHostLabel: String,
    hostExpanded: Boolean,
    canExpandHosts: Boolean,
    reduceMotion: Boolean,
    onToggleHostMenu: () -> Unit,
) {
    val isSwitchingHost = hostMenu.switchingHostId != null
    val hostButtonText = resolveHostButtonText(hostMenu, activeHostLabel, isSwitchingHost)
    val hostSwitcherCd = stringResource(UiR.string.drawer_host_switcher_cd, hostButtonText)
    val hostChevronRotation = rememberExpandChevronRotation(hostExpanded, reduceMotion, "drawer-host-chevron")
    val tint = if (hostExpanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val hasChrome = canExpandHosts || isSwitchingHost
    val containerColor = hostTriggerContainerColor(hostExpanded, hasChrome)

    FilledTonalButton(
        onClick = onToggleHostMenu,
        enabled = canExpandHosts && !isSwitchingHost,
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            disabledContainerColor = containerColor,
        ),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Dimensions.SpaceSmall),
        modifier = Modifier.padding(top = Dimensions.SpaceTiny, end = Dimensions.SpaceCompact)
            .heightIn(min = Dimensions.MinimumTouchTarget)
            .semantics { contentDescription = hostSwitcherCd }
            .testTag("drawer-host-switcher"),
    ) {
        DrawerHostSwitcherContent(hostButtonText, tint, hasChrome, isSwitchingHost, canExpandHosts, hostExpanded, hostChevronRotation)
    }
}

@Composable
private fun hostTriggerContainerColor(hostExpanded: Boolean, hasChrome: Boolean): Color = when {
    hostExpanded -> MaterialTheme.colorScheme.secondaryContainer
    hasChrome -> MaterialTheme.colorScheme.surfaceContainerHigh
    else -> Color.Transparent
}

@Composable
private fun DrawerHostSwitcherContent(
    hostButtonText: String,
    tint: Color,
    hasChrome: Boolean,
    isSwitchingHost: Boolean,
    canExpandHosts: Boolean,
    hostExpanded: Boolean,
    hostChevronRotation: Float,
) {
    Row(
        modifier = Modifier.padding(horizontal = if (hasChrome) Dimensions.SpaceSmall else 0.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        if (isSwitchingHost) {
            AppLoadingIndicator(
                modifier = Modifier.size(DrawerInlineProgressSize).testTag("drawer-host-switching-indicator"),
            )
        }
        Text(
            text = hostButtonText,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (canExpandHosts && !isSwitchingHost) {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = stringResource(if (hostExpanded) UiR.string.drawer_collapse_cd else UiR.string.drawer_expand_cd),
                tint = tint,
                modifier = Modifier.testTag("drawer-host-chevron").size(DrawerInlineChevronSize).graphicsLayer { rotationZ = hostChevronRotation },
            )
        }
    }
}

@Composable
private fun resolveHostButtonText(
    hostMenu: DrawerHostMenuState,
    activeHostLabel: String,
    isSwitchingHost: Boolean,
): String {
    val switchingHostTarget = hostMenu.switchingHostId?.let { targetId ->
        hostMenu.hosts.firstOrNull { it.id == targetId }?.name
    }
    return when {
        isSwitchingHost && !switchingHostTarget.isNullOrBlank() ->
            stringResource(UiR.string.drawer_host_switching_to, switchingHostTarget)
        isSwitchingHost -> stringResource(UiR.string.drawer_host_switching)
        else -> activeHostLabel
    }
}

@Composable
private fun DrawerConnectionStatusRow(
    conciseAgentContext: String?,
    online: Boolean,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute?,
) {
    val stateColors = LocalAppStateColors.current
    val statusColor = if (online && streamHealth == StreamHealth.LIVE) stateColors.success else stateColors.warning
    val connectionSummaryCd = accountConnectionLabel(conciseAgentContext, online, streamHealth, transportRoute)
    val connectionStatusText = accountConnectionLabel(null, online, streamHealth, transportRoute)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        modifier = Modifier
            .padding(top = Dimensions.SpaceTiny)
            .semantics(mergeDescendants = true) { contentDescription = connectionSummaryCd },
    ) {
        Box(modifier = Modifier.size(DrawerStatusDot).clip(CircleShape).background(statusColor))
        conciseAgentContext?.let { name ->
            Text(
                text = name,
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Text(
            text = connectionStatusText,
            style = MaterialTheme.typography.labelSmall,
            color = statusColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun accountInitial(username: String): String = username.trim().let { name ->
    if (name.isEmpty()) "?" else String(Character.toChars(name.codePointAt(0))).uppercase(Locale.ROOT)
}

/** 剥离与上方独立 Host 按钮重复的主机名前缀。 */
internal fun conciseDrawerAgentContext(agentName: String?, activeHostName: String?): String? {
    val trimmedAgent = agentName?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val trimmedHost = activeHostName?.trim()?.takeIf(String::isNotEmpty) ?: return trimmedAgent
    val duplicatePrefix = "$trimmedHost · "
    return if (trimmedAgent.startsWith(duplicatePrefix)) {
        trimmedAgent.removePrefix(duplicatePrefix).trim().takeIf(String::isNotEmpty)
    } else {
        trimmedAgent
    }
}

private val DrawerAvatarSize = 40.dp
internal val DrawerStatusDot = 6.dp
internal val DrawerInlineProgressSize = 14.dp
private val DrawerInlineChevronSize = 16.dp
