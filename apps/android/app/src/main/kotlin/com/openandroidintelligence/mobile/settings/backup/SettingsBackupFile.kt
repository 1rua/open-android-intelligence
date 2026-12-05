package com.openandroidintelligence.mobile.settings.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 导出与导入共用整份 UTF-8 文件的字节上限。 */
internal object SettingsBackupFile {
    private const val MAX_MIB = 2
    private const val MAX_BYTES = MAX_MIB * 1_024 * 1_024

    fun requireExportFits(text: String) {
        // 已超限的字符串无需分配 UTF-8 字节数组。
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            throw SettingsBackupFormatException(
                "备份文件超过 $MAX_MIB MiB。", // i18n-ignore: 导出超限提示读取资源
                BackupFormatErrorCode.FILE_TOO_LARGE,
                listOf(MAX_MIB.toString()),
            )
        }
    }

    fun readText(input: InputStream): String {
        // 分块读取兼容 Android 12，并在超限前停止扩张缓冲区。
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1_024)
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            if (read > MAX_BYTES - buffer.size()) {
                throw SettingsBackupFormatException(
                    "文件过大，不是本 App 导出的设置文件。", // i18n-ignore: 保留原导入提示的兼容消息
                    BackupFormatErrorCode.FILE_TOO_LARGE,
                )
            }
            buffer.write(chunk, 0, read)
        }
        return buffer.toString(Charsets.UTF_8.name())
    }
}
