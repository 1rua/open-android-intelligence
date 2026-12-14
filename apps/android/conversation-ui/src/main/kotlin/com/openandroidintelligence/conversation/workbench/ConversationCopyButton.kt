package com.openandroidintelligence.conversation.workbench

import android.content.ClipData
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.theme.Dimensions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 对话复制操作统一使用官方文字按钮。流式消息可按消息身份保留反馈状态。 */
@Composable
internal fun ConversationCopyButton(
    text: String,
    copyLabel: String,
    copiedLabel: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    feedbackKey: Any = text,
    feedbackMillis: Long? = 1_500L,
    actionLabel: String = copyLabel,
    description: String? = null,
    announcement: String? = null,
    toast: String? = null,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val notify = rememberCopyFeedback(announcement, toast)
    var requests by remember(feedbackKey, enabled) { mutableIntStateOf(0) }
    val copied = requests > 0
    LaunchedEffect(feedbackKey, requests) {
        if (copied && feedbackMillis != null) {
            delay(feedbackMillis)
            requests = 0
        }
    }
    val label = if (copied) copiedLabel else copyLabel
    TextButton(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipData.newPlainText(copyLabel, text).toClipEntry())
                requests++
                notify()
            }
        },
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget).semantics {
            onClick(actionLabel, null)
            if (description != null) contentDescription = if (copied) copiedLabel else description
            if (announcement == null) liveRegion = LiveRegionMode.Polite
        },
    ) {
        Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, null, Modifier.size(Dimensions.SmallIcon))
        Spacer(Modifier.width(Dimensions.SpaceTiny))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

/** 复制完成后分别发送原有读屏和短提示，某个窗口已经关闭时另一条反馈仍可使用。 */
@Composable
private fun rememberCopyFeedback(announcement: String?, toast: String?): () -> Unit {
    val view = LocalView.current
    val context = LocalContext.current
    return {
        if (announcement != null) {
            try {
                view.announceForAccessibility(announcement)
            } catch (failure: IllegalStateException) {
                Log.w("ConversationCopy", "无法播报复制结果", failure)
            }
        }
        if (toast != null) {
            try {
                Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
            } catch (failure: WindowManager.BadTokenException) {
                Log.w("ConversationCopy", "复制窗口已关闭", failure)
            } catch (failure: IllegalStateException) {
                Log.w("ConversationCopy", "无法显示复制结果", failure)
            }
        }
    }
}
