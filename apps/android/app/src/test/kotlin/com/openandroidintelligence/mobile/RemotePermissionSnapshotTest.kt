package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.todos
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemotePermissionSnapshotTest : RemoteRuntimeRedesignTestSupport() {
    private val cleared = obj("options" to emptyList<Any>())
    private val mode = obj("currentValue" to "danger-full-access")
    private val readCleared = obj("permissions" to obj("currentValue" to "danger-full-access", "options" to emptyList<Any>()))

    @Test fun `切换权限期间会话快照撤回全部选项再仅更新当前值不能恢复旧目录`() =
        verifyDirectory(snapshot = cleared)
    @Test fun `会话快照清空目录后回读仅含当前模式时不取旧缓存`() =
        verifyDirectory(snapshot = cleared, readback = obj("permissions" to mode))
    @Test fun `仅更新当前值后确认回读的空目录优先于继承的旧列表`() =
        verifyDirectory(readback = readCleared)
    @Test fun `控制流只更新模式也不能覆盖随后确认的空目录`() =
        verifyDirectory(control = true, readback = readCleared)
    @Test fun `会话快照清空后控制流的单独模式更新不能恢复旧目录`() =
        verifyDirectory(snapshot = cleared, control = true)
    @Test fun `控制流整项撤销后单独模式更新不能恢复旧目录`() =
        verifyDirectory(revokeControl = true, control = true)
    @Test fun `确认回读整项撤销时不沿用旧目录`() =
        verifyDirectory(readback = obj("permissions" to null))

    @Test fun `回读模式不匹配时仍采用明确撤回的目录并显示失败`() =
        verifyDirectory(readback = obj("permissions" to obj("currentValue" to "workspace-write", "options" to emptyList<Any>())),
            expected = "workspace-write")

    @Test fun `命令与回读都未确认当前值时保留失败并撤回空目录`() = verifyMissingConfirmation(cleared)

    @Test fun `命令未确认当前值且回读整项为空时移除旧选项`() = verifyMissingConfirmation(JsonValue.JNull)

    private fun verifyMissingConfirmation(projection: JsonValue) = runBlocking {
        openPrimary()
        awaitQuick { it.snapshot.permission?.options?.size == 2 }
        connection.chatReply = { method, _ ->
            when (method) {
                "commands/execute" -> obj("result" to obj("kind" to "success"))
                "session/projections" -> obj("values" to obj("permissions" to projection))
                else -> null
            }
        }
        runtime.selectPermissionPreset("danger-full-access").finish()
        val state = runtime.quickControlState.value
        assertEquals("REMOTE_PERMISSION_NOT_CONFIRMED", state.permissionError)
        assertEquals(emptyList<String>(), state.snapshot.permission?.options?.map { it.value })
        assertTrue(state.snapshot.permission?.optionsReported == true)
        assertEquals(null, requireNotNull(runtime.repository).metadata.draftPermission)
    }

    @Test fun `回读撤回目录之后仅推送当前值不再沿用撤回前的会话快照`() = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val stream = channel.awaitStream("session/follow")
        awaitQuick { it.snapshot.permission?.options?.size == 2 }
        suspend fun snapshot(cursor: Int, permission: JsonValue) {
            val values = obj("permissions" to permission, "todos" to todos("同步$cursor"))
            channel.emitFrame(stream, obj("type" to "snapshot", "cursor" to cursor,
                "records" to emptyList<Any>(), "projections" to obj("values" to values)))
            awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "同步$cursor" }
        }
        snapshot(1, RemoteRuntimeRedesignTestData.permissions("workspace-write"))
        connection.chatReply = { method, _ ->
            when (method) {
                "commands/execute" -> obj("result" to obj("kind" to "success"))
                "session/projections" -> obj("values" to readCleared)
                else -> null
            }
        }
        runtime.selectPermissionPreset("danger-full-access").finish()
        assertTrue(runtime.quickControlState.value.snapshot.permission?.options?.isEmpty() == true)
        snapshot(2, obj("currentValue" to "read-only"))
        val result = requireNotNull(runtime.quickControlState.value.snapshot.permission)
        assertEquals("read-only", result.currentPreset)
        assertTrue(result.options.isEmpty())
        assertEquals(null, requireNotNull(runtime.repository).metadata.draftPermission)
    }

    // 由同一帧内的待办确认每次推送都已到达，防止连续快照被合并。
    private suspend fun FakeChannel.push(stream: OpenStream?, cursor: Int, permission: JsonValue) {
        val tasks = todos("回执$cursor")
        if (stream != null) {
            val values = obj("permissions" to permission, "todos" to tasks)
            emitFrame(stream, obj("type" to "snapshot", "cursor" to cursor,
                "records" to emptyList<Any>(), "projections" to obj("values" to values)))
        } else {
            val changes = listOf(obj("key" to "permissions", "val" to permission), obj("key" to "todos", "val" to tasks))
            val event = obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to changes)
            awaitControls().forEach { emitFrame(it, event) }
        }
        val pending = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "回执$cursor" }
        assertTrue(pending.snapshot.permission?.busy == true)
    }

    private fun verifyDirectory(
        snapshot: JsonValue? = null, control: Boolean = false, revokeControl: Boolean = false, readback: JsonValue = obj(),
        expected: String = "danger-full-access",
    ) = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val stream = channel.awaitStream("session/follow")
        awaitQuick { it.snapshot.permission?.options?.size == 2 }
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.chatReply = { method, _ ->
            when (method) {
                "commands/execute" -> {
                    waiting.complete(Unit)
                    release.await()
                    obj("result" to obj("kind" to "success", "currentValue" to "danger-full-access"))
                }
                "session/projections" -> obj("values" to readback)
                else -> null
            }
        }
        val request = runtime.selectPermissionPreset("danger-full-access")
        try {
            withTimeout(TEST_TIMEOUT) { waiting.await() }
            if (snapshot != null) channel.push(stream, 1, snapshot)
            if (revokeControl) channel.push(null, 1, JsonValue.JNull)
            channel.push(if (control) null else stream, 2, obj("currentValue" to "read-only"))
        } finally {
            release.complete(Unit)
        }
        request.finish()
        val result = requireNotNull(runtime.quickControlState.value.snapshot.permission)
        assertEquals(expected, result.currentPreset)
        val error = if (expected == "danger-full-access") null else "REMOTE_PERMISSION_NOT_CONFIRMED"
        assertEquals(error, result.error)
        assertTrue(result.optionsReported)
        assertEquals(emptyList<String>(), result.options.map { it.value })
    }
}
