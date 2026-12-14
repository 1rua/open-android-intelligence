package com.openandroidintelligence.conversation.voice

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.openandroidintelligence.conversation.composer.ComposerActionButton
import com.openandroidintelligence.conversation.composer.ComposerCircleIconAction
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 录音中的输入行：`× 取消 / 波形 + 计时 / 发送`。
 *
 * 主会话的输入栏与默认数字助手的紧凑输入栏共用这一份实现：波形、计时与两个操作按钮
 * 只有一个来源，两处不会随时间漂移成两种动画。计时与柱高都来自宿主的真实录音状态，
 * 组件不自行计时、也不生成伪波形。
 *
 * 无障碍：波形与计时合并成一个朗读节点（「正在录音 / 已录制 N 秒」），
 * 取消与发送保持独立可聚焦，TalkBack 能分别操作。
 *
 * @param elapsedMs 已经录制的真实时长（毫秒）。
 * @param level 当前音量（0..1），用来推进波形窗口。
 */
@Composable
fun VoiceRecordingRow(
    elapsedMs: Long,
    level: Float,
    onCancel: () -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = Dimensions.SpaceTiny, vertical = Dimensions.SpaceTiny)
                .heightIn(min = Dimensions.ComposerMinHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            ComposerCircleIconAction(
                icon = Icons.Outlined.Close,
                contentDescription = stringResource(UiR.string.conv_voice_action_cancel_cd),
                onClick = onCancel,
            )
            RecordingStatus(elapsedMs, level, Modifier.weight(1f))
            ComposerActionButton(
                description = stringResource(UiR.string.conv_voice_action_send_cd),
                onClick = onSend,
                modifier = Modifier.size(Dimensions.ComposerPrimaryAction),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
            }
        }
    }
}

@Composable
private fun RecordingStatus(elapsedMs: Long, level: Float, modifier: Modifier) {
    val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
    val recording = stringResource(UiR.string.conv_voice_recording_cd)
    val duration = stringResource(UiR.string.conv_voice_recorded_seconds, totalSeconds)
    Row(
        modifier = modifier
            .padding(horizontal = Dimensions.SpaceSmall)
            .semantics(mergeDescendants = true) {
                contentDescription = recording
                stateDescription = duration
                liveRegion = LiveRegionMode.Polite
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        RecordingWaveform(
            level = level,
            // 以已录时长为采样键：安静时音量不变，波形也要按真实采样节奏向前滚动。
            sampleKey = elapsedMs,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatVoiceDuration(elapsedMs),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
