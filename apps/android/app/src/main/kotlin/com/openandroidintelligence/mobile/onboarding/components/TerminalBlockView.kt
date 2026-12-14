package com.openandroidintelligence.mobile.onboarding.components

import androidx.compose.foundation.background
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.CardDefaults
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.AppStateColors
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.mobile.onboarding.data.TerminalBlock
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

/** 「已复制」状态保持时长：1.5 秒足够看清，又不会让按钮长期停在完成态。 */
private const val CopiedFeedbackMillis = 1_500L

/**
 * 终端代码块（Terminal Block View）：Gateway 部署教程里的可复制命令框。
 *
 * 结构照原型分两层：
 * 1. 顶部栏（surfaceContainerHigh）：左侧是**语境标签**（"Terminal · 安装插件"），
 *    它告诉用户这条命令要在哪个环境里执行；右侧是复制按钮。
 * 2. 命令区（surfaceContainer）：主题等宽字体，**必须换行、不横向裁切**——
 *    手机竖屏下一条带续行反斜杠的安装命令很容易超宽，截断会让用户漏拷参数。
 *    这里靠 softWrap（Compose Text 默认）实现 `white-space: pre-wrap` 的等价效果，
 *    且不做任何 maxLines 限制。
 *
 * 复制反馈：
 * - 点击后写入系统剪贴板，按钮文字变「已复制」并换用 [AppStateColors.success]；
 * - 1.5 秒后由 [LaunchedEffect] 自动复原，不依赖外部状态，也不留「复制成功」的哑状态；
 * - 颜色不是唯一信号：按钮同时改了文字，符合状态色使用约定。
 *
 * @param block 要展示的命令块。命令为纯文本、不含富文本标记，保证粘贴回去可直接执行。
 * @param onCopy 可选的复制回调（用于上报分析或提示 Toast）。默认 null，
 *   此时复制仍然发生——剪贴板写入是本组件的自带能力，不因回调缺失而失效。
 */
@Composable
fun TerminalBlockView(
    block: TerminalBlock,
    modifier: Modifier = Modifier,
    onCopy: ((String) -> Unit)? = null,
) {
    val clipboardManager = LocalClipboardManager.current
    val stateColors: AppStateColors = LocalAppStateColors.current
    var copied by remember(block) { mutableStateOf(false) }

    // 复制成功后自行倒计时复原：交给副作用而不是点击处理里的协程作用域，
    // 这样组件被移出组合时计时也会随之取消，不会向已销毁的界面写状态。
    LaunchedEffect(copied) {
        if (copied) {
            delay(CopiedFeedbackMillis)
            copied = false
        }
    }

    TerminalCard(block, copied, stateColors.success, modifier) {
        clipboardManager.setText(AnnotatedString(block.command))
        copied = true
        onCopy?.invoke(block.command)
    }
}

@Composable
private fun TerminalCard(
    block: TerminalBlock,
    copied: Boolean,
    successColor: Color,
    modifier: Modifier,
    onCopy: () -> Unit,
) {
    OutlinedCard(
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            // ── 顶部栏：语境标签 + 复制 ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    // 垂直方向不留内边距：顶部栏高度由复制按钮的最小触控尺寸撑开，
                    // 叠加留白会让这一行比原型明显更厚。
                    .padding(horizontal = Dimensions.SpaceCompact),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = block.label,
                    style = AppTextStyles.MonoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    // 标签是定位信息，允许截断：完整命令区才是必读内容，标签截断不损失信息。
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CopyButton(copied, successColor, onCopy)
            }

            // ── 命令区：等宽、可换行、不截断 ──
            Text(
                text = block.command,
                style = AppTextStyles.Mono,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = Dimensions.SpaceCompact,
                        vertical = Dimensions.SpaceCompact,
                    ),
            )
        }
    }
}

/** 保留完整命令的复制动作和可朗读的完成状态。 */
@Composable
private fun CopyButton(
    copied: Boolean,
    successColor: Color,
    onCopy: () -> Unit,
) {
    val label = stringResource(if (copied) UiR.string.common_copied else UiR.string.common_action_copy)
    val description = stringResource(if (copied) UiR.string.common_copied_command else UiR.string.common_action_copy_command)
    OutlinedButton(
        onClick = onCopy,
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.semantics {
            contentDescription = description
            liveRegion = LiveRegionMode.Polite
        },
    ) {
        Text(label, color = if (copied) successColor else Color.Unspecified)
    }
}
