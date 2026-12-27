package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog

/** 用户从命令/技能目录显式点选并仍保留在草稿中的触发词元快照。 */
data class SelectedDraftCommand(
    val token: String,
    val startIndex: Int,
    val catalogVersion: CatalogVersion?,
) {
    /** 追踪编辑前后的词元偏移；一旦编辑触碰词元本身或破坏空白边界立即失效。 */
    fun reconcileEdit(previous: String, next: String): SelectedDraftCommand? {
        val end = startIndex + token.length
        if (startIndex < 0 || end > previous.length || previous.substring(startIndex, end) != token) return null
        val prefix = previous.commonPrefixWith(next).length
        val maxSuffix = minOf(previous.length - prefix, next.length - prefix)
        var suffix = 0
        while (suffix < maxSuffix && previous[previous.length - 1 - suffix] == next[next.length - 1 - suffix]) suffix++
        val updatedStart = when {
            prefix >= end -> startIndex
            previous.length - suffix <= startIndex -> startIndex + (next.length - previous.length)
            else -> return null
        }
        return copy(startIndex = updatedStart).takeIf { it.isValidBoundary(next) }
    }

    /** 确认词元原文与前后空白边界仍然完整，避免 `price$100` 或改写词元误触发技能身份。 */
    fun isValidBoundary(text: String): Boolean {
        if (startIndex !in 0..(text.length - token.length)) return false
        val end = startIndex + token.length
        if (text.substring(startIndex, end) != token) return false
        val beforeOk = startIndex == 0 || text[startIndex - 1].isWhitespace()
        val afterOk = end == text.length || text[end].isWhitespace()
        return beforeOk && afterOk
    }

    fun toCommandPart(text: String, fallbackCatalog: Loadable<AgentCommandCatalog>): MessagePart.Command? {
        if (!isValidBoundary(text)) return null
        val version = catalogVersion ?: (fallbackCatalog as? Loadable.Ready)?.value?.version
        return MessagePart.Command(rawText = token, catalogVersion = version)
    }
}

internal fun WorkbenchSession.updateSelectedCommandAfterEdit(previousDraft: String, nextDraft: String) {
    val existing = selectedDraftCommands[activeThreadId] ?: return
    val reconciled = if (nextDraft.isEmpty()) null else existing.reconcileEdit(previousDraft, nextDraft)
    if (reconciled == null) selectedDraftCommands.remove(activeThreadId)
    else selectedDraftCommands[activeThreadId] = reconciled
}

/** 行首 `/` 或 `$` 继续沿用原规则；句中则仅信任仍然完整存在的用户显式点选词元。 */
internal fun resolveSubmittedCommand(
    text: String,
    catalog: Loadable<AgentCommandCatalog>,
    selected: SelectedDraftCommand? = null,
): MessagePart.Command? {
    val trimmed = text.trimStart()
    if (trimmed.startsWith("/") || trimmed.startsWith("$")) {
        val catalogVersion = (catalog as? Loadable.Ready)?.value?.version
        return MessagePart.Command(rawText = trimmed, catalogVersion = catalogVersion)
    }
    return selected?.toCommandPart(text, catalog)
}
