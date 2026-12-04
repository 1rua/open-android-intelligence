package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.mobile.push.DevicePushRuntime
import com.openandroidintelligence.mobile.push.EncryptedPushStateStore
import com.openandroidintelligence.mobile.push.PushSystemAccess
import com.openandroidintelligence.mobile.push.PushSectionsTestContent
import com.openandroidintelligence.mobile.push.PushConfiguration
import com.openandroidintelligence.mobile.push.NotificationPushScope
import com.openandroidintelligence.mobile.push.NotificationPushSettings
import com.openandroidintelligence.mobile.push.SmsPushScope
import com.openandroidintelligence.mobile.push.SmsPushSettings
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 推送设置必须串行保存、并以权威快照为准。
 *
 * 缺陷是：两次编辑都在异步刷新之前基于同一份旧快照构造新配置，第二次会覆盖第一次。
 * 例如先收窄通知关键词，再切换总开关，第二个操作必须保留第一个操作的选择。
 * 这里在 `DevicePushRuntime` 上直接复现那条链路，验证修复后的写入口语义。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PushConfigurationSerializationTest {

    @get:Rule val compose = createComposeRule()

    private fun runtime(): DevicePushRuntime = DevicePushRuntime(
        EncryptedPushStateStore("serialization-test", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32) { 1 }, "AES")),
        PushSystemAccess { true },
    )

    @Test
    fun aSecondEditBuiltFromAStaleSnapshotIsRejectedInsteadOfUndoingTheFirst() {
        val runtime = runtime()
        val initial = PushConfiguration(
            notifications = NotificationPushSettings(scope = NotificationPushScope()),
        )
        runtime.configure(initial)
        val stale = runtime.snapshot().configuration

        // 第一次编辑：设置通知关键词。
        val first = stale.copy(notifications = stale.notifications.copy(
            scope = stale.notifications.scope.copy(keywords = setOf("提醒")),
        ))
        runtime.configure(first, expectedConfiguration = stale)
        assertEquals(setOf("提醒"), runtime.snapshot().configuration.notifications.scope.keywords)

        // 旧快照上的第二次编辑必须保留第一次写入的关键词。
        val staleSecond = stale.copy(notifications = stale.notifications.copy(
            enabled = true,
            scope = stale.notifications.scope,
        ))
        val failure = runCatching { runtime.configure(staleSecond, expectedConfiguration = stale) }.exceptionOrNull()
        assertEquals("PUSH_CONFIGURATION_CHANGED", failure?.message)
        assertEquals(setOf("提醒"), runtime.snapshot().configuration.notifications.scope.keywords)
    }

    @Test
    fun anEditBuiltFromTheAuthoritativeSnapshotAppliesBothChanges() {
        val runtime = runtime()
        runtime.configure(PushConfiguration())
        val base = runtime.snapshot().configuration

        val next = base
            .let { it.copy(notifications = it.notifications.copy(scope = it.notifications.scope.copy(keywords = setOf("提醒")))) }
            .let { it.copy(notifications = it.notifications.copy(enabled = true)) }
        runtime.configure(next, expectedConfiguration = base)

        val saved = runtime.snapshot().configuration
        assertEquals(setOf("提醒"), saved.notifications.scope.keywords)
        assertTrue(saved.notifications.enabled)
    }

    @Test
    fun addingSmsChipPersistsItThroughTheProductionSettingsWriter() {
        val runtime = runtime()
        runtime.configure(PushConfiguration(sms = SmsPushSettings(enabled = true)))
        compose.setContent { MaterialTheme { PushSectionsTestContent(runtime, directory = null) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("push-sms-mode-keywords").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("push-sms-mode-keywords").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("push-sms-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("push-sms-input").performTextReplacement("验证码")
        compose.onNodeWithTag("push-sms-add").performClick()
        compose.waitUntil(5_000) { runtime.snapshot().configuration.sms.scope.keywords == setOf("验证码") }
        assertEquals(SmsScopeMode.KEYWORDS, runtime.snapshot().configuration.sms.scope.mode)
    }

    @Test
    fun theSectionDisablesFurtherEditsWhileASaveIsInFlight() {
        // 保存进行中必须禁用控件：这正是“第二次编辑”能被挡在 UI 层的原因之一。
        val runtime = runtime()
        runtime.configure(PushConfiguration(notifications = NotificationPushSettings(enabled = true)))
        val snapshot = runtime.snapshot()
        var commits = 0
        compose.setContent {
            var config by remember { mutableStateOf(snapshot.configuration) }
            MaterialTheme {
                com.openandroidintelligence.mobile.push.NotificationPushSection(
                    config = config,
                    directory = null,
                    saving = true,
                    onConfigurationChange = { commits++; config = it },
                )
            }
        }
        compose.onNodeWithTag("push-notification-enabled").assertIsNotEnabled()
        compose.onNodeWithTag("push-notification-add").assertIsNotEnabled()
        assertEquals(0, commits)
    }

    @Test
    fun theSmsSectionAlsoDisablesFurtherEditsWhileSaving() {
        val runtime = runtime()
        runtime.configure(PushConfiguration(sms = SmsPushSettings(enabled = true, scope = SmsPushScope())))
        val snapshot = runtime.snapshot()
        var commits = 0
        compose.setContent {
            var config by remember { mutableStateOf(snapshot.configuration) }
            MaterialTheme {
                com.openandroidintelligence.mobile.push.SmsPushSection(
                    config = config,
                    directory = null,
                    saving = true,
                    onConfigurationChange = { commits++; config = it },
                )
            }
        }
        compose.onNodeWithTag("push-sms-enabled").assertIsNotEnabled()
        assertEquals(SmsScopeMode.ALL, snapshot.configuration.sms.scope.mode)
        assertEquals(0, commits)
    }
}
