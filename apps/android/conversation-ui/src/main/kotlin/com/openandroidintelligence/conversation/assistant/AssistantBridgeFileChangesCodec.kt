package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import org.json.JSONObject

/** 单个文件变更的桥接投影；字段与领域层 [FileChangeEntry] 对齐。 */
data class AssistantFileChangeDto(
    val path: String = "",
    val oldPath: String? = null,
    val kind: String = FileChangeKind.UNKNOWN.name,
    val addedLines: Int? = null,
    val removedLines: Int? = null,
    val unifiedDiff: String? = null,
    val oldText: String? = null,
    val newText: String? = null,
    val sourceStepId: String? = null,
    val diffBodyTruncated: Boolean = false,
)

/** 轮次文件变更投影，权威空表也需要完整传输。 */
data class AssistantTurnFileChangeSummaryDto(
    val files: List<AssistantFileChangeDto> = emptyList(),
    val totalAddedLines: Int? = null,
    val totalRemovedLines: Int? = null,
    val authoritativeTurnDiff: Boolean = false,
    val filesTruncated: Boolean = false,
)

internal fun NativeExecutionStep.toAssistantExecutionStepDto(): AssistantExecutionStepDto =
    AssistantExecutionStepDto(
        stepId = stepId,
        toolName = toolName,
        status = status.name,
        arguments = arguments,
        output = output,
        revision = revision,
        sourceMessageId = sourceMessageId,
        occurredAt = occurredAt,
        orderSequence = orderSequence,
        fileChanges = fileChanges.map { it.toAssistantFileChangeDto() },
    )

internal fun AssistantExecutionStepDto.toNativeExecutionStep(): NativeExecutionStep = NativeExecutionStep(
    stepId = stepId,
    // 线上没有独立的 eventId；stepId 在宿主侧就是稳定身份，沿用它而不编造新值。
    eventId = stepId,
    toolName = toolName,
    arguments = arguments,
    output = output,
    status = NativeExecutionStatus.entries.firstOrNull { it.name == status }
        ?: NativeExecutionStatus.UNKNOWN,
    revision = revision,
    sourceMessageId = sourceMessageId,
    occurredAt = occurredAt,
    orderSequence = orderSequence,
    fileChanges = fileChanges.map { it.toFileChangeEntry() },
)

private fun FileChangeEntry.toAssistantFileChangeDto(): AssistantFileChangeDto = AssistantFileChangeDto(
    path = path,
    oldPath = oldPath,
    kind = kind.name,
    addedLines = addedLines,
    removedLines = removedLines,
    unifiedDiff = unifiedDiff,
    oldText = oldText,
    newText = newText,
    sourceStepId = sourceStepId,
    diffBodyTruncated = diffBodyTruncated,
)

private fun AssistantFileChangeDto.toFileChangeEntry(): FileChangeEntry = FileChangeEntry(
    path = path,
    oldPath = oldPath,
    kind = kind.toFileChangeKind(),
    addedLines = addedLines,
    removedLines = removedLines,
    unifiedDiff = unifiedDiff,
    oldText = oldText,
    newText = newText,
    sourceStepId = sourceStepId,
    diffBodyTruncated = diffBodyTruncated,
)

private fun String.toFileChangeKind(): FileChangeKind {
    val normalized = trim().uppercase()
    return FileChangeKind.entries.firstOrNull { it.name == normalized } ?: FileChangeKind.UNKNOWN
}

internal fun TurnFileChangeSummary.toFileChangeSummaryDto(): AssistantTurnFileChangeSummaryDto = AssistantTurnFileChangeSummaryDto(
    files = files.map { it.toAssistantFileChangeDto() },
    totalAddedLines = totalAddedLines,
    totalRemovedLines = totalRemovedLines,
    authoritativeTurnDiff = authoritativeTurnDiff,
    filesTruncated = filesTruncated,
)

internal fun AssistantTurnFileChangeSummaryDto.toDomainSummary(): TurnFileChangeSummary = TurnFileChangeSummary(
    files = files.map { it.toFileChangeEntry() },
    totalAddedLines = totalAddedLines,
    totalRemovedLines = totalRemovedLines,
    authoritativeTurnDiff = authoritativeTurnDiff,
    filesTruncated = filesTruncated,
)

