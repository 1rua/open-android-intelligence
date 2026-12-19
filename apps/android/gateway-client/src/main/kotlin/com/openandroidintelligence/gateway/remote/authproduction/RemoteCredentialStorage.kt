package com.openandroidintelligence.gateway.remote.authproduction

import android.util.AtomicFile
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import java.io.FileNotFoundException
import java.io.FileOutputStream

/** 区分首次安装没有文件和已有文件无法读取。后者由调用方按授权边界关闭。 */
internal inline fun <T> AtomicFile.readCredential(missing: (FileNotFoundException) -> T, block: (ByteArray) -> T): T {
    val bytes = try {
        openRead().use { it.readBytes() }
    } catch (failure: FileNotFoundException) {
        return missing(failure)
    }
    return block(bytes)
}

/** 所有失败路径都要撤回未完成的写入，调用方继续处理原异常。 */
internal inline fun AtomicFile.writeCredential(block: (FileOutputStream) -> Unit) {
    val stream = startWrite()
    var committed = false
    try {
        block(stream)
        committed = true
    } finally {
        if (!committed) remoteOperation { failWrite(stream) }.onFailure {
            recordRemoteFailure("REMOTE_CREDENTIAL_ROLLBACK_FAILED", it)
        }
    }
}

internal fun AtomicFile.commitCredential(
    bytes: ByteArray, code: String, commit: (AtomicFile, FileOutputStream) -> Unit,
) {
    try {
        remoteOperation {
            writeCredential { stream ->
                stream.write(bytes)
                commit(this, stream)
                check(baseFile.isFile)
                val committed = openRead().use { it.readBytes() }
                try { check(committed.contentEquals(bytes)) } finally { committed.fill(0) }
            }
        }.getOrElse {
            recordRemoteFailure(code, it)
            throw RemoteRpcException(code)
        }
    } finally {
        bytes.fill(0)
    }
}
