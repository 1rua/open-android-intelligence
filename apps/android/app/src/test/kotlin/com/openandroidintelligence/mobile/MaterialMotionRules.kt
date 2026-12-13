package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentName

internal fun findRawMotionPreferences(source: MaterialSourceFile): List<MaterialViolation> =
    source.file.elements<KtNameReferenceExpression>().filter { it.getReferencedName() == "reduceMotion" }
        .mapNotNull { source.rawMotionRead(it) }.map { source.finding("RAW_MOTION_PREFERENCE", it) }

private fun MaterialSourceFile.rawMotionRead(read: KtNameReferenceExpression): KtExpression? {
    val qualified = read.parent as? KtQualifiedExpression
    if (qualified?.selectorExpression == read) {
        return qualified.takeIf { isMotionPolicy(it.receiverExpression, mutableSetOf()) }
    }
    // 命名参数和局部变量可用于保存用户偏好，不能当成策略属性。
    if (read.parent is KtValueArgumentName || declarationOf(read) != null) return null
    val receiver = scopeReceiver(read) ?: return null
    return read.takeIf { isMotionPolicy(receiver, mutableSetOf()) }
}

private fun MaterialSourceFile.isMotionPolicy(value: KtExpression?, seen: MutableSet<KtExpression>): Boolean {
    val expression = KtPsiUtil.deparenthesize(value) ?: return false
    if (!seen.add(expression)) return false
    return when (expression) {
        is KtQualifiedExpression -> isQualifiedPolicy(expression, seen)
        is KtCallExpression -> callsMotionPolicy(expression)
        is KtNameReferenceExpression -> isPolicyReference(expression, seen)
        is KtBinaryExpressionWithTypeRHS -> isMotionPolicyType(expression.right?.text)
        is KtThisExpression -> isPolicyReceiver(expression, seen)
        else -> false
    }
}

private fun MaterialSourceFile.isPolicyReceiver(expression: KtThisExpression, seen: MutableSet<KtExpression>): Boolean {
    scopeReceiver(expression)?.let { return isMotionPolicy(it, seen) }
    val extension = expression.ancestors().filterIsInstance<KtNamedFunction>().firstOrNull()
    return isMotionPolicyType(extension?.receiverTypeReference?.text)
}

private fun MaterialSourceFile.isPolicyReference(
    reference: KtNameReferenceExpression, seen: MutableSet<KtExpression>,
): Boolean {
    val declaration = declarationOf(reference)
    if (isMotionPolicyType(declaration?.typeReference?.text)) return true
    initializerOf(reference)?.let { return isMotionPolicy(it, seen) }
    val scope = when {
        declaration is KtParameter -> declaration.ownerFunction as? KtFunctionLiteral
        declaration == null && reference.getReferencedName() == "it" ->
            reference.ancestors().filterIsInstance<KtFunctionLiteral>().firstOrNull()
                ?.takeUnless { it.hasParameterSpecification() }
        else -> null
    }
    val call = (scope?.parent as? KtLambdaExpression)?.scopeCall() ?: return false
    return callName(call) in PARAMETER_SCOPES && isMotionPolicy(call.qualifier(), seen)
}

private fun MaterialSourceFile.scopeReceiver(expression: KtExpression): KtExpression? =
    expression.ancestors().filterIsInstance<KtLambdaExpression>().mapNotNull { lambda ->
        val call = lambda.scopeCall() ?: return@mapNotNull null
        when (callName(call)) {
            "with" -> call.namedArgument("receiver") ?: call.positionalArgument(0)
            "run", "apply" -> call.qualifier()
            else -> null
        }
    }.firstOrNull()

private fun KtLambdaExpression.scopeCall(): KtCallExpression? =
    if (parent is KtValueArgument) ancestors().filterIsInstance<KtCallExpression>().firstOrNull() else null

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
private val PARAMETER_SCOPES = setOf("let", "also", "takeIf", "takeUnless")
