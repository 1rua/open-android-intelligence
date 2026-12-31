package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteDraftSettings
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.data.remote.RemoteSessionRow
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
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
    private val acp = target.carrier is AcpSessionCarrier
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
            val choice = restoreSelection(model, JsonFields.string(row, "permission"), JsonFields.string(row, "acpMode"))
                .copy(
                    preparedSession = JsonFields.obj(JsonFields.field(row, "preparedSession"))?.let(::decodePreparedSession),
                    preparedOutcomeUnknown = JsonFields.bool(row, "preparedOutcomeUnknown") == true,
                )
            check(id.startsWith("creation:") || choice.preparedSession == null && !choice.preparedOutcomeUnknown) {
                "REMOTE_DRAFT_INVALID"
            }
            check(choice.needsStorage) { "REMOTE_DRAFT_INVALID" }
            id to choice
        }
    }

    private fun decodePreparedSession(value: JsonValue.JObject): RemoteSessionRow =
        RemoteSessionRow(
            JsonFields.string(value, "id")?.takeIf(String::isNotBlank) ?: error("REMOTE_DRAFT_INVALID"),
            JsonFields.string(value, "title").orEmpty(),
            JsonFields.long(value, "createdAt") ?: error("REMOTE_DRAFT_INVALID"),
            JsonFields.long(value, "updatedAt") ?: error("REMOTE_DRAFT_INVALID"),
        )

    private fun restoreSelection(
        model: RemoteModelSelection?, permission: String?, acpMode: String?,
    ): RemoteDraftSettings.Selection {
        if (!acp) return RemoteDraftSettings.Selection(model, permission)
        if (permission == null) return RemoteDraftSettings.Selection(model, acpMode)
        // 旧版只有这两个裸值写入宿主预设。与其同名或自带前缀的原生模式曾额外转义一次。
        val oldPresets = setOf("workspace-write", "danger-full-access")
        val mode = permission.removePrefix("acp-mode:")
        // 旧版不会给普通模式加前缀。来源不明的记录须先由用户确认，不能解码成另一个模式。
        val unknownPrefix = mode != permission && mode !in oldPresets && !mode.startsWith("acp-mode:")
        if (permission in oldPresets || unknownPrefix) {
            return RemoteDraftSettings.Selection(model, permission, legacyAcpPreset = true)
        }
        return RemoteDraftSettings.Selection(model, mode)
    }

    override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) = withContext(Dispatchers.IO) {
        val entries = records.map { (id, choice) ->
            // 原生模式使用独立字段，合法模式名不再与旧宿主预设或转义前缀混淆。
            val native = acp && !choice.legacyAcpPreset
            mapOf("id" to id, "model" to choice.model?.key?.modelId, "provider" to choice.model?.key?.providerId,
                "effort" to choice.model?.effortId, "permission" to choice.permission.takeUnless { native },
                "acpMode" to choice.permission.takeIf { native },
                "preparedOutcomeUnknown" to choice.preparedOutcomeUnknown.takeIf { it },
                "preparedSession" to choice.preparedSession?.let {
                    mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt, "updatedAt" to it.updatedAt)
                })
        }
        documents.write("pending", Json.canonical(Json.of(mapOf("entries" to entries))).toByteArray())
    }
}
