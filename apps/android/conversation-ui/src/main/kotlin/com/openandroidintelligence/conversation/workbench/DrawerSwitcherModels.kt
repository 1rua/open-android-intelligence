package com.openandroidintelligence.conversation.workbench

/** 侧边抽屉顶部 Host 快捷切换列表中的单个主机选项。 */
data class DrawerHostOption(
    val id: String,
    val name: String,
    val online: Boolean,
    val selected: Boolean,
)

/** 侧边抽屉顶部 Host 快捷切换的纯 UI 状态与交互回调。 */
data class DrawerHostMenuState(
    val activeHostName: String?,
    val hosts: List<DrawerHostOption>,
    val switchingHostId: String? = null,
    val refreshing: Boolean = false,
    val onRefreshHosts: (() -> Unit)? = null,
    val onSelectHost: (String) -> Unit,
)

/** 侧边抽屉底栏后端 Agent 选择列表中的单个后端选项。 */
data class DrawerAgentOption(
    val id: String,
    val label: String,
    val online: Boolean,
    val selected: Boolean,
)

/** 侧边抽屉底栏后端 Agent 选择器的纯 UI 状态与交互回调。 */
data class DrawerAgentMenuState(
    val activeAgentLabel: String?,
    val agents: List<DrawerAgentOption>,
    val switchingAgentId: String? = null,
    val enabled: Boolean = true,
    val onSelectAgent: (String) -> Unit,
)
