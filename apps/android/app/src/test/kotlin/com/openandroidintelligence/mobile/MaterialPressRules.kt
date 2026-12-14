package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression

internal fun findPressScales(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in SCALES }.mapNotNull { transform ->
        val values = source.scaleValues(transform)
        val pressed = values.firstOrNull { source.usesPressInput(it) } ?: return@mapNotNull null
        source.finding("PRESS_SCALE", transform, "${transform.calleeExpression?.text}(${pressed.text})")
    }

private fun MaterialSourceFile.scaleValues(call: KtCallExpression): List<KtExpression> {
    // 只追踪缩放赋值本身及控制它的条件，忽略同级透明度和旋转效果。
    val block = lambdaArgument(call, "block")
    if (block != null) return block.elements<KtBinaryExpression>().filter {
        it.operationToken == KtTokens.EQ && isLayerScale(it.left)
    }.flatMap { it.scaleInputs(block) }
    val named = SCALE_AXES.mapNotNull(call::namedArgument)
    // scale 和 graphicsLayer 的前两个位置参数都可以表达两个轴的缩放。
    val factors = listOfNotNull(call.namedArgument("scale"), call.positionalArgument(0), call.positionalArgument(1))
    return named + factors
}

private fun KtBinaryExpression.scaleInputs(block: KtLambdaExpression): List<KtExpression> = buildList {
    right?.let(::add)
    for (ancestor in ancestors().takeWhile { it != block }) {
        when (ancestor) {
            is KtIfExpression -> ancestor.condition?.let(::add)
            is KtWhenEntry -> addAll(ancestor.branchConditions())
        }
    }
}

/** 进入某个分支要求前面的条件都未命中，后续条件与本次赋值无关。 */
private fun KtWhenEntry.branchConditions(): List<KtExpression> = buildList {
    val expression = parent as? KtWhenExpression ?: return@buildList
    expression.subjectExpression?.let(::add)
    for (entry in expression.entries) {
        entry.conditions.filterIsInstance<KtWhenConditionWithExpression>().mapNotNullTo(this) { it.expression }
        entry.guard?.getExpression()?.let(::add)
        if (entry == this@branchConditions) break
    }
}

private fun MaterialSourceFile.isLayerScale(target: KtExpression?): Boolean = when (target) {
    is KtQualifiedExpression -> target.receiverExpression is KtThisExpression && nameOf(target.selectorExpression) in SCALE_AXES
    else -> nameOf(target) in SCALE_AXES
}

private fun MaterialSourceFile.usesPressInput(expression: KtExpression): Boolean =
    references(expression) { candidate ->
        when (candidate) {
            is KtCallExpression -> callName(candidate) == "collectIsPressedAsState"
            is KtNameReferenceExpression -> candidate.getReferencedName() in PRESS_NAMES
            else -> false
        }
    }

internal fun findDuplicatePressFeedback(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in RIPPLE_CONTROLS }.mapNotNull { click ->
        val color = source.duplicatePressColor(click) ?: return@mapNotNull null
        source.finding("DOUBLE_PRESS_FEEDBACK", click, "${click.calleeExpression?.text}(${color.text})")
    }

private fun MaterialSourceFile.duplicatePressColor(click: KtCallExpression): KtExpression? {
    val interaction = interactionSourceOf(click) ?: return null
    val explicitIndication = indicationOf(click)
    if (explicitIndication != null && isNull(explicitIndication)) return null
    if (callName(click) !in CLICK_MODIFIERS) {
        val onClick = click.namedArgument("onClick") ?: return null
        if (isNull(onClick)) return null
    }
    return colorArguments(click).firstOrNull { color ->
        references(color, followPropertyReceivers = false) { pressed ->
            pressed is KtCallExpression && callName(pressed) == "collectIsPressedAsState" &&
                interactionOrigin(pressed.qualifier()) == interactionOrigin(interaction)
        }
    }
}

private fun MaterialSourceFile.colorArguments(click: KtCallExpression): List<KtExpression> {
    val named = CONTROL_COLORS.mapNotNull(click::namedArgument)
    val backgrounds = click.modifierChain().filter { callName(it) == "background" }
        .mapNotNull { it.namedArgument("color") ?: it.positionalArgument(0) }
    return named + backgrounds
}

