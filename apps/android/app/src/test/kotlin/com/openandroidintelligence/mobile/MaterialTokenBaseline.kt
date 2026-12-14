package com.openandroidintelligence.mobile

import java.io.File

internal fun androidRoot(): File {
    val current = File(".").canonicalFile
    return (generateSequence(current) { it.parentFile } + current.resolve("apps/android")).firstOrNull {
        it.resolve("settings.gradle.kts").isFile && it.resolve("ci/app-regression.txt").isFile
    } ?: error("找不到 Android 工程根目录，请从仓库或 Android 模块运行测试")
}

internal fun inspectMaterialSources(root: File): List<MaterialViolation> =
    MaterialTokenSourceGuard().use { guard ->
        materialSourceFiles(root).flatMap { source ->
            guard.inspect(source.relativeTo(root).invariantSeparatorsPath, source.readText())
        }.toList()
    }

private fun materialSourceFiles(root: File): Sequence<File> = UI_MODULES.asSequence().flatMap { module ->
    val sourceRoot = root.resolve("$module/src")
    check(sourceRoot.isDirectory) { "缺少 UI 模块源码目录：$module/src" }
    val sets = root.resolve("ci/ui-source-sets.txt").readLines().filter(String::isNotBlank)
    sets.asSequence().map(sourceRoot::resolve).filter(File::isDirectory).flatMap { directory ->
        directory.walkTopDown().filter { it.isFile && it.extension == "kt" }
    }
}

private val UI_MODULES = listOf("app", "conversation-ui", "plugin-ui", "assistant-holder", "screen-control", "design-system")
