package com.openandroidintelligence.plugin.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.design.components.PrimaryAction
import com.openandroidintelligence.conversation.theme.Dimensions

/**
 * 宿主注入的动作出口（边界：渲染器自身不得有任何存储/网络副作用）。
 *
 * 每个交互只提交结构化 action ID 与已验证的值（契约 §8:245），
 * 由平台内核在 sink 的实现方再次执行授权检查。
 */
fun interface PluginUiActionSink {
    fun onAction(componentId: String, action: UiActionId, value: PluginUiActionValue)
}

/** 动作载荷的封闭集合：组件种类决定载荷种类，渲染器不做自由文本透传。 */
sealed interface PluginUiActionValue {
    /** toggle 提交的新开关值。 */
    data class ToggleValue(val checked: Boolean) : PluginUiActionValue

    /** select 提交的选项 id。 */
    data class ChoiceValue(val optionId: String) : PluginUiActionValue

    /** permission-request / capability-picker 提交的能力标识。 */
    data class CapabilityValue(val capability: String) : PluginUiActionValue

    /** 无载荷动作（button）。 */
    data object NoneValue : PluginUiActionValue
}

/**
 * 渲染前的最终安全闸（fail closed，契约 §8:247 与 §5:156）。
 *
 * [UiComponent]/[UiContribution] 是公开数据类，可绕过 [DeclarativeUiSchema.parse]
 * 直接构造。渲染器入口因此重新断言：深度/数量上限、动作-组件白名单组合、
 * 文本与能力字段无禁词且不超长。任何违规抛 [UiRejected] 并拒绝整个
 * contribution，绝不降级成文本或忽略。未知组件种类由 sealed 穷尽 when 阻断：
 * 新增组件种类而未同步渲染器时编译期即失败。
 */
object PluginDeclarativeUiPolicy {
    fun validateForRendering(contribution: UiContribution) {
        DeclarativeUiSchema.checkText(contribution.id, "id")
        contribution.title?.let { DeclarativeUiSchema.checkText(it, "title") }
        validateComponent(contribution.root, depth = 1, budget = ComponentBudget())
    }

    private class ComponentBudget {
        private var remaining = DeclarativeUiSchema.MAX_COMPONENTS
        fun take(): Boolean {
            if (remaining <= 0) return false
            remaining--
            return true
        }
    }

    private fun validateComponent(component: UiComponent, depth: Int, budget: ComponentBudget) {
        if (depth > DeclarativeUiSchema.MAX_DEPTH) throw UiRejected("UI_TOO_DEEP")
        if (!budget.take()) throw UiRejected("UI_TOO_MANY_COMPONENTS")

        component.action?.let { action ->
            val kind = kindOf(component)
            if (action !in ALLOWED_ACTIONS.getValue(kind)) {
                throw UiRejected("UI_ACTION_NOT_ALLOWED:${kind.id}:${action.id}")
            }
        }

        when (component) {
            is UiComponent.Section -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                for (child in component.children) validateComponent(child, depth + 1, budget)
            }

            is UiComponent.Text -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                DeclarativeUiSchema.checkText(component.value, "value")
            }

            is UiComponent.Status -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                DeclarativeUiSchema.checkText(component.value, "value")
            }

            is UiComponent.Toggle -> component.label?.let {
                DeclarativeUiSchema.checkText(it, "label")
            }

            is UiComponent.Select -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                DeclarativeUiSchema.checkText(component.value, "value")
                for (option in component.options) {
                    DeclarativeUiSchema.checkText(option.id, "option.id")
                    DeclarativeUiSchema.checkText(option.label, "option.label")
                }
            }

            is UiComponent.Button -> component.label?.let {
                DeclarativeUiSchema.checkText(it, "label")
            }

            is UiComponent.PermissionRequest -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                DeclarativeUiSchema.checkCapability(component.capability)
            }

            is UiComponent.CapabilityPicker -> {
                component.label?.let { DeclarativeUiSchema.checkText(it, "label") }
                DeclarativeUiSchema.checkCapability(component.capability)
            }
        }
    }

    private fun kindOf(component: UiComponent): UiComponentKind = when (component) {
        is UiComponent.Section -> UiComponentKind.SECTION
        is UiComponent.Text -> UiComponentKind.TEXT
        is UiComponent.Status -> UiComponentKind.STATUS
        is UiComponent.Toggle -> UiComponentKind.TOGGLE
        is UiComponent.Select -> UiComponentKind.SELECT
        is UiComponent.Button -> UiComponentKind.BUTTON
        is UiComponent.PermissionRequest -> UiComponentKind.PERMISSION_REQUEST
        is UiComponent.CapabilityPicker -> UiComponentKind.CAPABILITY_PICKER
    }
}

/**
 * 把一个已解析的 [UiContribution] 渲染为 Compose 组件树（宿主唯一入口）。
 * 宿主负责解析、状态回灌（重建 contribution）与动作授权；渲染器无状态。
 */
