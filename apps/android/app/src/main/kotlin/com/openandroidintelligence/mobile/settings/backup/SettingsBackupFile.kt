package com.openandroidintelligence.mobile.settings.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 按原有上限读取外部 UTF-8 备份文件。 */
internal object SettingsBackupFile {
    private const val MAX_BYTES = 2 * 1_024 * 1_024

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
