package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.ui.resources.R as UiR

/** 气泡顶栏与内容区分开消费安全边距。系统返回与返回会话列表共用同一操作。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BubbleFrame(
    title: String,
    onShowBrowser: (() -> Unit)?,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Text(title, Modifier.semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    if (onShowBrowser != null) {
                        TextButton(onClick = onShowBrowser, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(UiR.string.conv_bubble_action_session_list))
                        }
                    }
                },
                actions = {
                    TextButton(onClick = onClose, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(UiR.string.common_action_close))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), content = content)
    }
}
