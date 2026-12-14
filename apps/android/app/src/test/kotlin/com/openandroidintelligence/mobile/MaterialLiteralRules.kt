package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtPsiUtil

internal fun findLiteralColors(source: MaterialSourceFile): List<MaterialViolation> {
    val constructors = source.calls.filter { literalColorArgument(source, it) != null && !source.isGeneratedPalette(it) }.map { call ->
        source.finding("HARDCODED_COLOR", call.calleeExpression ?: call, call.summary())
    }
    val constants = source.qualified.filter { expression ->
        source.isColorType(expression.receiverExpression) && source.nameOf(expression.selectorExpression) in CONCRETE_COLORS
    }.map { source.finding("HARDCODED_COLOR", it) }
    val native = source.file.elements<KtConstantExpression>().filter { literal ->
        source.isNativeColorRole(literal)
    }.map { source.finding("HARDCODED_COLOR", it) }
    return constructors + constants + native
}

// 生成文件还须通过官方 HCT 生成器的逐字校验。这里仅放行其顶层种子和角色。
private fun MaterialSourceFile.isGeneratedPalette(color: KtCallExpression): Boolean {
    if (path != GENERATED_PALETTE || callName(color) != "Color") return false
    val seed = color.parent as? KtProperty
    if (seed != null) return seed.isTopLevel && !seed.isVar && seed.name in setOf("SuccessSeed", "WarningSeed")
    return isSchemeRole(color.parent as? KtValueArgument ?: return false)
}

private fun MaterialSourceFile.isSchemeRole(role: KtValueArgument): Boolean {
    val scheme = role.parent.parent as? KtCallExpression ?: return false
    val owner = scheme.parent as? KtProperty ?: return false
    return callName(scheme) == "ColorScheme" && owner.isTopLevel && !owner.isVar &&
        PALETTE_NAME.matches(owner.name.orEmpty()) && role.argumentName() != null
}

private fun MaterialSourceFile.isColorType(expression: KtExpression?): Boolean =
    canonical(expression?.text.orEmpty().substringAfterLast('.')) == "Color" &&
        (expression !is KtQualifiedExpression || isUiQualifier(expression.receiverExpression))

private fun MaterialSourceFile.isNativeColorRole(literal: KtConstantExpression): Boolean {
    val argb = ARGB.matches(literal.text)
    for (parent in literal.ancestors()) {
        when (parent) {
            is KtBinaryExpression -> return argb && parent.operationToken == KtTokens.EQ && isColorRole(nameOf(parent.left))
            is KtValueArgument -> return isNativeColorArgument(parent, argb)
            is KtProperty -> return argb && isColorRole(parent.name.orEmpty())
            is KtCallExpression -> if (callName(parent) !in setOf("toInt", "toLong")) return false
        }
    }
    return false
}

private fun MaterialSourceFile.isNativeColorArgument(argument: KtValueArgument, argb: Boolean): Boolean {
    if (argb && isColorRole(argument.argumentName().orEmpty())) return true
    // 悬浮层构造参数均为颜色，仅在该调用内检查位置参数和 primary 等通用名称。
    val call = argument.parent.parent as? KtCallExpression ?: return false
    return callName(call) == "PhoneControlOverlayColors" && isUiQualifier(call.qualifier()) &&
        (argb || argument.getArgumentExpression()?.isNumericColorLiteral() == true)
}

private fun isColorRole(name: String) = name.endsWith("Color", ignoreCase = true) ||
    name in NATIVE_COLOR_ROLES

internal fun findLiteralTypographyAndMotion(source: MaterialSourceFile): List<MaterialViolation> {
    val fonts = source.qualified.filter {
        source.nameOf(it.selectorExpression) == "sp" && it.receiverExpression.isNumber() &&
            !source.isThemeTypographyToken(it)
    }.map { source.finding("HARDCODED_FONT_SIZE", it) }
    val motion = source.calls.filter {
        source.callName(it) in MOTION_FACTORIES && source.isUiQualifier(it.qualifier()) && !source.isReducedFade(it)
    }.map { source.finding("HARDCODED_MOTION", it) }
    val elevations = source.calls.mapNotNull { call ->
        call.namedArgument("tonalElevation")?.let { source.finding("TONAL_ELEVATION", it) }
    }
    return fonts + motion + elevations
}

