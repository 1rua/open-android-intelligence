package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression

internal fun findRawMotionPreferences(source: MaterialSourceFile): List<MaterialViolation> =
    source.qualified.filter { read ->
        source.nameOf(read.selectorExpression) == "reduceMotion" &&
            source.isMotionPolicy(read.receiverExpression, mutableSetOf())
    }.map { source.finding("RAW_MOTION_PREFERENCE", it) }

private fun MaterialSourceFile.isMotionPolicy(expression: KtExpression, seen: MutableSet<KtExpression>): Boolean {
    if (!seen.add(expression)) return false
    return when (expression) {
        is KtQualifiedExpression -> isQualifiedPolicy(expression, seen)
        is KtCallExpression -> callsMotionPolicy(expression)
        is KtNameReferenceExpression -> {
            val type = declarationOf(expression)?.typeReference?.text
            isMotionPolicyType(type) || initializerOf(expression)?.let { isMotionPolicy(it, seen) } == true
        }
        is KtBinaryExpressionWithTypeRHS -> isMotionPolicyType(expression.right?.text)
        is KtThisExpression -> isMotionPolicyType(
            expression.ancestors().filterIsInstance<KtNamedFunction>().firstOrNull()?.receiverTypeReference?.text,
        )
        else -> false
    }
}

private fun MaterialSourceFile.isQualifiedPolicy(expression: KtQualifiedExpression, seen: MutableSet<KtExpression>): Boolean {
    val selector = expression.selectorExpression ?: return false
    if (nameOf(selector) == "current") {
        return canonical(expression.receiverExpression.text.substringAfterLast('.')) == "LocalMotionPolicy"
    }
    return selector is KtCallExpression && isMotionPolicy(selector, seen)
}

private fun MaterialSourceFile.callsMotionPolicy(call: KtCallExpression): Boolean {
    if (callName(call) in POLICY_FACTORIES) return true
    val name = call.calleeExpression as? KtNameReferenceExpression ?: return false
    return isMotionPolicyType((declarationOf(name) as? KtNamedFunction)?.typeReference?.text)
}

private fun MaterialSourceFile.isMotionPolicyType(type: String?): Boolean =
    type != null && canonical(type.trimEnd('?').substringAfterLast('.')) == "MotionPolicy"

private val POLICY_FACTORIES = setOf("MotionPolicy", "rememberSystemMotionPolicy")
