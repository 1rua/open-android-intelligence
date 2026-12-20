package com.openandroidintelligence.mobile.phone

import android.content.Context
import android.util.Log
import com.openandroidintelligence.mobile.BuildConfig
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NotificationPolicySnapshot(
    val revision: Long,
    val packageIds: List<String>,
    val installed: Boolean = true,
)

data class NotificationPolicyUpdate(val expectedRevision: Long, val packageIds: List<String>)

sealed interface NotificationPolicyUpdateOutcome {
    data class Accepted(val snapshot: NotificationPolicySnapshot) : NotificationPolicyUpdateOutcome
    data class Rejected(val reason: String) : NotificationPolicyUpdateOutcome
}

interface NotificationSelection {
    fun snapshot(): NotificationPolicySnapshot
    fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome
}

/** 读取范围只包含用户在本机选择的包名，不缓存通知内容。 */
interface ObservableNotificationSelection : NotificationSelection {
    fun observe(): kotlinx.coroutines.flow.StateFlow<NotificationPolicySnapshot>
}

class NotificationScope(context: Context) : ObservableNotificationSelection {
    private val prefs = context.getSharedPreferences("phone_notification_scope", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(load(File(context.noBackupFilesDir, "notification-read-policy.bin")))

    override fun snapshot(): NotificationPolicySnapshot = current.value
    override fun observe() = current.asStateFlow()

    @Synchronized
    override fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return NotificationPolicyUpdateOutcome.Rejected("PHONE_CONTROL_DISABLED")
        val before = current.value
        if (request.expectedRevision != before.revision) return NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE")
        val packages = request.packageIds.toSortedSet()
        if (packages.size != request.packageIds.size || packages.any { it.isBlank() || it.trim() != it }) {
            return NotificationPolicyUpdateOutcome.Rejected("INVALID_PACKAGE_IDS")
        }
        val next = NotificationPolicySnapshot(before.revision + 1, packages.toList())
        if (!prefs.edit().putLong("revision", next.revision).putStringSet("packages", packages).commit()) {
            current.value = before.copy(installed = false, packageIds = emptyList())
            return NotificationPolicyUpdateOutcome.Rejected("LOCAL_POLICY_SAVE_FAILED")
        }
        current.value = next
        return NotificationPolicyUpdateOutcome.Accepted(next)
    }

    private fun load(previous: File): NotificationPolicySnapshot = try {
        val packages = prefs.getStringSet("packages", null)?.sorted() ?: readPrevious(previous)
        // 旧名单仍属于本机用户，未提供手机控制的版本不得导出或改写。
        NotificationPolicySnapshot(prefs.getLong("revision", 0L), packages, installed = BuildConfig.ALLOW_PHONE_CONTROL)
    } catch (failure: IOException) {
        unavailable(failure)
    } catch (failure: IllegalArgumentException) {
        unavailable(failure)
    } catch (failure: ClassCastException) {
        unavailable(failure)
    }

    private fun unavailable(failure: Exception): NotificationPolicySnapshot {
        Log.w("NotificationScope", "LOCAL_POLICY_CORRUPTED:" + failure.javaClass.simpleName)
        return NotificationPolicySnapshot(0, emptyList(), installed = false)
    }

    private fun readPrevious(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return DataInputStream(file.inputStream().buffered()).use { input ->
            require(input.readField() == "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_READ_POLICY_V1")
            input.readLong()
            require(input.readUnsignedByte() in 0..1)
            // 旧版允许列表的序号为零。拒绝把其他规则解释成允许列表。
            require(input.readUnsignedByte() == 0)
            input.readLong()
            val count = input.readInt()
            require(count in 0..10_000)
            val packages = List(count) { input.readField() }
            require(input.read() == -1 && packages.all(String::isNotBlank))
            packages
        }
    }

    private fun DataInputStream.readField(): String {
        val length = readInt()
        require(length in 0..1024)
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(ByteArray(length).also(::readFully))).toString()
    }
}
