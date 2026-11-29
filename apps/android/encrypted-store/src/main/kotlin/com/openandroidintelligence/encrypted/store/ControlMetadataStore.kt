package com.openandroidintelligence.encrypted.store

import com.openandroidintelligence.control.remote.ControlExecutionStatus
import com.openandroidintelligence.control.remote.ControlMetadataLedger
import com.openandroidintelligence.control.remote.ControlRequestMetadata
import com.openandroidintelligence.control.remote.ControlRequestState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Collections

private const val METADATA_V1 = "OAI_CONTROL_METADATA_V1"
private const val METADATA_V2 = "OAI_CONTROL_METADATA_V2"

/** 重启仅恢复去重事实；执行栅栏之后的不确定请求保守结束，绝不恢复队列或正文。 */
class ControlMetadataStore(private val encrypted: AesGcmEncryptedBlobStore) : ControlMetadataLedger {
    @Volatile
    private var records: Map<String, ControlRequestMetadata> = Collections.unmodifiableMap(restore())

    override fun <T> read(query: (Map<String, ControlRequestMetadata>) -> T): T = query(records)

    @Synchronized
    override fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T {
        val next = records.toMutableMap()
        val result = change(next)
        if (next != records) {
            encrypted.writePlaintext(encode(next))
            // 回调可能持有可写事务，发布前复制，读侧只共享已提交的不可变映射。
            records = Collections.unmodifiableMap(next.toMap())
        }
        return result
    }

    private fun restore(): Map<String, ControlRequestMetadata> {
        val bytes = encrypted.readPlaintext() ?: return emptyMap()
        return try {
            val restored = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val hasScreenConfirmation = when (input.readUTF()) {
                    METADATA_V1 -> false
                    METADATA_V2 -> true
                    else -> error("CONTROL_LEDGER_VERSION_UNSUPPORTED")
                }
                val count = input.readInt()
                check(count >= 0 && count <= bytes.size / 12)
                val items = linkedMapOf<String, ControlRequestMetadata>()
                repeat(count) {
                    val item = ControlRequestMetadata(input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF(),
                        input.readUTF(), ControlRequestState.valueOf(input.readUTF()), ControlExecutionStatus.valueOf(input.readUTF()),
                        input.readBoolean(), input.readUTF().ifEmpty { null }, input.readUTF().ifEmpty { null },
                        screenEffectConfirmed = hasScreenConfirmation && input.readBoolean())
                    check(items.put(item.key, item) == null)
                }
                check(input.available() == 0)
                items.mapValues { (_, item) -> item.settleInterrupted("PROCESS_RESTARTED") }
            }
            // 恢复裁决本身也先持久，不能让下次启动重新解释同一事实。
            encrypted.writePlaintext(encode(restored))
            restored
        } catch (_: Exception) { throw IllegalStateException("CONTROL_LEDGER_UNAVAILABLE") }
        finally { bytes.fill(0) }
    }

    private fun encode(items: Map<String, ControlRequestMetadata>): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeUTF(METADATA_V2); out.writeInt(items.size)
            items.values.forEach { item ->
                out.writeUTF(item.ownerKey); out.writeUTF(item.requestId); out.writeUTF(item.taskSessionId)
                out.writeUTF(item.operation); out.writeUTF(item.parameterDigest); out.writeUTF(item.state.name)
                out.writeUTF(item.execution.name); out.writeBoolean(item.executionFence)
                out.writeUTF(item.cancellationTarget.orEmpty()); out.writeUTF(item.errorCode.orEmpty())
                out.writeBoolean(item.screenEffectConfirmed)
            }
        }
        bytes.toByteArray()
    }
}
