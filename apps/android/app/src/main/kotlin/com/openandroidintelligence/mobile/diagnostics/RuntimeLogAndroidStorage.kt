package com.openandroidintelligence.mobile.diagnostics

import android.system.ErrnoException
import com.openandroidintelligence.encrypted.store.DirectoryDurability
import java.io.File
import java.io.IOException

/** Android 通过目录文件描述符确认原子替换已持久化。 */
internal fun syncLogDirectoryAndroid(directory: File) {
    try {
        DirectoryDurability.sync(directory)
    } catch (failure: ErrnoException) {
        throw IOException("RUNTIME_LOG_DIRECTORY_SYNC_FAILED", failure)
    }
}
