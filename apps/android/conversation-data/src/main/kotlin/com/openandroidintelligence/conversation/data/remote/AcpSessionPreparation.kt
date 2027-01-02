package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 同一载体上的新建与加载共享准备状态。旧会话的第一条消息也可能是有效的助手开场。 */
internal class AcpSessionPreparation(restoredPiDraft: Boolean = false) {
    private val mutex = Mutex()
    private val revision = AtomicLong()
    private val piStartup = AtomicBoolean(restoredPiDraft)
    @Volatile private var loadedRevision = -1L

    fun invalidate() { revision.incrementAndGet() }

    fun created(backend: String) {
        loadedRevision = revision.get()
        piStartup.set(backend == "pi")
    }

    suspend fun ensureLoaded(load: suspend () -> Unit) = mutex.withLock {
        val requested = revision.get()
        if (loadedRevision != requested) {
            load()
            // 加载期间若订阅结束，旧响应不能替代新订阅的首次加载。
            loadedRevision = requested
        }
    }

    fun beforePrompt(dispatch: (suspend () -> Unit)?): (suspend () -> Unit)? {
        if (!piStartup.get()) return dispatch
        return {
            dispatch?.invoke()
            piStartup.set(false)
        }
    }

    fun startupText(sessionId: String, data: JsonValue, frame: JsonValue): String? {
        if (!piStartup.get() || frame.text("method") != "session/update") return null
        val params = frame.at("params") ?: return null
        if (params.text("sessionId") != sessionId || RemoteBodyVisibility.isHidden(frame)) return null
        val active = data.flag("hostTurnActive")
        if (active != true && !frame.isAcpTurnUpdate()) return null
        // 只检查同一新会话首发前的第一条轮次帧。宿主空闲也可能有其他客户端在发送。
        if (!piStartup.compareAndSet(true, false) || active != false) return null
        return params.piStartupBody()
    }
}

// 只接收原生公告的无标识文本结构，含轮次号、消息号和扩展信息的更新都交还正常投影。
private fun JsonValue.piStartupBody(): String? {
    val update = at("update") ?: return null
    val content = update.at("content") ?: return null
    if (!onlyFields("sessionId", "update") || !update.onlyFields("sessionUpdate", "content") ||
        !content.onlyFields("type", "text") || update.text("sessionUpdate") != "agent_message_chunk" ||
        content.text("type") != "text") return null
    return visibleAcpAssistantText(this, update)?.takeIf(::isPiStartupText)
}

internal fun RemoteTimelineProjection.projectStartupText(text: String, time: Long): List<VerifiedConversationEvent> {
    val id = nextAcpId("remote-acp-startup")
    val content = AssistantContent().apply { append("text", text) }
    val source = RemoteTimelineSource(historical = false, time = time, localOrderSource = projectionId)
    return upsertContent(id, content, source, streaming = false, explicitGeneration = "remote-turn:$id")
}

private fun JsonValue.onlyFields(vararg names: String): Boolean =
    this is JsonValue.JObject && fields.size == names.size && names.all { at(it) != null }

private val versionLine = Regex("""pi v\d+\.\d+\.\d+(?:[-+][\w.-]+)?""")
private val updateLine = Regex("""New version available: v\d+\.\d+\.\d+ \(installed v\d+\.\d+\.\d+\)\. Run: `npm i -g @earendil-works/pi-coding-agent`""")
private val sections = listOf("## Context", "## Skills", "## Prompts", "## Extensions")

/** Pi 以单个正文块发布版本和目录。只认完整的启动格式，不按正文中的某个词推断。 */
private fun isPiStartupText(text: String): Boolean {
    if (!text.endsWith('\n')) return false
    val lines = text.trimEnd().lines()
    if (lines.size == 1) return updateLine.matches(lines.first())
    if (!versionLine.matches(lines.first()) || lines[1] != "---") return false
    return isPiDirectory(lines)
}

private fun isPiDirectory(lines: List<String>): Boolean {
    var section = -1
    var index = 2
    while (index < lines.size) {
        if (lines[index].isEmpty()) { index++; continue }
        if (lines[index] == "---") return index == lines.lastIndex - 1 && updateLine.matches(lines.last())
        val next = sections.indexOf(lines[index++])
        if (next <= section || lines.getOrNull(index)?.startsWith("- ") != true) return false
        section = next
        while (index < lines.size && lines[index].trimStart().startsWith("- ")) index++
    }
    return true
}