// DESIGN §2.4 要求减少动态时只保留 short3 线性淡化。页面不得另设时长或曲线。
private fun MaterialSourceFile.isReducedFade(call: KtCallExpression): Boolean {
    if (path != "design-system/src/main/kotlin/com/openandroidintelligence/conversation/motion/MotionSpecs.kt") return false
    val function = call.parent as? org.jetbrains.kotlin.psi.KtNamedFunction ?: return false
    return function.name == "reducedFade" && callName(call) == "TweenSpec" &&
        call.namedArgument("durationMillis")?.text == "ReducedMotionCrossfadeDuration" &&
        call.namedArgument("easing")?.text == "LinearEasing" && call.valueArguments.size == 2
}

private fun MaterialSourceFile.isThemeTypographyToken(size: KtQualifiedExpression): Boolean {
    if (path.substringBefore('/') !in THEME_MODULES || !path.substringBeforeLast('/').endsWith("/theme")) return false
    val argument = size.parent as? KtValueArgument ?: return false
    if (argument.argumentName() !in TEXT_METRICS) return false
    val style = argument.parent.parent as? KtCallExpression ?: return false
    if (callName(style) == "copy" && argument.argumentName() == "lineHeight") {
        return isBodyLeading(style)
    }
    if (callName(style) != "TextStyle") return false
    // 仅认可直接声明的主题样式，组件、局部变量和同文件的其他规则仍须检查。
    return isAppTypographyStyle(style) || isAppTextStylesMember(style)
}

private fun MaterialSourceFile.isBodyLeading(style: KtCallExpression): Boolean {
    val copy = style.parent as? KtQualifiedExpression ?: return false
    val slot = copy.parent as? KtValueArgument ?: return false
    val holder = slot.parent.parent as? KtCallExpression ?: return false
    if (slot.argumentName() !in setOf("bodyLarge", "bodyMedium", "bodySmall")) return false
    return holder.qualifier()?.text == "systemType" && isAppTypographyCopy(holder)
}

private fun MaterialSourceFile.isAppTypographyCopy(holder: KtCallExpression): Boolean {
    val owner = holder.parent.parent as? KtProperty ?: return false
    return callName(holder) == "copy" && owner.name == "AppTypography" && owner.isTopLevel && !owner.isVar
}

private fun MaterialSourceFile.isAppTypographyStyle(style: KtCallExpression): Boolean {
    val slot = style.parent as? KtValueArgument ?: return false
    val typography = slot.parent.parent as? KtCallExpression ?: return false
    val token = typography.parent as? KtProperty ?: return false
    return callName(typography) == "Typography" && token.isTopLevel && !token.isVar && token.name == "AppTypography"
}

private fun MaterialSourceFile.isAppTextStylesMember(style: KtCallExpression): Boolean {
    val token = style.parent as? KtProperty ?: return false
    val styles = token.parent.parent as? KtObjectDeclaration ?: return false
    return !token.isVar && styles.parent == file && styles.name == "AppTextStyles"
}

internal fun findLegacyComponents(source: MaterialSourceFile): List<MaterialViolation> {
    val names = source.file.elements<KtSimpleNameExpression>().filter { expression ->
        val import = expression.ancestors().any { it is KtImportDirective }
        !import && isLegacyComponent(source.nameOf(expression))
    }
    val uses = names.map { source.finding("LEGACY_COMPONENT", it, it.callsiteSnippet()) }
    val declarations = source.declarations.mapNotNull { declaration ->
        val identifier = declaration.nameIdentifier ?: return@mapNotNull null
        identifier.takeIf { isLegacyComponent(it.text) }
    }.map { source.finding("LEGACY_COMPONENT", it) }
    val composed = source.calls.filter { source.callName(it) == "composed" }
        .map { source.finding("COMPOSED_MODIFIER", it.calleeExpression ?: it) }
    return uses + declarations + composed
}

private fun isLegacyComponent(name: String): Boolean = name in LEGACY_COMPONENTS || name.startsWith("M3Morphing")

private fun KtSimpleNameExpression.callsiteSnippet(): String {
    val call = parent as? KtCallExpression ?: return text
    return if (call.calleeExpression == this) call.summary() else text
}