internal fun Map<String, AssistantTurnFileChangeSummaryDto>.toFileChangeSummariesJson(): JSONObject? {
    if (isEmpty()) return null
    return JSONObject().apply {
        forEach { (generationId, summary) -> put(generationId, summary.toJson()) }
    }
}

internal fun AssistantExecutionStepDto.toExecutionStepJson(): JSONObject = JSONObject().apply {
    put("stepId", stepId)
    put("toolName", toolName)
    put("status", status)
    put("arguments", arguments)
    output?.let { put("output", it) }
    put("revision", revision)
    sourceMessageId?.let { put("sourceMessageId", it) }
    occurredAt?.let { put("occurredAt", it) }
    orderSequence?.let { put("orderSequence", it) }
    if (fileChanges.isNotEmpty()) {
        put("fileChanges", fileChanges.toJsonArray { change -> change.toJson() })
    }
}

private fun AssistantFileChangeDto.toJson(): JSONObject = JSONObject().apply {
    put("path", path)
    oldPath?.let { put("oldPath", it) }
    put("kind", kind)
    addedLines?.let { put("addedLines", it) }
    removedLines?.let { put("removedLines", it) }
    unifiedDiff?.let { put("unifiedDiff", it) }
    oldText?.let { put("oldText", it) }
    newText?.let { put("newText", it) }
    sourceStepId?.let { put("sourceStepId", it) }
    if (diffBodyTruncated) put("diffBodyTruncated", true)
}

private fun AssistantTurnFileChangeSummaryDto.toJson(): JSONObject = JSONObject().apply {
    put("files", files.toJsonArray { it.toJson() })
    totalAddedLines?.let { put("totalAddedLines", it) }
    totalRemovedLines?.let { put("totalRemovedLines", it) }
    put("authoritativeTurnDiff", authoritativeTurnDiff)
    if (filesTruncated) put("filesTruncated", true)
}

internal fun JSONObject.toExecutionStepDto(): AssistantExecutionStepDto = AssistantExecutionStepDto(
    stepId = stringOrEmpty("stepId"),
    toolName = stringOrEmpty("toolName"),
    status = stringOrEmpty("status").ifBlank { NativeExecutionStatus.UNKNOWN.name },
    arguments = stringOrEmpty("arguments"),
    output = stringOrNull("output"),
    revision = optLong("revision", 0L),
    sourceMessageId = stringOrNull("sourceMessageId"),
    occurredAt = if (has("occurredAt") && !isNull("occurredAt")) optLong("occurredAt") else null,
    orderSequence = if (has("orderSequence") && !isNull("orderSequence")) optLong("orderSequence") else null,
    fileChanges = optJSONArray("fileChanges").objects().map { it.toFileChangeDto() },
)

private fun JSONObject.toFileChangeDto(): AssistantFileChangeDto = AssistantFileChangeDto(
    path = (opt("path") as? String).orEmpty(),
    oldPath = opt("oldPath") as? String,
    kind = (opt("kind") as? String).orEmpty().ifBlank { FileChangeKind.UNKNOWN.name },
    addedLines = intOrNull("addedLines"),
    removedLines = intOrNull("removedLines"),
    unifiedDiff = opt("unifiedDiff") as? String,
    oldText = opt("oldText") as? String,
    newText = opt("newText") as? String,
    sourceStepId = opt("sourceStepId") as? String,
    diffBodyTruncated = optBoolean("diffBodyTruncated"),
)

internal fun JSONObject?.toTurnFileChangeSummaryDtos(): Map<String, AssistantTurnFileChangeSummaryDto> {
    val summaries = this ?: return emptyMap()
    return buildMap {
        for (generationId in summaries.keys()) {
            val summary = summaries.optJSONObject(generationId) ?: continue
            put(generationId, AssistantTurnFileChangeSummaryDto(
                files = summary.optJSONArray("files").objects().map { it.toFileChangeDto() },
                totalAddedLines = summary.intOrNull("totalAddedLines"),
                totalRemovedLines = summary.intOrNull("totalRemovedLines"),
                authoritativeTurnDiff = summary.optBoolean("authoritativeTurnDiff", false),
                filesTruncated = summary.optBoolean("filesTruncated", false),
            ))
        }
    }
}

