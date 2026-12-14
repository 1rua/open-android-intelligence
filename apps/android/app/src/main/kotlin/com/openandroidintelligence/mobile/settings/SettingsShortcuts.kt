package com.openandroidintelligence.mobile.settings

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.listSaver
import androidx.navigation.NavHostController
import com.openandroidintelligence.mobile.SettingsRoutes

/** Pure same-depth return history; the NavController remains the only active navigation stack. */
internal data class SettingsShortcutHistory(
    val sources: List<String> = emptyList(),
    val targets: List<String> = emptyList(),
) {
    fun open(source: String, target: String): SettingsShortcutHistory =
        if (sources.lastOrNull() == target) pop() else copy(sources = sources + source, targets = targets + target)

    fun sourceFor(target: String): String? = sources.lastOrNull().takeIf { targets.lastOrNull() == target }
    fun pop(): SettingsShortcutHistory = copy(sources = sources.dropLast(1), targets = targets.dropLast(1))
}

internal val ShortcutSaver = listSaver<SettingsShortcutHistory, String>(
    save = { it.sources + it.targets },
    restore = { SettingsShortcutHistory(it.take(it.size / 2), it.drop(it.size / 2)) },
)

/** 同一个导航栈管理窄窗与双栏。跨分类保存子页状态，同级快捷入口保留来源。 */
internal class SettingsRouter(
    private val nav: NavHostController,
    val onBack: () -> Unit,
    private val history: MutableState<SettingsShortcutHistory>,
) {
    fun selectCategory(category: String) {
        if (category == currentRoute()) return
        history.value = SettingsShortcutHistory()
        nav.navigate(category) {
            popUpTo(SettingsRoutes.OVERVIEW) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    private fun showOwner(owner: String?) {
        if (owner == null || owner == SettingsRoutes.OVERVIEW || nav.currentDestination?.route == owner) return
        nav.navigate(owner) {
            launchSingleTop = true
            popUpTo(SettingsRoutes.OVERVIEW)
        }
    }

    fun currentRoute(): String? {
        val destination = nav.currentBackStackEntry ?: return null
        return if (destination.destination.route == SettingsRoutes.CAPABILITY) capabilitySettingsRoute(
            destination.arguments?.getString("pluginId").orEmpty(), destination.arguments?.getString("capability").orEmpty(),
        ) else destination.destination.route
    }
    fun open(requestedRoute: String) {
        val route = canonicalSettingsRoute(requestedRoute)
        if (currentRoute() == route) return
        val current = currentRoute()
        val owner = settingsOwner(route)
        val returningToSource = history.value.sources.lastOrNull() == route
        val fromDetail = current != null && settingsOwner(current) !in setOf(null, SettingsRoutes.OVERVIEW)
        if (fromDetail) {
            // 替换同层入口前保存现场，返回时恢复草稿。
            val updated = history.value.open(current, route)
            history.value = updated
            nav.popBackStack(nav.currentDestination!!.id, inclusive = true, saveState = true)
        }
        showOwner(owner)
        nav.navigate(route) { launchSingleTop = true; restoreState = returningToSource }
    }
    fun back() {
        val stack = history.value
        val source = currentRoute()?.let(stack::sourceFor)
        if (source != null) {
            val updated = stack.pop()
            history.value = updated
            nav.popBackStack()
            showOwner(settingsOwner(source))
            nav.navigate(source) { launchSingleTop = true; restoreState = true }
        } else if (!nav.popBackStack()) onBack()
    }
}
