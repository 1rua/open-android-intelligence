package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.userEchoText
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.security.MessageDigest
import java.util.Base64

internal enum class AcpEchoMatch { NONE, PREFIX, FULL }

/** 发送和回显都已由当前端点及原生会话校验。无请求编号时还须有唯一的用户位置。 */
internal class RemoteUserEchoes(private val backend: String) {
    private class Dispatch(val clientId: ClientMessageId, val content: EchoContent?) {
        var nativeTurn: String? = null
        val acpUsers = linkedMapOf<String, EchoContent?>()
    }

    private data class CodexUser(val content: EchoContent?, val canLinkLocalBody: Boolean)

    private class Position {
        val users = linkedMapOf<String, CodexUser>()
        val first: String? get() = users.keys.firstOrNull()
    }
    private val dispatched = linkedMapOf<String, Dispatch>()
    private val acpArchiveRequests = mutableMapOf<String, Set<String>>()
    private val archiveFingerprints = mutableMapOf<String, String>()
    private val olderUsers = mutableSetOf<String>()
    // 受理后只保留原文摘要及附件指纹，用于归档回显核对。
    private val acceptedAcp = mutableMapOf<String, String>()
    private val acceptedTurns = mutableMapOf<String, MutableSet<ClientMessageId>>()
    private val liveCodexPositions = mutableMapOf<String, Position>()
    private val historyCodexPositions = mutableMapOf<String, Position>()

    fun dispatch(turn: PendingTurn, content: List<JsonValue>) {
        if (backend == "harness") return
        val evidence = if (turn.members.size == 1) EchoContent.from(content) else null
        dispatched[turn.requestGeneration] = Dispatch(turn.message.clientMessageId, evidence)
    }

    fun discard(request: String) {
        dispatched.remove(request)
    }

    fun openCodexTurn(turn: String, historical: Boolean) {
        if (backend != "codex" || dispatched.isEmpty()) return
        codexPositions(historical).putIfAbsent(turn, Position())
    }

    fun observeCodex(
        turn: String?, id: String, blocks: List<JsonValue>?, historical: Boolean, canLinkLocalBody: Boolean = false,
    ) {
        val position = codexPositions(historical)[turn] ?: return
        if (!historical && position.first != null && position.first != id) return
        position.users[id] = CodexUser(blocks?.let(EchoContent::from), canLinkLocalBody)
    }

    fun matchesExistingAcp(row: TimelineMessage, blocks: List<JsonValue>): Boolean =
        row.id.startsWith("remote-acp-user:") && row.clientMessageId != null &&
            blocks.matchAcpBody(row)

    fun observeAcpArchive(id: String, record: JsonValue, blocks: List<JsonValue>?, recent: Boolean, known: Boolean) {
        // 陌生号和同一帧内互相冲突的编号也必须保留，不将它们提升为本机身份。
        val requests = record.acpArchiveRequests()
        if (requests.isNotEmpty()) acpArchiveRequests[id] = requests
        archiveFingerprints.remove(id)
        if (acceptedAcp.isNotEmpty() && blocks != null) {
            EchoContent.from(blocks)?.fingerprint()?.takeIf { it in acceptedAcp.values }?.let { archiveFingerprints[id] = it }
        }
        if (recent) olderUsers.remove(id) else if (!known) olderUsers.add(id)
    }

    fun archiveRequests(id: String): Set<String> = acpArchiveRequests[id].orEmpty()

    fun olderOnly(id: String) = id in olderUsers

    /** 归档元数据只有与本会话已受理的原稿一致时才能补写本机身份。 */
    fun archivedClient(row: TimelineMessage): ClientMessageId? {
        val request = row.archiveRequestIds.singleOrNull() ?: return null
        return ClientMessageId(request).takeIf { matchesArchive(row, it) }
    }

    fun acceptedClient(turn: String): ClientMessageId? = acceptedTurns[turn]?.singleOrNull()