private fun JSONObject.intOrNull(key: String): Int? =
    if (!has(key) || isNull(key)) null else optInt(key)

/** 当前轮次优先，摘要尾部无消息的轮次也按最近轮次分配正文。 */
internal fun AssistantStateDto.fileChangeGenerationPriority(): Set<String> = buildSet {
    generationId?.takeIf(String::isNotBlank)?.let(::add)
    addAll(recentLiveTurnFileChangeGenerationIds.filter(turnFileChangesByGeneration::containsKey))
    val visibleIds = timeline.asReversed().mapNotNull { it.generationId?.takeIf(String::isNotBlank) }.toSet()
    val summaryIds = turnFileChangesByGeneration.keys.toList().asReversed()
    // 摘要顺序只用于补足没有时间线锚点的最近轮次，可见轮次继续以时间线为准。
    addAll(summaryIds.asSequence().filterNot { it == generationId }.takeWhile { it !in visibleIds })
    addAll(visibleIds)
    addAll(summaryIds)
}

internal class AssistantBridgeFileChangesBudget(private val metadataOnly: Boolean = false) {
    private var remainingBytes = AssistantWireBudget.MAX_FRAME_FILE_CHANGES_BYTES
    private var bodiesOmitted = false

    fun applyToState(state: AssistantStateDto): AssistantStateDto {
        val summaries = state.turnFileChangesByGeneration.toMutableMap()
        val entries = state.timeline.toMutableList()
        val indicesByGeneration = state.timeline.indices.groupBy { state.timeline[it].generationId }
        val visitedEntries = BooleanArray(entries.size)
        for (id in state.fileChangeGenerationPriority()) {
            summaries[id]?.let { summaries[id] = applyToSummary(it) }
            for (index in indicesByGeneration[id].orEmpty().asReversed()) {
                entries[index] = applyToEntry(entries[index])
                visitedEntries[index] = true
            }
        }
        // 无轮次标识的旧格式仍共享同一额度。
        for (index in entries.indices.reversed()) {
            if (!visitedEntries[index]) entries[index] = applyToEntry(entries[index])
        }
        return state.copy(
            timeline = entries,
            turnFileChangesByGeneration = summaries,
            bridgeContentOmitted = state.bridgeContentOmitted || bodiesOmitted || summaries.values.any { it.filesTruncated },
        )
    }

    fun applyToTimeline(entries: List<AssistantTimelineEntryDto>): List<AssistantTimelineEntryDto> =
        entries.asReversed().map(::applyToEntry).asReversed()

    fun applyToSummary(summary: AssistantTurnFileChangeSummaryDto): AssistantTurnFileChangeSummaryDto =
        summary.copy(files = applyToFiles(summary.files))

    fun applyToEntry(entry: AssistantTimelineEntryDto): AssistantTimelineEntryDto = entry.copy(
        executionSteps = entry.executionSteps.map(::applyToStep),
        timelineSteps = entry.timelineSteps.map { step ->
            step.tool?.let { step.copy(tool = applyToStep(it)) } ?: step
        },
    )

    private fun applyToStep(step: AssistantExecutionStepDto): AssistantExecutionStepDto =
        if (step.fileChanges.isEmpty()) step else step.copy(fileChanges = applyToFiles(step.fileChanges))

    private fun applyToFiles(files: List<AssistantFileChangeDto>): List<AssistantFileChangeDto> = files.map { file ->
        budgetFile(file).also { retained ->
            bodiesOmitted = bodiesOmitted || retained.diffBodyTruncated
        }
    }

