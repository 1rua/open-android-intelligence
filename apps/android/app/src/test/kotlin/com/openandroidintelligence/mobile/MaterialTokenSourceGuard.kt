package com.openandroidintelligence.mobile

import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression

internal class MaterialTokenSourceGuard : AutoCloseable {
    private val disposable = Disposer.newDisposable()
    private val environment = KotlinCoreEnvironment.createForProduction(
        disposable, CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES,
    )
    private val factory = KtPsiFactory(environment.project, markGenerated = false)

    fun inspect(path: String, source: String): List<MaterialViolation> {
        val file = factory.createFile(path.substringAfterLast('/'), source.replace("\r\n", "\n"))
        val model = MaterialSourceFile(path, file)
        val errors = file.elements<PsiErrorElement>()
        check(errors.isEmpty()) {
            errors.joinToString("\n") { "$path:${model.lineOf(it)} ${it.errorDescription}" }
        }
        return findLiteralColors(model) + findLiteralTypographyAndMotion(model) +
            findLegacyComponents(model) + findRawMotionPreferences(model) +
            findHandDrawnControls(model) + findMissingIndications(model) +
            findPressScales(model) + findDuplicatePressFeedback(model) + findDelayedPressFeedback(model)
    }

    override fun close() = Disposer.dispose(disposable)
}

internal data class MaterialViolation(
    val rule: String, val path: String, val declaration: String, val snippet: String, val line: Int,
)

internal class MaterialSourceFile(val path: String, val file: KtFile) {
    val calls by lazy { file.elements<KtCallExpression>() }
    val qualified by lazy { file.elements<KtQualifiedExpression>() }
    val declarations by lazy { file.elements<KtNamedDeclaration>() }
    private val declarationsByName by lazy { declarations.filterIsInstance<KtCallableDeclaration>().groupBy { it.name } }

    private val imports = file.importDirectives.mapNotNull { directive ->
        val target = directive.importedFqName?.asString() ?: return@mapNotNull null
        (directive.aliasName ?: target.substringAfterLast('.')) to target
    }.toMap()

    fun canonical(name: String): String {
        val target = imports[name] ?: return name
        return if (isUiImport(target)) target.substringAfterLast('.') else target
    }

    fun nameOf(element: PsiElement?): String = canonical(
        (element as? KtSimpleNameExpression)?.getReferencedName() ?: element?.text.orEmpty(),
    )

    fun declarationOf(reference: KtNameReferenceExpression): KtCallableDeclaration? {
        val scopes = reference.ancestors().toList()
        return declarationsByName[reference.getReferencedName()].orEmpty()
            .mapNotNull { declaration -> scopeDistance(declaration, reference, scopes)?.let { it to declaration } }
            .minWithOrNull(compareBy<Pair<Int, KtCallableDeclaration>> { it.first }.thenByDescending { it.second.textOffset })
            ?.second
    }

    private fun scopeDistance(
        declaration: KtCallableDeclaration, reference: KtNameReferenceExpression, scopes: List<PsiElement>,
    ): Int? {
        val scope = when (declaration) {
            is KtParameter -> declaration.ownerFunction ?: declaration.ownerDeclaration
            is KtProperty -> {
                if (declaration.isLocal && declaration.textOffset >= reference.textOffset) return null
                declaration.parent
            }
            else -> declaration.parent
        }
        return scopes.indexOf(scope).takeIf { it >= 0 && declaration !in scopes }
    }

    fun initializerOf(reference: KtNameReferenceExpression): KtExpression? =
        (declarationOf(reference) as? KtProperty)?.delegateExpressionOrInitializer

    fun references(
        expression: KtExpression?, followPropertyReceivers: Boolean = true, matches: (KtExpression) -> Boolean,
    ): Boolean {
        val visited = mutableSetOf<PsiElement>()
        fun visit(element: PsiElement): Boolean {
            if (!visited.add(element)) return false
            if (element is KtExpression && matches(element)) return true
            if (!followPropertyReceivers && element.isUnknownPropertyAccess()) return false
            if (referencedInitializer(element)?.let(::visit) == true) return true
            return element.children.any(::visit)
        }
        return expression?.let(::visit) == true
    }

    private fun referencedInitializer(element: PsiElement): KtExpression? =
        (element as? KtNameReferenceExpression)?.takeUnless { it.isSelector() }?.let(::initializerOf)

    fun lineOf(element: PsiElement): Int = file.viewProvider.document
        ?.getLineNumber(element.textOffset)?.plus(1) ?: error("无法定位源码行：$path")

    fun finding(rule: String, anchor: PsiElement, snippet: String = anchor.text): MaterialViolation {
        val declaration = generateSequence(anchor) { it.parent }
            .filterIsInstance<KtNamedDeclaration>().mapNotNull { it.name }
            .toList().asReversed().joinToString("/").ifEmpty { "<文件>" }
        return MaterialViolation(rule, path, declaration, snippet.replace(WHITESPACE, " ").trim(), lineOf(anchor))
    }

    private fun isUiImport(target: String) = target.startsWith("androidx.compose.") ||
        target == "android.graphics.Color" ||
        target.startsWith("com.openandroidintelligence.")

    private companion object {
        val WHITESPACE = Regex("""\s+""")
    }
}

private fun PsiElement.isUnknownPropertyAccess(): Boolean {
    val selection = (this as? KtQualifiedExpression)?.selectorExpression as? KtNameReferenceExpression
    return selection != null && selection.getReferencedName() != "value"
}

private fun KtNameReferenceExpression.isSelector(): Boolean =
    (parent as? KtQualifiedExpression)?.selectorExpression == this

internal inline fun <reified T : PsiElement> PsiElement.elements(): Collection<T> =
    PsiTreeUtil.collectElementsOfType(this, T::class.java)