private fun literalColorArgument(source: MaterialSourceFile, call: KtCallExpression): KtExpression? {
    val name = source.callName(call)
    val receiver = call.qualifier()
    return when {
        name == "Color" && source.isUiQualifier(receiver) || name in NATIVE_COLOR_FACTORIES ->
            call.valueArguments.mapNotNull { it.getArgumentExpression() }.firstOrNull { it.isNumericColorLiteral() }
        source.isColorType(receiver) &&
            name in setOf("rgb", "argb", "parseColor", "valueOf") ->
            call.valueArguments.mapNotNull { it.getArgumentExpression() }.firstOrNull { it.isColorLiteral() }
        else -> null
    }
}

private fun KtExpression.isNumericColorLiteral(): Boolean {
    if (isNumber()) return true
    val converted = KtPsiUtil.deparenthesize(this) as? KtQualifiedExpression ?: return false
    val conversion = converted.selectorExpression as? KtCallExpression ?: return false
    return conversion.calleeExpression?.text in INTEGER_CONVERSIONS &&
        conversion.valueArguments.isEmpty() && converted.receiverExpression.isNumber()
}

private fun KtExpression.isColorLiteral() = isNumber() ||
    this is KtStringTemplateExpression && !hasInterpolation()

internal fun KtExpression?.isNumber(): Boolean = when (val expression = KtPsiUtil.deparenthesize(this)) {
    is KtConstantExpression -> expression.node.elementType in setOf(KtNodeTypes.INTEGER_CONSTANT, KtNodeTypes.FLOAT_CONSTANT)
    is KtUnaryExpression -> expression.operationToken in setOf(KtTokens.PLUS, KtTokens.MINUS) &&
        expression.baseExpression is KtConstantExpression
    else -> false
}

internal fun MaterialSourceFile.callName(call: KtCallExpression): String =
    nameOf(call.calleeExpression)

internal fun KtCallExpression.qualifier(): KtExpression? =
    (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this }?.receiverExpression

internal fun MaterialSourceFile.isUiQualifier(receiver: KtExpression?): Boolean {
    val prefix = receiver?.text ?: return true
    return prefix.startsWith("androidx.compose.") || prefix == "android.graphics" ||
        prefix.startsWith("com.openandroidintelligence.")
}

internal fun KtCallExpression.namedArgument(name: String): KtExpression? =
    valueArguments.firstOrNull { it.argumentName() == name }?.getArgumentExpression()

internal fun KtValueArgument.argumentName(): String? = getArgumentName()?.asName?.asString()

internal fun KtCallExpression.summary(): String =
    calleeExpression?.text.orEmpty() + typeArgumentList?.text.orEmpty() + valueArgumentList?.text.orEmpty()

internal fun PsiElement.ancestors(): Sequence<PsiElement> = generateSequence(parent) { it.parent }

private val THEME_MODULES = setOf("conversation-ui", "design-system")
private val TEXT_METRICS = setOf("fontSize", "lineHeight", "letterSpacing")
private val MOTION_FACTORIES = setOf("tween", "TweenSpec", "keyframes", "KeyframesSpec", "keyframesWithSpline", "KeyframesWithSplineSpec")
private val ARGB = Regex("""0[xX](?:[0-9a-fA-F]_*){8}[uUlL]*""")
private val INTEGER_CONVERSIONS = setOf("toInt", "toLong")
private val NATIVE_COLOR_FACTORIES = setOf(
    "setBackgroundColor", "setTextColor", "setColor", "android.graphics.drawable.ColorDrawable",
)
private val NATIVE_COLOR_ROLES = setOf("errorContainer", "onErrorContainer")
private val CONCRETE_COLORS = setOf(
    "Black", "DarkGray", "Gray", "LightGray", "White", "Red", "Green", "Blue", "Yellow", "Cyan", "Magenta",
).flatMap { listOf(it, it.uppercase()) }.toSet() + setOf("DKGRAY", "LTGRAY")
private val LEGACY_COMPONENTS = setOf(
    "bouncyClickable", "M3ExpressiveCard", "M3ExpandableExpressiveCard", "SettingsItemMorph",
    "settingsItemMorphModifier", "rememberSettingsItemPressFeedback", "SettingsItemPressFeedback",
)
private const val GENERATED_PALETTE =
    "design-system/src/main/kotlin/com/openandroidintelligence/conversation/theme/GeneratedPalettes.kt"
private val PALETTE_NAME = Regex("(Ember|Indigo|Azure|Violet|Coral|Graphite)(Light|Dark)")
