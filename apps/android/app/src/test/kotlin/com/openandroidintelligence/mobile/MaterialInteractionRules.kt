package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtWhenExpression

internal fun findHandDrawnControls(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in LAYOUTS }.mapNotNull { layout ->
        val modifier = layout.namedArgument("modifier") ?: layout.positionalArgument(0) ?: return@mapNotNull null
        val modifiers = source.modifierCalls(modifier)
        val action = source.modifierAction(modifiers) ?: return@mapNotNull null
        if (!source.buildsControlFromLayout(layout, modifiers, action)) return@mapNotNull null
        source.finding("HAND_DRAWN_CONTROL", layout, action.summary())
    }

private fun MaterialSourceFile.modifierCalls(modifier: KtExpression): List<KtCallExpression> {
    // 合并 then 中的修饰符和接收者引用，避免把子控件的内容当成外层操作。
    val calls = mutableListOf<KtCallExpression>()
    val visited = mutableSetOf<KtExpression>()
    fun collect(expression: KtExpression?) {
        val current = KtPsiUtil.deparenthesize(expression) ?: return
        if (current is KtLambdaExpression || !visited.add(current)) return
        val chain = current.elements<KtCallExpression>()
        calls.addAll(chain)
        chain.filter { callName(it) == "then" }.forEach { collect(it.positionalArgument(0)) }
        val receiver = generateSequence(current) { (it as? KtQualifiedExpression)?.receiverExpression }.last()
        if (receiver is KtNameReferenceExpression) collect(initializerOf(receiver))
    }
    collect(modifier)
    return calls
}

private fun MaterialSourceFile.modifierAction(calls: List<KtCallExpression>): KtCallExpression? {
    return calls.firstOrNull { callName(it) in CLICK_MODIFIERS } ?: calls.firstOrNull {
        callName(it) == "detectTapGestures" && it.namedArgument("onTap") != null
    }
}

private fun MaterialSourceFile.buildsControlFromLayout(
    layout: KtCallExpression, calls: List<KtCallExpression>, action: KtCallExpression,
): Boolean {
    val role = (action.namedArgument("role") as? KtQualifiedExpression)?.selectorExpression
    if (nameOf(role) in CONTROL_ROLES) return true
    val modifiers = calls.map(::callName)
    if (modifiers.any { it in SHAPE_MODIFIERS } && modifiers.any { it in CONTAINER_STYLE }) return true
    val content = lambdaArgument(layout, "content") ?: return false
    return content.elements<KtCallExpression>().any { callName(it) in CONTROL_CONTENT }
}

internal fun findMissingIndications(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in CLICK_MODIFIERS }.mapNotNull { click ->
        val indication = source.indicationOf(click) ?: return@mapNotNull null
        if (!source.canBeNull(indication) || source.isDismissScrim(click)) return@mapNotNull null
        val action = click.calleeExpression ?: return@mapNotNull null
        source.finding("MISSING_INDICATION", action, click.summary())
    }

internal fun MaterialSourceFile.indicationOf(click: KtCallExpression): KtExpression? {
    click.namedArgument("indication")?.let { return it }
    val sourcePosition = interactionSourcePosition(callName(click)) ?: return null
    val interactionSource = click.positionalArgument(sourcePosition) ?: return null
    if (!isInteractionSource(interactionSource)) return null
    return click.positionalArgument(sourcePosition + 1)
}

internal fun MaterialSourceFile.interactionSourceOf(click: KtCallExpression): KtExpression? {
    click.namedArgument("interactionSource")?.let { return it }
    val position = interactionSourcePosition(callName(click)) ?: return null
    return click.positionalArgument(position)?.takeIf(::isInteractionSource)
}

private fun interactionSourcePosition(name: String): Int? = when (name) {
    "clickable", "combinedClickable", "bouncyClickable" -> 0
    "toggleable", "triStateToggleable", "selectable" -> 1
    else -> null
}

