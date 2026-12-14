package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable

/** 抽屉和常驻侧栏只共享浏览状态。搜索和筛选按工作区目录与普通会话目录分开。 */
internal class DrawerSearchState(
    val query: MutableState<String>,
    val filter: MutableState<String?>,
    val collapsed: MutableState<List<String>>,
    val scroll: LazyListState,
)

internal val LocalWorkspaceSearch = compositionLocalOf<DrawerSearchState?> { null }
internal val LocalConversationSearch = compositionLocalOf<DrawerSearchState?> { null }

@Composable
internal fun rememberDrawerSearchState(): DrawerSearchState {
    val query = rememberSaveable { mutableStateOf("") }
    val filter = rememberSaveable { mutableStateOf<String?>(null) }
    val collapsed = rememberSaveable { mutableStateOf(emptyList<String>()) }
    val scroll = rememberLazyListState()
    return remember(query, filter, collapsed, scroll) { DrawerSearchState(query, filter, collapsed, scroll) }
}

/** 两种宿主共享查询条件，文本框在各自的布局中重新测量。 */
@Composable
internal fun rememberDrawerContent(drawerContent: @Composable () -> Unit): @Composable () -> Unit {
    val workspace = rememberDrawerSearchState()
    val conversations = rememberDrawerSearchState()
    return {
        CompositionLocalProvider(
            LocalWorkspaceSearch provides workspace,
            LocalConversationSearch provides conversations,
        ) { drawerContent() }
    }
}
