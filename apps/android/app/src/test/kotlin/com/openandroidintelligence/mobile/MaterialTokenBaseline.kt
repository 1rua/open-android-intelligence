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
    check(module == "design-system" || sourceRoot.isDirectory) { "缺少 UI 模块源码目录：$module/src" }
    PRODUCTION_SOURCE_SETS.asSequence().map(sourceRoot::resolve).filter(File::isDirectory).flatMap { directory ->
        directory.walkTopDown().filter { it.isFile && it.extension == "kt" }
    }
}

internal fun materialBaselineEntries(findings: List<MaterialViolation>): Map<String, MaterialViolation> {
    val occurrences = mutableMapOf<String, Int>()
    return findings.sortedWith(compareBy(MaterialViolation::path, MaterialViolation::line, MaterialViolation::rule))
        .associateBy { finding ->
            val signature = listOf(finding.rule, finding.path, finding.declaration, finding.snippet).joinToString("\t")
            val occurrence = occurrences.getOrDefault(signature, 0) + 1
            occurrences[signature] = occurrence
            "$signature\t$occurrence"
        }.toSortedMap()
}

internal fun materialBaselineReport(lines: List<String>, findings: List<MaterialViolation>): String {
    val baseline = readBaseline(lines)
    val actual = materialBaselineEntries(findings)
    return buildList {
        actual.filterKeys { it !in baseline }.forEach { (_, finding) ->
            add("新增违规：${finding.path}:${finding.line} [${finding.rule}] ${finding.declaration} ${finding.snippet}")
        }
        (baseline - actual.keys).sorted().forEach { add("删除已失效的存量条目：$it") }
    }.joinToString("\n")
}

private fun readBaseline(lines: List<String>): Set<String> {
    val entries = lines.filter { it.isNotBlank() && !it.startsWith('#') }
    require(entries.size == entries.toSet().size) { "Material 3 存量清单包含重复条目" }
    entries.forEach { entry ->
        val fields = entry.split('\t')
        require(fields.size == 5 && fields.all(String::isNotBlank)) { "存量条目必须有五列：$entry" }
        require(fields.last().toIntOrNull()?.let { it > 0 } == true) { "无效的存量序号：$entry" }
    }
    return entries.toSet()
}

private val UI_MODULES = listOf("app", "conversation-ui", "plugin-ui", "assistant-holder", "screen-control", "design-system")
private val PRODUCTION_SOURCE_SETS = listOf("main", "debug", "release", "full", "play")