internal fun MaterialSourceFile.isInteractionSource(expression: KtExpression): Boolean {
    if (isNull(expression)) return true
    val reference = expression as? KtNameReferenceExpression
    val type = reference?.let(::declarationOf)?.typeReference?.text.orEmpty()
    if (canonical(type.trimEnd('?')).endsWith("InteractionSource")) return true
    if (type.isNotEmpty()) return false
    return references(expression) { it is KtCallExpression && callName(it).endsWith("InteractionSource") }
}

internal fun MaterialSourceFile.isNull(expression: KtExpression): Boolean =
    isNull(expression, mutableSetOf(), allowSomeBranches = false)

private fun MaterialSourceFile.canBeNull(expression: KtExpression): Boolean =
    isNull(expression, mutableSetOf(), allowSomeBranches = true)

private fun MaterialSourceFile.isNull(
    expression: KtExpression?, visited: MutableSet<KtExpression>, allowSomeBranches: Boolean,
): Boolean {
    val current = KtPsiUtil.deparenthesize(expression) ?: return false
    if (!visited.add(current)) return false
    return when (current) {
        is KtConstantExpression -> current.text == "null"
        is KtNameReferenceExpression -> isNull(initializerOf(current), visited, allowSomeBranches)
        is KtBlockExpression -> isNull(current.statements.lastOrNull(), visited, allowSomeBranches)
        is KtIfExpression, is KtWhenExpression -> allowSomeBranches && current.branches().any {
            isNull(it, visited, allowSomeBranches)
        }
        else -> false
    }
}

private fun KtExpression.branches(): List<KtExpression> = when (this) {
    is KtIfExpression -> listOfNotNull(then, `else`)
    is KtWhenExpression -> entries.mapNotNull { it.expression }
    else -> emptyList()
}

private fun MaterialSourceFile.isDismissScrim(click: KtCallExpression): Boolean {
    if (callName(click) != "clickable" || click.namedArgument("onClickLabel") == null) return false
    val modifiers = click.modifierChain()
    if (modifiers.none { callName(it) == "fillMaxSize" }) return false
    return modifiers.filter { callName(it) == "background" }.any { background ->
        val color = background.namedArgument("color") ?: background.positionalArgument(0)
        references(color) {
            it is KtQualifiedExpression && nameOf(it.selectorExpression) == "scrim" &&
                it.receiverExpression.text == "MaterialTheme.colorScheme"
        }
    }
}

internal fun KtCallExpression.modifierChain(): List<KtCallExpression> =
    generateSequence(qualifier()) { (it as? KtQualifiedExpression)?.receiverExpression }
        .mapNotNull { (it as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression }.toList()

/** Kotlin 允许把末尾的代码块放在括号内、括号外或命名参数里，也可以先保存在局部变量中。 */
internal fun MaterialSourceFile.lambdaArgument(call: KtCallExpression, name: String): KtLambdaExpression? {
    val argument = call.namedArgument(name) ?: call.positionalArgument(call.valueArguments.lastIndex)
    val visited = mutableSetOf<KtExpression>()
    var value = KtPsiUtil.deparenthesize(argument)
    while (value is KtNameReferenceExpression && visited.add(value)) {
        value = KtPsiUtil.deparenthesize(initializerOf(value))
    }
    return value as? KtLambdaExpression
}

internal fun KtCallExpression.positionalArgument(index: Int): KtExpression? =
    valueArguments.getOrNull(index)?.takeIf { it.argumentName() == null }?.getArgumentExpression()

internal val CLICK_MODIFIERS = setOf(
    "clickable", "combinedClickable", "bouncyClickable", "selectable", "toggleable", "triStateToggleable",
)
private val LAYOUTS = setOf("Box", "BoxWithConstraints", "Row", "Column", "FlowRow", "FlowColumn", "Surface")
private val CONTROL_ROLES = setOf("Button", "Tab", "Checkbox", "RadioButton", "Switch", "DropdownList")
private val SHAPE_MODIFIERS = setOf("clip", "clipToBounds")
private val CONTAINER_STYLE = setOf("background", "border")
private val CONTROL_CONTENT = setOf("Text", "Icon")
