package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsListItem
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 操作提示条关闭按钮的 contentDescription，界面测试据此定位。 */
const val NOTICE_DISMISS_LABEL = "关闭操作提示"

/**
 * 宿主是否装配了通知采集通道。
 *
 * 现状：已装配（Wave 1 按 D6 注入 `:notification-control`/`:notification-host`，
 * 监听服务在 Manifest 声明、经系统「通知使用权」显式授予；registry 未装配时
 * 端口 deny-first，设置子页如实呈现「未装配」）。
 */
const val PUSH_CHANNEL_WIRED = true

fun replyNotificationPresentation(wired: Boolean, systemAllowed: Boolean): CapabilityPresentation = when {
    !wired -> CapabilityPresentation(false, UiR.string.conn_reply_notifications_unavailable)
    !systemAllowed -> CapabilityPresentation(true, UiR.string.conn_reply_notifications_permission)
    else -> CapabilityPresentation(true, UiR.string.conn_reply_notifications_ready)
}

@Composable
internal fun ConversationBubbleSettingsItem(refreshKey: Boolean = false) {
    val context = LocalContext.current
    var refresh by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    val bubblePreference = androidx.compose.runtime.remember(context, refresh, refreshKey) {
        context.getSystemService(android.app.NotificationManager::class.java).bubblePreference
    }
    SettingsNavigationItem(
        headline = "会话气泡",
        supporting = when (bubblePreference) {
            android.app.NotificationManager.BUBBLE_PREFERENCE_ALL -> "系统允许全部会话使用气泡"
            android.app.NotificationManager.BUBBLE_PREFERENCE_SELECTED -> "由 Android 按会话选择是否显示气泡"
            else -> "系统尚未允许会话气泡，可前往系统设置开启"
        },
        onClick = {
            val settings = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(settings)
            } catch (_: android.content.ActivityNotFoundException) {
                val fallback = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(fallback) }
                catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(context, "系统未提供通知设置入口", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        },
    )
}

@Composable
internal fun LiveUpdatesSettingsItem() {
    if (android.os.Build.VERSION.SDK_INT < 36) return
    val context = LocalContext.current
    SettingsNavigationItem(
        headline = "实时任务状态",
        supporting = "允许系统突出显示运行中的 Agent 任务，具体展示位置由设备决定",
        onClick = {
            val settings = ReplyNotificationSettings(context).liveUpdatesSettingsIntent()
                ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val fallback = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(settings ?: fallback) }
            catch (_: android.content.ActivityNotFoundException) {
                try { context.startActivity(fallback) }
                catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(context, "系统未提供通知设置入口", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        },
    )
}

/**
 * 设置页「系统通知推送」条目的呈现结论：
 * 需要「宿主装配了推送通道」+「网关同意会话镜像」+「存在活动配对」同时成立。
 */
fun notificationPushCapabilityPresentation(
    grantsBound: Boolean,
    mirrorAgreed: Boolean?,
    pushChannelWired: Boolean = PUSH_CHANNEL_WIRED,
): CapabilityPresentation = when {
    !grantsBound -> CapabilityPresentation(
        enabled = false,
        supporting = UiR.string.conn_push_pairing_missing,
    )
    else -> notificationPushPresentation(
        pushChannelWired = pushChannelWired,
        mirrorAgreed = mirrorAgreed,
    )
}

/**
 * 会话级操作提示条：登出/续期这类落网结果必须可见、可关，而不是静默。
 *
 * 文案由实际连接状态持有者生成——只陈述事实与下一步动作；这里只负责让它
 * 出现在界面上，并提供明确的关闭路径。
 */
@Composable
fun OperationNoticeBanner(
    text: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            onRetry?.let { retry -> TextButton(onClick = retry) { Text("重试") } }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = NOTICE_DISMISS_LABEL,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

/** [NegotiatedCapabilitiesGroup] 渲染的闭集键 → 人类可读名。 */
val negotiatedCapabilityLabels: Map<String, String> = mapOf(
    "agent-command-catalog-v1" to "指令目录",
    "agent-command-new-v1" to "新建对话指令",
    "agent-approval-cards-v1" to "审批卡片",
    "message-batches-v1" to "批量发送消息",
    "newline-v1" to "换行输入",
    "generation-cancel-v1" to "生成中止",
    "conversation-mirror-v1" to "会话镜像",
    "conversation-management-v1" to "会话与文件夹管理",
)

/** 协商协议仍保留 attachment-status-v1，但它属于内部能力，不单独向用户展示。 */
private val visibleNegotiatedCapabilityKeys = ConversationUiFeature.CLOSED_SET.filterNot {
    it == "attachment-status-v1"
}

/**
 * 「协商能力」分组：按契约 §4 接收 已连接状态 的完整能力位，
 * 但只渲染有用户可见含义的项目。三种状态各有各的话——
 * `true`「已启用」、`false`「服务端不支持」、`null`「未声明」——任何把
 * 未声明折叠成不支持的写法都会把一台可以升级的网关说成已拒绝。
 */
@Composable
fun NegotiatedCapabilitiesGroup(
    conversationUi: Map<String, Boolean?>,
    modifier: Modifier = Modifier,
) {
    SettingsSectionCard(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
            visibleNegotiatedCapabilityKeys.forEachIndexed { index, key ->
                if (index > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                SettingsListItem(
                    headline = negotiatedCapabilityLabels[key] ?: key,
                    supporting = stringResource(conversationUiStatusLabel(conversationUi[key])),
                    icon = null,
                )
            }
        }
    }
}

/**
 * 「系统通知推送」授权条目：
 * 推送通道未装配或会话镜像未协商一致时明确不可用。
 */
@Composable
fun NotificationPushCapabilityItem(
    checked: Boolean,
    presentation: CapabilityPresentation,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    SettingsSwitchItem(
        headline = "Agent 任务通知",
        supporting = stringResource(presentation.supporting),
        checked = checked,
        enabled = presentation.enabled,
        icon = icon,
        onCheckedChange = onCheckedChange,
        modifier = modifier.testTag("notification-push-capability-item"),
    )
}

/** Human-readable next steps for the actual device publication or Android blocking code. */
internal fun deviceCapabilityReasonLabel(reason: String): String {
    val code = reason.takeIf { Regex("[A-Z][A-Z0-9_]{0,127}").matches(it) }
        ?: return "尚未提供可识别的阻塞原因"
    val description = when (code) {
        "LOCAL_AUTHORIZATION_CHANGED" -> "本机设置已变化，正在同步最新设置"
        "PAIRING_BINDING_CHANGED", "DEVICE_SESSION_CHANGED" -> "连接已变化，等待当前连接重新同步"
        "GRANT_STALE", "CAPABILITY_PUBLICATION_STALE" -> "状态已更新，正在重新读取"
        "NETWORK_ERROR" -> "网络暂不可用，连接恢复后自动重试"
        "LOCAL_AUTHORIZATION_STATE_INCOMPLETE", "INSTALLATION_CAPABILITY_MIGRATION_FAILED",
        "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED", "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE", "LOCAL_AUTHORIZATION_AUDIT_FAILED", "LOCAL_AUTHORIZATION_MIGRATION_REQUIRED" ->
            "无法读取本机授权设置，请检查存储或升级应用后重试"
        "LOCAL_CAPABILITY_DISABLED" -> "已关闭"
        "CAPABILITY_DIGEST_MISMATCH", "CAPABILITY_BINDING_INVALID", "PAIRING_INVALID" -> "状态校验未通过，请检查 OAI Core 版本"
        else -> "当前阻塞原因"
    }
    return "$description（$code）"
}
