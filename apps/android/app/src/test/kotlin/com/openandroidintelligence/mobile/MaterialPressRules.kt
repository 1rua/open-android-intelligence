package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression

internal fun findPressScales(source: MaterialSourceFile): List<MaterialViolation> =
    source.calls.filter { source.callName(it) in SCALES }.mapNotNull { transform ->
        val values = source.scaleValues(transform)
        val pressed = values.firstOrNull { source.usesPressInput(it) } ?: return@mapNotNull null
        source.finding("PRESS_SCALE", transform, "${transform.calleeExpression?.text}(${pressed.text})")
    }

private fun MaterialSourceFile.scaleValues(call: KtCallExpression): List<KtExpression> {
    val assignments = call.lambdaArguments.flatMap { it.elements<KtBinaryExpression>() }.filter {
        it.operationToken == KtTokens.EQ && nameOf(it.left) in SCALE_AXES
    }.mapNotNull { it.right }
    val named = SCALE_AXES.mapNotNull(call::namedArgument)
    val positional = if (callName(call) == "scale") listOfNotNull(call.positionalArgument(0), call.positionalArgument(1))
        else emptyList()
    return assignments + named + positional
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
        references(color) { pressed ->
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

private fun KtCallExpression.modifierChain(): List<KtCallExpression> =
    generateSequence(qualifier()) { (it as? KtQualifiedExpression)?.receiverExpression }
        .mapNotNull { (it as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression }.toList()

private fun MaterialSourceFile.interactionOrigin(expression: KtExpression?): Any? {
    val reference = expression as? KtNameReferenceExpression ?: return expression?.text
    val declaration = declarationOf(reference) ?: return reference.getReferencedName()
    val alias = initializerOf(reference) as? KtNameReferenceExpression
    return if (alias == null) declaration else interactionOrigin(alias)
}

private val SCALES = setOf("scale", "graphicsLayer")
private val SCALE_AXES = setOf("scaleX", "scaleY")
private val PRESS_NAMES = setOf("pressed", "isPressed", "pressScale", "pressedScale", "PressScaleCompact", "PressScaleDefault")
private val CONTROL_COLORS = setOf("color", "colors", "containerColor", "backgroundColor")
private val RIPPLE_CONTROLS = CLICK_MODIFIERS + setOf("Surface", "Card", "OutlinedCard", "ElevatedCard", "Button", "IconButton")