private fun MaterialSourceFile.interactionOrigin(expression: KtExpression?): Any? {
    val reference = expression as? KtNameReferenceExpression ?: return expression?.text
    val declaration = declarationOf(reference) ?: return reference.getReferencedName()
    val alias = initializerOf(reference) as? KtNameReferenceExpression
    return if (alias == null) declaration else interactionOrigin(alias)
}

internal fun findDelayedPressFeedback(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in DELAYS }.mapNotNull { delay ->
        val statement = if (delay.qualifier()?.text == "kotlinx.coroutines") delay.parent else delay
        val block = statement.parent as? KtBlockExpression ?: return@mapNotNull null
        val visited = mutableSetOf<PsiElement>()
        val emission = block.statements.asSequence().dropWhile { it != statement }.drop(1)
            .firstNotNullOfOrNull { source.pressEmission(it, visited) } ?: return@mapNotNull null
        source.finding("DELAYED_PRESS_FEEDBACK", delay, "${delay.summary()} -> ${emission.summary()}")
    }

private fun MaterialSourceFile.pressEmission(element: PsiElement, visited: MutableSet<PsiElement>): KtCallExpression? {
    // 跳过独立回调和未调用的局部函数，只沿延时后的实际调用查找交互事件。
    if (!visited.add(element) || element is KtNamedFunction || element is KtLambdaExpression) return null
    if (element is KtCallExpression) {
        if (isPressEmission(element)) return element
        val body = calledFunctionBody(element)
        if (body != null) pressEmission(body, visited)?.let { return it }
    }
    return element.children.firstNotNullOfOrNull { pressEmission(it, visited) }
}

private fun MaterialSourceFile.calledFunctionBody(call: KtCallExpression): KtExpression? {
    if (call.qualifier() != null) return null
    val name = call.calleeExpression as? KtNameReferenceExpression ?: return null
    return (declarationOf(name) as? KtNamedFunction)?.bodyExpression
}

private fun MaterialSourceFile.isPressEmission(call: KtCallExpression): Boolean {
    if (callName(call) !in EMISSIONS || !isInteractionSource(call.qualifier() ?: return false)) return false
    val event = call.namedArgument("interaction") ?: call.positionalArgument(0)
    return references(event) { candidate ->
        when (candidate) {
            is KtCallExpression -> callName(candidate) in PRESS_EVENTS &&
                canonical(candidate.qualifier()?.text.orEmpty().substringAfterLast('.')) == "PressInteraction"
            is KtNameReferenceExpression -> isPressType(declarationOf(candidate)?.typeReference?.text) ||
                isPressBranch(candidate)
            else -> false
        }
    }
}

private fun MaterialSourceFile.isPressBranch(reference: KtNameReferenceExpression): Boolean =
    reference.ancestors().filterIsInstance<KtWhenEntry>().any { branch ->
        val subject = (branch.parent as? KtWhenExpression)?.subjectExpression
        subject?.text == reference.text && branch.conditions.filterIsInstance<KtWhenConditionIsPattern>().any {
            !it.isNegated && isPressType(it.typeReference?.text)
        }
    }

private fun MaterialSourceFile.isPressType(type: String?): Boolean {
    val name = type?.trimEnd('?') ?: return false
    val owner = name.substringBeforeLast('.').substringAfterLast('.')
    return canonical(owner) == "PressInteraction" && name.substringAfterLast('.') in PRESS_EVENTS
}

private val DELAYS = setOf("delay", "kotlinx.coroutines.delay")
private val EMISSIONS = setOf("emit", "tryEmit")
private val PRESS_EVENTS = setOf("Press", "Release", "Cancel")
private val SCALES = setOf("scale", "graphicsLayer")
private val SCALE_AXES = setOf("scaleX", "scaleY")
private val PRESS_NAMES = setOf("pressed", "isPressed", "pressScale", "pressedScale", "PressScaleCompact", "PressScaleDefault")
private val CONTROL_COLORS = setOf("color", "colors", "containerColor", "backgroundColor")
private val RIPPLE_CONTROLS = CLICK_MODIFIERS + setOf("Surface", "Card", "OutlinedCard", "ElevatedCard", "Button", "IconButton")
