package com.openandroidintelligence.mobile.settings.logs

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Clock
import java.util.UUID

private const val SNAPSHOT_TTL_MILLIS = 15 * 60 * 1000L

// 设置页只在主进程使用，多个页面实例共享同一个进程内锁。
private val exportFilesLock = Any()

@JvmInline
internal value class SettingsLogExportId private constructor(val value: String) {
    companion object {
        private val format = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun create() = SettingsLogExportId(UUID.randomUUID().toString())

        fun restore(value: Any?): SettingsLogExportId? = (value as? String)
            ?.takeIf(format::matches)
            ?.let(::SettingsLogExportId)
    }
}

// 仅暂存已经投影为安全字段的导出文本。所有方法由调用者在后台执行。
internal class SettingsLogExportStore(
    noBackupFilesDir: () -> File,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val directory by lazy { File(noBackupFilesDir(), "settings-log-exports") }
    private val temporary get() = File(directory, "staging.tmp")

    fun stage(id: SettingsLogExportId, document: SettingsLogDocument, appInfo: () -> SettingsLogAppInfo): Boolean =
        withFiles(false) {
            pruneExpired(clock.millis())
            Files.createDirectories(directory.toPath())
            val target = snapshot(id)
            if (target.exists()) return@withFiles false
            writeSnapshot(target, document, appInfo())
            true
        }

    fun pruneAndCheck(id: SettingsLogExportId?): Boolean = withFiles(false) {
        val now = clock.millis()
        pruneExpired(now)
        id == null || usable(snapshot(id), now)
    }

    fun save(id: SettingsLogExportId, open: () -> OutputStream?): Boolean = logExportIo(false) {
        val claimed = claim(id) ?: return@logExportIo false
        try {
            claimed.inputStream().use { input ->
                val output = open() ?: return@logExportIo false
                output.use { input.copyTo(it) }
            }
            true
        } finally {
            Files.deleteIfExists(claimed.toPath())
        }
    }

    // 在私有目录原子取走请求文件，复制到 SAF 时不占用其他导出请求的锁。
    private fun claim(id: SettingsLogExportId): File? = synchronized(exportFilesLock) {
        val staged = snapshot(id).toPath()
        if (!usable(staged.toFile(), clock.millis())) {
            Files.deleteIfExists(staged)
            return@synchronized null
        }
        Files.move(staged, File(directory, "${id.value}.claimed").toPath(), ATOMIC_MOVE).toFile()
    }

    fun discard(id: SettingsLogExportId): Boolean = withFiles(false) {
        Files.deleteIfExists(snapshot(id).toPath())
        true
    }

    private fun writeSnapshot(target: File, document: SettingsLogDocument, appInfo: SettingsLogAppInfo) {
        val staging = temporary
        try {
            FileOutputStream(staging).use { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                document.writeTo(writer, appInfo)
                writer.flush()
                output.fd.sync()
            }
            Files.move(staging.toPath(), target.toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    private fun pruneExpired(now: Long) {
        if (Files.notExists(directory.toPath())) return
        val files = directory.listFiles() ?: throw IOException("暂存目录无法读取")
        Files.deleteIfExists(temporary.toPath())
        files.filter { file -> file.isExportSnapshot() && !usable(file, now) }
            .forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun File.isExportSnapshot(): Boolean = (extension == "txt" || extension == "claimed") &&
        SettingsLogExportId.restore(nameWithoutExtension) != null

    private fun snapshot(id: SettingsLogExportId) = File(directory, "${id.value}.txt")

    private fun usable(file: File, now: Long): Boolean =
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            file.length() > 0 &&
            now - file.lastModified() in 0L until SNAPSHOT_TTL_MILLIS

    private fun <T> withFiles(fallback: T, operation: () -> T): T =
        logExportIo(fallback) { synchronized(exportFilesLock, operation) }
}

// 文件访问失败只返回固定结果，避免路径和提供方异常出现在错误提示中。
private fun <T> logExportIo(fallback: T, operation: () -> T): T = runCatching(operation).getOrElse { failure ->
    when (failure) {
        is IOException, is SecurityException, is IllegalArgumentException -> fallback
        else -> throw failure
    }
}