    private fun budgetFile(file: AssistantFileChangeDto): AssistantFileChangeDto {
        val counted = file.withLineCounts()
        if (metadataOnly) return counted.withoutDiffBody()
        val limit = minOf(remainingBytes, AssistantWireBudget.MAX_FILE_CHANGE_DIFF_BYTES)
        val unifiedDiff = file.unifiedDiff
        if (!unifiedDiff.isNullOrBlank()) {
            val retained = unifiedDiff.fitDiffWithin(limit)
            remainingBytes -= retained.utf8SizeWithin(limit)
            return counted.copy(
                unifiedDiff = retained, oldText = null, newText = null,
                diffBodyTruncated = file.diffBodyTruncated || retained != unifiedDiff,
            )
        }
        val bytes = file.oldText.utf8SizeWithin(limit) + file.newText.utf8SizeWithin(limit)
        if (bytes > limit) return counted.withoutDiffBody()
        remainingBytes -= bytes
        return counted.copy(unifiedDiff = null)
    }
}

private fun AssistantFileChangeDto.withoutDiffBody(): AssistantFileChangeDto = copy(
    unifiedDiff = null, oldText = null, newText = null,
    diffBodyTruncated = diffBodyTruncated || !unifiedDiff.isNullOrBlank() || oldText != null || newText != null,
)

private fun AssistantFileChangeDto.withLineCounts(): AssistantFileChangeDto {
    if (diffBodyTruncated || addedLines != null || removedLines != null) return this
    val parsed = parseDiffWithLineCounts()
    if (parsed != null) return copy(addedLines = parsed.addedLines, removedLines = parsed.removedLines)
    if (oldText == null && newText == null) return this
    val stats = TurnFileChangeAggregator.computeLineDiffStats(oldText, newText, kind.toFileChangeKind())
    return copy(addedLines = stats.addedLines, removedLines = stats.removedLines)
}

private fun AssistantFileChangeDto.parseDiffWithLineCounts(): FileChangeEntry? {
    val diff = unifiedDiff?.takeUnless(String::isBlank) ?: return null
    // 有些工具只返回补丁区块，补齐解析器需要的文件头。
    val patch = if (diff.startsWith("@@ ")) "--- a/file\n+++ b/file\n$diff" else diff
    val entries = TurnFileChangeAggregator.parseUnifiedDiff(patch)
    val normalizedPath = TurnFileChangeAggregator.normalizePath(path)
    val parsed = entries.firstOrNull { it.path == normalizedPath } ?: entries.singleOrNull()
    return parsed?.takeIf { it.addedLines != null || it.removedLines != null }
}

private fun String?.utf8SizeWithin(limit: Int): Int = when {
    this == null -> 0
    length > limit -> limit + 1
    else -> toByteArray(Charsets.UTF_8).size
}

private fun String.fitDiffWithin(limit: Int): String? {
    if (utf8SizeWithin(limit) <= limit) return this
    var remaining = limit
    var end = 0
    var sawHunk = false
    var hasChange = false
    while (end < length && remaining > 0) {
        val next = diffLineEnd(end)
        val bytes = diffLineBytesWithin(end, next, remaining) ?: break
        if (startsWith("@@ ", end)) sawHunk = true
        if (sawHunk && (this[end] == '+' || this[end] == '-')) hasChange = true
        end = next
        remaining -= bytes
    }
    return diffPreviewPrefix(end, hasChange)
}

private fun String.diffPreviewPrefix(end: Int, hasChange: Boolean): String? {
    val isPatch = startsWith("diff --git ") || startsWith("--- ") || startsWith("@@ ")
    // 只保留补丁头时，详情页已有仅显示文件信息的空态。
    return if (end == 0 || (isPatch && !hasChange)) null else substring(0, end)
}

// LF 是补丁行边界。保留 CRLF 中的 CR，也保留行内部的裸 CR。
private fun String.diffLineEnd(start: Int): Int = indexOf('\n', start).let { if (it < 0) length else it + 1 }

private fun String.diffLineBytesWithin(start: Int, end: Int, limit: Int): Int? {
    // 字符数已超预算时，无需复制再编码这一行。
    if (end - start > limit) return null
    return substring(start, end).toByteArray(Charsets.UTF_8).size.takeIf { it <= limit }
}