@Composable
fun PluginDeclarativeUi(
    contribution: UiContribution,
    onAction: PluginUiActionSink,
    modifier: Modifier = Modifier,
) {
    PluginDeclarativeUiPolicy.validateForRendering(contribution)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        contribution.title?.let { title ->
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        RenderComponent(component = contribution.root, onAction = onAction)
    }
}

@Composable
private fun RenderComponent(component: UiComponent, onAction: PluginUiActionSink) {
    when (component) {
        is UiComponent.Section -> RenderSection(component, onAction)
        is UiComponent.Text -> RenderText(component)
        is UiComponent.Status -> RenderStatus(component)
        is UiComponent.Toggle -> RenderToggle(component, onAction)
        is UiComponent.Select -> RenderSelect(component, onAction)
        is UiComponent.Button -> RenderButton(component, onAction)
        is UiComponent.PermissionRequest -> RenderPermissionRequest(component, onAction)
        is UiComponent.CapabilityPicker -> RenderCapabilityPicker(component, onAction)
    }
}

/** section → 分组容器。 */
@Composable
private fun RenderSection(section: UiComponent.Section, onAction: PluginUiActionSink) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Dimensions.SpaceMedium)) {
            section.label?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Dimensions.SpaceTiny),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
                section.children.forEach { child -> RenderComponent(child, onAction) }
            }
        }
    }
}

/** text → 只读文本行。 */
@Composable
private fun RenderText(text: UiComponent.Text) {
    ListItem(
        supportingContent = if (text.label != null) { { Text(text.value) } } else null,
    ) { Text(text.label ?: text.value) }
}

/** status → 状态行；severity 只影响取自 M3 色角色的颜色。 */
@Composable
private fun RenderStatus(status: UiComponent.Status) {
    val valueColor = when (status.severity) {
        UiSeverity.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
        UiSeverity.WARN -> MaterialTheme.colorScheme.tertiary
        UiSeverity.ERROR -> MaterialTheme.colorScheme.error
    }
    ListItem(
        supportingContent = if (status.label != null) { { Text(status.value, color = valueColor) } } else null,
    ) {
        status.label?.let { Text(it) } ?: Text(status.value, color = valueColor)
    }
}

/** 整行与只读开关共享按压反馈，宿主是开关值的唯一来源。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RenderToggle(toggle: UiComponent.Toggle, onAction: PluginUiActionSink) {
    val enabled = toggle.action != null
    val source = remember { MutableInteractionSource() }
    ListItem(
        checked = toggle.value,
        enabled = enabled,
        interactionSource = source,
        modifier = Modifier.semantics { role = Role.Switch },
        onCheckedChange = { checked ->
            toggle.action?.let { onAction.onAction(toggle.id, it, PluginUiActionValue.ToggleValue(checked)) }
        },
        trailingContent = {
            // 波纹交给整行，开关仅接收同一交互源的拇指形变。
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                Switch(checked = toggle.value, enabled = enabled, onCheckedChange = null, interactionSource = source)
            }
        },
    ) { Text(toggle.label ?: toggle.id) }
}

/** select → 单选行组；选中项由宿主回灌的 value 驱动。 */
@Composable
private fun RenderSelect(select: UiComponent.Select, onAction: PluginUiActionSink) {
    Column {
        select.label?.let { label ->
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = Dimensions.SpaceTiny),
            )
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            select.options.forEachIndexed { index, option ->
                val selected = option.id == select.value
                SegmentedListItem(
                    selected = selected,
                    enabled = select.action != null,
                    shapes = ListItemDefaults.segmentedShapes(index, select.options.size),
                    modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget),
                    leadingContent = {
                        RadioButton(selected = selected, onClick = null, enabled = select.action != null)
                    },
                    onClick = {
                        select.action?.let { action ->
                            onAction.onAction(select.id, action, PluginUiActionValue.ChoiceValue(option.id))
                        }
                    },
                ) { Text(option.label) }
            }
        }
    }
}

/** 只执行贡献树显式声明并已通过白名单检查的动作。 */
@Composable
private fun RenderButton(button: UiComponent.Button, onAction: PluginUiActionSink) {
    PrimaryAction(
        enabled = button.action != null,
        onClick = {
            button.action?.let { onAction.onAction(button.id, it, PluginUiActionValue.NoneValue) }
        },
    ) { Text(button.label ?: button.id) }
}

@Composable
private fun RenderPermissionRequest(request: UiComponent.PermissionRequest, onAction: PluginUiActionSink) {
    CapabilityAction(request, request.capability, onAction)
}

@Composable
private fun RenderCapabilityPicker(picker: UiComponent.CapabilityPicker, onAction: PluginUiActionSink) {
    CapabilityAction(picker, picker.capability, onAction)
}

@Composable
private fun CapabilityAction(component: UiComponent, capability: String, sink: PluginUiActionSink) {
    ListItem(
        enabled = component.action != null,
        modifier = Modifier.semantics { role = Role.Button },
        supportingContent = { Text(capability) },
        onClick = {
            component.action?.let { sink.onAction(component.id, it, PluginUiActionValue.CapabilityValue(capability)) }
        },
    ) { Text(component.label ?: component.id) }
}