    /** 同一请求重试会换本机轮次。只核对该轮登记的请求号，未登记的直派沿用完整轮次匹配。 */
    fun matchesAcpRequest(turn: String, requestId: String): Boolean {
        dispatched[turn]?.let { return it.clientId.value == requestId }
        acceptedTurns[turn]?.let { return it.singleOrNull()?.value == requestId }
        return turn == "request:$requestId"
    }

    /** 仅供已经确认轮次和完整回复的请求核对归档用户的正文与附件。 */
    fun matchesArchive(row: TimelineMessage, client: ClientMessageId): Boolean {
        val request = client.value
        val sent = acceptedAcp[request] ?: return false
        if (archiveFingerprints[row.id] != sent) return false
        val visible = row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        val attachments = row.parts.filterIsInstance<MessagePart.Attachment>().map { it.sha256 ?: return false }
        return EchoContent(visible.userEchoText(), attachments).fingerprint() == sent
    }

    fun observeAcp(turn: String?, id: String, blocks: List<JsonValue>): AcpEchoMatch {
        if (turn == null) return AcpEchoMatch.NONE
        val request = dispatched.entries.singleOrNull { it.key == turn || it.value.nativeTurn == turn }?.value
            ?: return AcpEchoMatch.NONE
        val received = EchoContent.from(blocks)
        request.acpUsers[id] = received
        // 前缀只能延后分段。正式认领仍须完整内容、唯一回显和本机请求的受理凭据。
        if (request.matchAcp() != null) return AcpEchoMatch.FULL
        if (request.acpUsers.size != 1 || !id.startsWith("remote-acp-user:message:")) return AcpEchoMatch.NONE
        return if (received != null && request.content?.startsWith(received) == true) AcpEchoMatch.PREFIX else AcpEchoMatch.NONE
    }

    fun accept(request: String, nativeTurn: String, explicitItem: String?, ended: Boolean): Pair<String, ClientMessageId>? {
        val dispatch = dispatched[request] ?: return null
        if (explicitItem != null) {
            discard(request)
            return explicitItem to dispatch.clientId
        }
        if (backend == "codex") {
            dispatch.nativeTurn = nativeTurn
            return null
        }
        bindAcpTurn(request, nativeTurn)
        val matched = dispatch.matchAcp()
        // 回执可能赶在最后一段用户回显之前，只将未匹配请求保留到本轮终态。
        if (ended || matched != null) discard(request)
        return matched
    }

    /** 明确指向本机请求的终态和派发回执共享同一份凭据，收到全部补帧后再判定回显是否唯一。 */
    fun bindAcpTurn(request: String, nativeTurn: String) {
        val dispatch = dispatched[request] ?: return
        dispatch.nativeTurn = nativeTurn
        dispatch.content?.let {
            acceptedAcp[dispatch.clientId.value] = it.fingerprint()
            acceptedTurns.getOrPut(request, ::mutableSetOf).add(dispatch.clientId)
            acceptedTurns.getOrPut(nativeTurn, ::mutableSetOf).add(dispatch.clientId)
        }
    }

    private fun Dispatch.matchAcp(): Pair<String, ClientMessageId>? {
        val position = acpUsers.entries.singleOrNull() ?: return null
        if (content == null || position.value != content) return null
        return position.key to clientId
    }

    fun finishAcp(turn: String, previous: String?): Pair<String, ClientMessageId>? {
        val candidates = dispatched.filter { (request, dispatch) ->
            val native = dispatch.nativeTurn ?: return@filter false
            request == turn || request == previous || native == turn || native == previous
        }
        candidates.keys.forEach(::discard)
        return candidates.values.singleOrNull()?.matchAcp()
    }

    fun matchCodex(rows: Map<String, TimelineMessage>): List<Pair<String, ClientMessageId>> {
        if (backend != "codex") return emptyList()
        val grouped = dispatched.entries.groupBy { it.value.nativeTurn }
        return grouped.entries.mapNotNull { (turn, candidates) ->
            if (turn == null) return@mapNotNull null
            val (id, request) = candidates.singleOrNull() ?: return@mapNotNull null
            val position = agreedCodexPosition(turn) ?: return@mapNotNull null
            val item = position.first ?: return@mapNotNull null
            val content = request.content ?: return@mapNotNull null
            val observed = position.users.getValue(item)
            if (!observed.matches(content, rows[item]) || hasAmbiguousArchive(turn, item, content)) return@mapNotNull null
            discard(id)
            item to request.clientId
        }
    }

