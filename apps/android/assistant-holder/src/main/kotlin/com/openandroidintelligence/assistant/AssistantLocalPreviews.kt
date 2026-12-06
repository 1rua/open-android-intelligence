package com.openandroidintelligence.assistant

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentPreviewFrame
import com.openandroidintelligence.conversation.assistant.AssistantWireBudget

/**
 * 会话级本地缩略图存储：`localKey → 缩略图字节`。
 *
 * 圈选和拍照产生的预览按导入回执绑定草稿 ID。相册缩略图和远端确认图片按桥接帧中的
 * 当前附件 ID 补入。原件与原始文件路径由既有的上传和归档流程管理。
 *
 * 生命周期：进程内内存，随会话结束清空，不持久化。
 *
 * 边界：
 * - 最多保留 [MAX_ENTRIES] 张缩略图、合计 [MAX_TOTAL_BYTES] 字节，超出按最近最少使用
 *   淘汰；淘汰与清空时把字节清零，屏幕内容不在进程里多留一份；
 * - 单张超过总预算的图片不保存（返回 false），界面显示「预览不可用」而不是把内存吃满；
 * - 写入时复制调用方的数组，读取返回的是内部只读引用（渲染层会自行复制后解码）。
 *
 * 注意：协议里的 `localKey` 当前就是附件草稿 ID（`draftId`），因此渲染层用
 * `attachment.draftId` 查询即可；两者不一致时由宿主在写入侧统一，查询语义不变。
 */
internal class AssistantLocalPreviews : AutoCloseable {

    private val lock = Any()

    /** accessOrder = true：读取也算最近使用，淘汰从最久未用的开始。 */
    private val thumbnails = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private val voiceDurations = HashMap<String, Long>()
    private var totalBytes = 0
    private var closed = false
    private var selectionEpoch = 0L

    /**
     * 修订号：缩略图或时长变化时递增。
     *
     * 它是 Compose 状态，界面在组合期读取后，写入方（录音、圈选回调）更新存储会让
     * 时间线重新解析预览，而不必等下一次桥接状态帧。存储本身仍可在非组合线程写入。
     */
    private val revisionState = mutableIntStateOf(0)

    /** 当前修订号；在组合中读取即可跟踪后续写入。 */
    val revision: Int get() = revisionState.intValue

    /** 按下确认时取得写入资格。清理即作废，后台编码结束后仍须核对。 */
    fun selectionWriter(): SelectionWriter = synchronized(lock) { SelectionWriter(selectionEpoch) }

    inner class SelectionWriter internal constructor(private val epoch: Long) {
        fun isCurrent(): Boolean = synchronized(lock) { !closed && epoch == selectionEpoch }

        fun put(localKey: String, bytes: ByteArray): Boolean = synchronized(lock) {
            isCurrent() && this@AssistantLocalPreviews.put(localKey, bytes)
        }
    }

    /** 暂存到请求自己的键，随后可继续用圈选舞台的本地键保存下一张图片。 */
    fun beginScreenImport(requestId: String, localKey: String) {
        move(localKey, pendingScreenKey(requestId))
    }

    /** 只移动这条请求的字节，失败时释放该请求的预览。 */
    fun finishScreenImport(requestId: String, draftId: String?) {
        val key = pendingScreenKey(requestId)
        if (draftId == null) remove(key) else move(key, draftId)
    }

    fun clearPendingScreenImports() {
        synchronized(lock) {
            val pending = thumbnails.keys.filter { it.startsWith(PENDING_SCREEN_PREFIX) }
            pending.forEach(::remove)
        }
    }

    private fun move(from: String, to: String) {
        if (from == to || to.isBlank()) return
        synchronized(lock) {
            if (closed) return
            val bytes = thumbnails.remove(from) ?: return
            removeLocked(to)
            thumbnails[to] = bytes
            revisionState.intValue++
        }
    }

    private fun pendingScreenKey(requestId: String): String = "$PENDING_SCREEN_PREFIX$requestId"

    /** 当前保存的缩略图数量（测试/诊断用）。 */
    val size: Int get() = synchronized(lock) { thumbnails.size }

    /** 当前占用的总字节数（测试/诊断用）。 */
    val bytes: Int get() = synchronized(lock) { totalBytes }

    /**
     * 保存一张缩略图。
     *
     * @param localKey 协议里的本地定位键（当前等于附件草稿 ID）。
     * @param bytes 缩略图字节；内部会复制一份，调用方随后可以安全清零自己的副本。
     * @return 是否保存成功。空键、空字节、已关闭或单张超过总预算时返回 false。
     */
    fun put(localKey: String, bytes: ByteArray?): Boolean {
        if (localKey.isBlank() || bytes == null || bytes.isEmpty()) return false
        if (bytes.size > MAX_TOTAL_BYTES) return false
        synchronized(lock) {
            if (closed) return false
            val copy = bytes.copyOf()
            removeLocked(localKey)
            thumbnails[localKey] = copy
            totalBytes += copy.size
            evictLocked()
            revisionState.intValue++
        }
        return true
    }

