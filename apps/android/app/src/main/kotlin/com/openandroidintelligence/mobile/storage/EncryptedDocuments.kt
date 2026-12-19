package com.openandroidintelligence.mobile.storage

import android.content.Context
import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.AndroidKeystoreOutboxKeyProvider
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import java.io.File
import java.util.Base64

internal fun digestName(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

/** 延用原有文件名、密钥别名和内容校验，避免升级后丢失聊天镜像或附件。 */
class EncryptedDocuments(context: Context, private val scope: String,
    private val keyProvider:com.openandroidintelligence.encrypted.store.AesGcmKeyProvider = AndroidKeystoreOutboxKeyProvider("oai_documents_${digestName(scope)}")) {
    private val root = File(context.noBackupFilesDir, "private-documents/${digestName(scope)}")
    private fun blob(key: String) = AesGcmEncryptedBlobStore(
        FileEncryptedOutboxPersistence(File(root, digestName(key))), keyProvider.getOrCreate())
    @Synchronized fun read(key: String): ByteArray? {
        val bytes = blob(key).readPlaintext() ?: return null
        try {
            val doc = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: error("DOCUMENT_INVALID")
            check(JsonFields.string(doc,"scope") == scope && JsonFields.string(doc,"key") == key) { "DOCUMENT_SCOPE_MISMATCH" }
            return Base64.getDecoder().decode(JsonFields.string(doc,"value") ?: error("DOCUMENT_INVALID"))
        } finally { bytes.fill(0) }
    }
    @Synchronized fun write(key: String, value: ByteArray) {
        require(value.size <= 8 * 1024 * 1024) { "DOCUMENT_QUOTA" }
        blob(key).writePlaintext(Json.canonical(Json.of(mapOf("scope" to scope,"key" to key,
            "value" to Base64.getEncoder().encodeToString(value)))).toByteArray())
    }
    @Synchronized fun delete(key: String) = blob(key).clearCiphertext()
    @Synchronized fun keys(): Set<String> = root.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}")) }.map { file ->
        val bytes = AesGcmEncryptedBlobStore(FileEncryptedOutboxPersistence(file),keyProvider.getOrCreate()).readPlaintext() ?: error("DOCUMENT_INVALID")
        try {
            val doc = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: error("DOCUMENT_INVALID")
            val key = JsonFields.string(doc,"key") ?: error("DOCUMENT_INVALID")
            check(JsonFields.string(doc,"scope") == scope && file.name == digestName(key)) { "DOCUMENT_SCOPE_MISMATCH" }
            key
        } finally { bytes.fill(0) }
    }.toSet()
    @Synchronized fun ciphertextBytes(): Long = root.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
    @Synchronized fun erase() { check(!root.exists() || root.deleteRecursively()) { "DOCUMENT_ERASE_FAILED" }; keyProvider.delete() }
}
