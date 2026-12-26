package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.conversation.data.remote.RemoteDraftSettings
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 只保存真实会话及创建结果未知的原请求尚待确认的首发设置。认证代次、双方指纹与工作区共同限制恢复范围。 */
internal class RemoteDraftRecovery(
    context: Context,
    local: ConversationScope,
    target: WorkspaceConnection,
    key: AesGcmKeyProvider?,
) : RemoteDraftSettings.Storage {
    private val scope = "remote-first-prompt-v1:" + Json.canonical(Json.of(listOf(
        local.profileId, local.gatewayId, local.accountId, local.installId, target.account.epoch,
        target.peer.localFingerprint, target.peer.peerFingerprint, target.peer.role.name,
    )))
    private val documents = if (key == null) EncryptedDocuments(context, scope) else EncryptedDocuments(context, scope, key)

    override suspend fun load(): Map<String, RemoteDraftSettings.Selection> = withContext(Dispatchers.IO) {
        val bytes = documents.read("pending") ?: return@withContext emptyMap()
        val root = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: error("REMOTE_DRAFT_INVALID")
        JsonFields.objects(root, "entries").associate { row ->
            val id = JsonFields.string(row, "id") ?: error("REMOTE_DRAFT_INVALID")
            val model = JsonFields.string(row, "model")?.let { name ->
                RemoteModelSelection(ModelKey(name, JsonFields.string(row, "provider")), JsonFields.string(row, "effort"))
            }
            val choice = RemoteDraftSettings.Selection(model, JsonFields.string(row, "permission"))
            check(!choice.complete) { "REMOTE_DRAFT_INVALID" }
            id to choice
        }
    }

    override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) = withContext(Dispatchers.IO) {
        val entries = records.map { (id, choice) ->
            mapOf("id" to id, "model" to choice.model?.key?.modelId, "provider" to choice.model?.key?.providerId,
                "effort" to choice.model?.effortId, "permission" to choice.permission)
        }
        documents.write("pending", Json.canonical(Json.of(mapOf("entries" to entries))).toByteArray())
    }
}