    private fun CodexUser.matches(outgoing: EchoContent, row: TimelineMessage?): Boolean {
        if (content != outgoing) return false
        // 没有独立正文来源的原生条目只用于关联本机副本。
        if (row == null) return canLinkLocalBody && (outgoing.text.isNotBlank() || outgoing.attachments.isNotEmpty())
        return outgoing.matchesVisibleBody(row)
    }

    private fun hasAmbiguousArchive(turn: String, candidate: String, content: EchoContent): Boolean =
        historyCodexPositions[turn]?.users?.any { (id, archived) -> id != candidate && archived.content == content } == true

    private fun agreedCodexPosition(turn: String): Position? {
        val live = liveCodexPositions[turn]?.takeIf { it.first != null }
        val archived = historyCodexPositions[turn]?.takeIf { it.first != null }
        if (live != null && archived != null && live.first != archived.first) return null
        return live ?: archived
    }

    private fun codexPositions(historical: Boolean) = if (historical) historyCodexPositions else liveCodexPositions
}

internal fun JsonValue.acpArchiveRequests(): Set<String> {
    val event = historyEvent()
    val data = event.at("data") ?: return emptySet()
    val message = data.at("message") ?: data
    val keys = listOfNotNull(this, event, data, message, message.at("source"))
        .mapNotNull { it.at("_meta")?.nonBlankText("openandroidintelligence/clientRequestId") }
    return keys.toSet()
}

internal fun List<JsonValue>.matchAcpBody(row: TimelineMessage): Boolean {
    val content = EchoContent.from(this) ?: return false
    val attachments = row.parts.filterIsInstance<MessagePart.Attachment>().map { it.sha256 }
    return content.matchesVisibleBody(row) && attachments == content.attachments
}

private data class EchoContent(val text: String, val attachments: List<String>) {
    fun startsWith(prefix: EchoContent): Boolean =
        text.startsWith(prefix.text) && attachments.take(prefix.attachments.size) == prefix.attachments

    fun fingerprint(): String = Json.sha256(Json.of(listOf(text, attachments)))

    fun matchesVisibleBody(row: TimelineMessage): Boolean {
        if (row.sender != "user" || row.isDeleted) return false
        val visibleText = row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        return visibleText.userEchoText() == text
    }

    companion object {
        fun from(blocks: List<JsonValue>): EchoContent? {
            val text = StringBuilder()
            val attachments = mutableListOf<String>()
            for (block in blocks) {
                if (RemoteBodyVisibility.isHidden(block)) return null
                when (block.text("type")) {
                    in TEXT_BLOCK_TYPES -> text.append(block.text("text") ?: return null)
                    in ATTACHMENT_BLOCK_TYPES, "input_image", "localImage" ->
                        attachments.add(block.echoAttachmentDigest() ?: return null)
                    else -> return null
                }
            }
            return EchoContent(ContextInjectionFilter.sanitizeText(text.toString().userEchoText(), ContextInjectionFilter.SenderRole.USER), attachments)
        }
    }
}

private fun JsonValue.echoAttachmentDigest(): String? {
    val digest = at("attachment")?.nonBlankText("sha256") ?: nonBlankText("sha256")
    if (digest?.matches(sha256Evidence) == true) return digest
    val uri = nonBlankText("url") ?: nonBlankText("image_url")
    val base64 = nonBlankText("data") ?: at("source")?.nonBlankText("data")
        ?: uri?.takeIf { it.startsWith("data:") && ";base64," in it }?.substringAfter(";base64,")
        ?: return null
    val bytes = try {
        Base64.getDecoder().decode(base64)
    } catch (failure: IllegalArgumentException) {
        GatewayLog.protocolEvidence("timeline.echo.attachment", mapOf("failureType" to failure.javaClass.simpleName))
        return null
    }
    return "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

private val sha256Evidence = Regex("sha256:[0-9a-f]{64}")
