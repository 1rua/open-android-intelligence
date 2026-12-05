package com.openandroidintelligence.mobile.assistant

import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor

internal fun Bundle.parcelFileDescriptor(key: String): ParcelFileDescriptor? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelable(key, ParcelFileDescriptor::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelable<ParcelFileDescriptor>(key)
    }

/** 读取声明的字节数，并拒绝过短或过长的附件。 */
internal fun readAssistantAttachmentBytes(fd: ParcelFileDescriptor, size: Int): ByteArray {
    val buffer = ByteArray(size)
    var complete = false
    try {
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
            var offset = 0
            while (offset < size) {
                val count = stream.read(buffer, offset, size - offset)
                check(count > 0) { "CONTENT_LENGTH_MISMATCH" }
                offset += count
            }
            check(stream.read() == -1) { "CONTENT_LENGTH_MISMATCH" }
        }
        complete = true
        return buffer
    } finally {
        if (!complete) buffer.fill(0)
    }
}
