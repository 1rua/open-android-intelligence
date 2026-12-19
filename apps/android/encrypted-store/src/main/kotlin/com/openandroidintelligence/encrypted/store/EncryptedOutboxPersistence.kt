package com.openandroidintelligence.encrypted.store

import java.io.File

/** Persistence seam. Implementations must point at app-private no-backup data. */
interface EncryptedOutboxPersistence {
    fun read(): ByteArray?
    fun write(ciphertext: ByteArray)
    fun clear()
}

class InMemoryOutboxPersistence : EncryptedOutboxPersistence {
    var bytes: ByteArray? = null
        private set

    override fun read(): ByteArray? = bytes?.copyOf()

    override fun write(ciphertext: ByteArray) {
        bytes = ciphertext.copyOf()
    }

    override fun clear() {
        bytes?.fill(0)
        bytes = null
    }
}

/** Ciphertext-only file adapter suitable for a Context.noBackupFilesDir child. */
class FileEncryptedOutboxPersistence(private val file: File) : EncryptedOutboxPersistence {
    override fun read(): ByteArray? = if (file.isFile) file.readBytes() else null

    override fun write(ciphertext: ByteArray) {
        file.parentFile?.mkdirs()
        val parent = file.parentFile ?: file.absoluteFile.parentFile ?: error("outbox file has no parent")
        val temporary = File(parent, "${file.name}.tmp")
        java.io.FileOutputStream(temporary).use { output -> output.write(ciphertext); output.fd.sync() }
        check(temporary.renameTo(file)) { "unable to atomically persist encrypted file" }
    }

    override fun clear() {
        check(!file.isFile || file.delete()) { "unable to remove encrypted outbox" }
        File(file.parentFile, "${file.name}.tmp").let { check(!it.exists() || it.delete()) }
    }
}
