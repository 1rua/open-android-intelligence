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
import org.jetbrains.kotlin.psi.KtPsiUtil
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
            findPressScales(model) + findDuplicatePressFeedback(model)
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

    fun references(expression: KtExpression?, matches: (KtExpression) -> Boolean): Boolean =
        references(expression, matches, mutableSetOf())

    private fun references(
        expression: KtExpression?, matches: (KtExpression) -> Boolean, visited: MutableSet<PsiElement>,
    ): Boolean {
        val current = KtPsiUtil.deparenthesize(expression) ?: return false
        if (!visited.add(current)) return false
        if (matches(current)) return true
        if (current is KtNameReferenceExpression) {
            val qualifier = current.parent as? KtQualifiedExpression
            if (qualifier?.selectorExpression == current) return false
            return references(initializerOf(current), matches, visited)
        }
        return current.elements<KtExpression>().any { it != current && references(it, matches, visited) }
    }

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

internal inline fun <reified T : PsiElement> PsiElement.elements(): Collection<T> =
    PsiTreeUtil.collectElementsOfType(this, T::class.java)
