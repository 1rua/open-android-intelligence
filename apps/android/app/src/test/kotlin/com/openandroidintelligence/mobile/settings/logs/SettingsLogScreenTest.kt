package com.openandroidintelligence.mobile.settings.logs

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.mobile.diagnostics.AuditEventSummary
import com.openandroidintelligence.mobile.diagnostics.AuditOutcome
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySource
import com.openandroidintelligence.mobile.diagnostics.AuditSummaryStatus
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.diagnostics.RuntimeCrashDetails
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeStackFrame
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN")
class SettingsLogScreenTest {
    @get:Rule val compose = createComposeRule()
    private val now = Instant.parse("2026-12-04T10:00:00Z")
    private val crash = RuntimeLogRecord(
        now, RuntimeLogLevel.ERROR, RuntimeLogEvent.UNCAUGHT_EXCEPTION, RuntimeLogProcess.MAIN, crash = RuntimeCrashDetails(
            "java.lang.IllegalStateException", listOf(RuntimeStackFrame("example.Worker", "dispatch", 42)),
        ),
    )
    private val audit = AuditSummarySnapshot(
        listOf(AuditEventSummary(now, AuditSummarySource.PLATFORM, "invoke", AuditOutcome.DENIED)), AuditSummaryStatus.BROKEN, 2, 3,
    )
    private var tab by mutableStateOf(SettingsLogTab.RUNTIME)
    private var filter by mutableStateOf(RuntimeLogFilter())
    private var snapshot by mutableStateOf(RuntimeLogSnapshot(listOf(crash, crash.copy(level = RuntimeLogLevel.INFO,
        event = RuntimeLogEvent.SESSION_ACTIVATED, crash = null))))
    private var operations by mutableStateOf(SettingsLogOperations())
    private var clearCalls = 0
    private var export: SettingsLogPayload? = null

    @Test
    fun narrowLargeFontSidebarFiltersShowsStackAndExportsCurrentTab() {
        render(SettingsPresentation.SIDEBAR, fontScale = 1.8f)
        compose.onNodeWithText("运行日志").assertIsSelected()
        scrollTo("最低级别：全部")
        compose.onNodeWithText("最低级别：全部").performClick()
        compose.onNodeWithText("WARN 及以上").performClick()
        scrollTo("筛选关键词")
        compose.onNodeWithText("筛选关键词").performTextInput("WoRkEr")
        scrollTo("example.Worker.dispatch:42")
        compose.onNodeWithText("example.Worker.dispatch:42").assertIsDisplayed()
        scrollTo("导出日志")
        compose.onNodeWithText("导出日志").performClick()
        assertEquals(RuntimeLogLevel.WARN, (export as SettingsLogPayload.Runtime).minimumLevel)
        assertEquals(listOf(crash), (export as SettingsLogPayload.Runtime).records)
        compose.onNodeWithText("审计日志").performClick().assertIsSelected()
        scrollTo("首处异常（非空行序号）：3")
        compose.onNodeWithText("首处异常（非空行序号）：3").assertIsDisplayed()
        scrollTo("导出日志")
        compose.onNodeWithText("导出日志").performClick()
        assertEquals(SettingsLogPayload.Audit(audit), export)
        compose.onNodeWithText("运行日志").performClick()
        scrollTo("最低级别：WARN 及以上")
        compose.onNodeWithText("最低级别：WARN 及以上").assertIsDisplayed()
    }

    @Test
    fun clearRequiresConfirmationAndOnlyClearsRuntime() {
        render(SettingsPresentation.SCREEN)
        compose.onNodeWithText("清空运行日志").performClick()
        compose.onNodeWithText("清空运行日志？").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, clearCalls)
        compose.onNodeWithText("清空运行日志").performClick()
        compose.onNode(hasText("清空运行日志") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("运行日志已清空。").assertIsDisplayed()
        assertEquals(1, clearCalls)
        compose.onNodeWithText("审计日志").performClick()
        compose.onNodeWithText("清空运行日志").assertDoesNotExist()
        scrollTo("invoke")
        compose.onNodeWithText("invoke").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun englishLabelsAreLocalised() {
        render(SettingsPresentation.SCREEN)
        compose.onNodeWithText("Runtime logs").assertIsSelected()
        compose.onNodeWithText("Audit logs").performClick().assertIsSelected()
        scrollTo("Chain integrity: Broken chain or damaged records")
        compose.onNodeWithText("Chain integrity: Broken chain or damaged records").assertIsDisplayed()
    }

    private fun render(presentation: SettingsPresentation, fontScale: Float = 1f) {
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale)
            CompositionLocalProvider(LocalDensity provides density) {
                Box(Modifier.width(280.dp)) {
                    MaterialTheme {
                        SettingsLogScreen(
                            page = SettingsLogPageState(tab, true, filter.project(snapshot, runtimeEventLabels()), audit, filter, operations),
                            presentation = presentation,
                            onBack = {},
                            onTabSelected = { tab = it },
                            onFilterChanged = { filter = it },
                            onClear = ::clearRuntime,
                            onExport = { export = it },
                        )
                    }
                }
            }
        }
    }

    private fun clearRuntime() {
        clearCalls++
        snapshot = RuntimeLogSnapshot(emptyList())
        operations = SettingsLogOperations(notice = SettingsLogNotice.CLEARED)
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
    }
}