    /** 只应用已通过版本和修订号检查的状态，撤销共享时也清理本进程副本。 */
    fun syncFrame(body: Bundle, state: AssistantState, oldThread: String?, scopeChanged: Boolean, visible: Boolean) {
        if (scopeChanged || !state.sessionReady || (oldThread != null && oldThread != state.activeThread)) clear()
        if (!visible || !state.sessionReady || state.sessionId.isNullOrBlank() || body.getString("token").isNullOrBlank()) return
        AssistantAttachmentPreviewFrame.read(body, state.imagePreviewIds()).forEach { (id, bytes) -> putSynced(id, bytes) }
    }

    /** 附件内容由 ID 标识，优先保留本进程生成的较清晰版本。 */
    private fun putSynced(id: String, bytes: ByteArray) {
        synchronized(lock) {
            if (thumbnails[id] == null) put(id, bytes)
        }
    }

    /**
     * 读取缩略图字节。
     *
     * 返回的是存储内部的只读引用：渲染层（`rememberImagePreviewState`）会先复制再解码，
     * 调用方不得原地修改；需要长期保存时请自行复制。
     */
    fun thumbnail(localKey: String): ByteArray? =
        if (localKey.isBlank()) null else synchronized(lock) { thumbnails[localKey] }

    /**
     * 记录一条本进程录音的真实时长，供时间线里的语音芯片显示。
     *
     * 只接受正数：0 或负数表示「不知道」而不是「0 秒」，界面因此不显示一个编造的值。
     * 时长只属于当前会话，随 [close] 一起清空。
     */
    fun putVoiceDuration(localKey: String, durationMillis: Long) {
        if (localKey.isBlank() || durationMillis <= 0L) return
        synchronized(lock) {
            if (closed) return
            if (voiceDurations[localKey] == durationMillis) return
            voiceDurations[localKey] = durationMillis
            revisionState.intValue++
        }
    }

    /** 本进程记录的语音时长（毫秒）；没有记录时返回 null。 */
    fun voiceDuration(localKey: String): Long? =
        if (localKey.isBlank()) null else synchronized(lock) { voiceDurations[localKey] }

    /** 丢弃一张缩略图（附件被移除时调用），并清零它占用的内存。 */
    fun remove(localKey: String) {
        synchronized(lock) {
            if (removeLocked(localKey)) revisionState.intValue++
        }
    }

    private fun removeLocked(localKey: String): Boolean {
        val removed = thumbnails.remove(localKey) ?: return false
        totalBytes -= removed.size
        removed.fill(0)
        return true
    }

    /** 清空全部缩略图与时长；存储仍可继续使用。 */
    fun clear() {
        synchronized(lock) {
            selectionEpoch++
            if (thumbnails.isEmpty() && voiceDurations.isEmpty()) return
            thumbnails.values.forEach { it.fill(0) }
            thumbnails.clear()
            totalBytes = 0
            voiceDurations.clear()
            revisionState.intValue++
        }
    }

    /**
     * 会话结束：清空内容并拒绝后续写入。
     *
     * 之后迟到的截图/录音回调不会把内容塞回一个已经结束的会话（与桥接层丢弃迟到
     * 附件的语义一致）。
     */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            thumbnails.values.forEach { it.fill(0) }
            thumbnails.clear()
            totalBytes = 0
            voiceDurations.clear()
            revisionState.intValue++
        }
    }

    private fun evictLocked() {
        while (thumbnails.size > MAX_ENTRIES) evictEldestLocked()
        while (totalBytes > MAX_TOTAL_BYTES) evictEldestLocked()
    }

    private fun evictEldestLocked() {
        val iterator = thumbnails.entries.iterator()
        if (!iterator.hasNext()) return
        val eldest = iterator.next()
        iterator.remove()
        totalBytes -= eldest.value.size
        eldest.value.fill(0)
    }

    internal companion object {
        private const val PENDING_SCREEN_PREFIX = "screen-import/"

        /** 条数上界沿用时间线窗口，图片本身仍受原有总字节预算约束。 */
        const val MAX_ENTRIES = AssistantWireBudget.MAX_ENTRIES

        /** 缩略图总预算固定为 4 MiB，避免系统助理进程堆内存随历史增长。 */
        const val MAX_TOTAL_BYTES = 4 * 1024 * 1024
    }
}

/**
 * 会话级 [AssistantLocalPreviews]：会话身份变化时重建，旧存储关闭并清零。
 *
 * 传给它的 key 应当是助理会话身份（例如桥接协议里的 `sessionId`）。key 为 null
 * 时同样提供一个可用的空存储，避免界面层到处判空。
 */
@Composable
internal fun rememberAssistantLocalPreviews(sessionKey: String?): AssistantLocalPreviews {
    val previews = remember(sessionKey) { AssistantLocalPreviews() }
    DisposableEffect(previews) {
        onDispose { previews.close() }
    }
    return previews
}
