package com.openandroidintelligence.conversation.workbench

import android.app.Activity
import android.content.Context
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlin.test.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 验证系统数字助手宿主（仅提供 LifecycleOwner 与 SavedStateRegistryOwner，
 * 缺少 OnBackPressedDispatcherOwner）打开同窗口 Diff 浮层不崩溃且可经关闭按钮关闭。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FileDiffOverlayNoBackOwnerTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun overlayDiffSheetOpensAndClosesWithoutOnBackPressedDispatcherOwner() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val host = NoBackOwnerComposeHost(controller.get())
        var observedBackOwner: OnBackPressedDispatcherOwner? = null
        val summary = sampleOverlaySummary()

        controller.get().setContentView(host)
        host.setContent {
            observedBackOwner = LocalOnBackPressedDispatcherOwner.current
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    val state = rememberFileDiffSheetState()
                    FileDiffSheetHost(
                        state = state,
                        useModalBottomSheet = false,
                        modifier = Modifier.fillMaxSize(),
                    ) { openFileDiff ->
                        TurnFileChangesCard(summary = summary, onOpenDiff = openFileDiff)
                    }
                }
            }
        }
        host.resume()
        compose.waitForIdle()

        // 确认宿主确实没有 OnBackPressedDispatcherOwner，真实还原 VoiceInteractionSession 环境。
        assertNull(observedBackOwner)

        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("apps/android/Main.kt")
        compose.onNodeWithText("+fun main() {}").assertIsDisplayed()

        compose.onNodeWithTag(FileDiffSheetTags.CLOSE_BUTTON).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertDoesNotExist()

        host.destroy()
        controller.destroy()
    }

    private fun sampleOverlaySummary(): TurnFileChangeSummary = TurnFileChangeSummary(
        files = listOf(
            FileChangeEntry(
                path = "apps/android/Main.kt",
                kind = FileChangeKind.CREATE,
                addedLines = 1,
                removedLines = 0,
                unifiedDiff = "--- /dev/null\n+++ b/apps/android/Main.kt\n@@ -0,0 +1,1 @@\n+fun main() {}",
            ),
        ),
        totalAddedLines = 1,
        totalRemovedLines = 0,
    )
}

private class NoBackOwnerComposeHost(context: Context) :
    FrameLayout(context),
    LifecycleOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val composeView = ComposeView(context)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    init {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        setViewTreeLifecycleOwner(this)
        setViewTreeSavedStateRegistryOwner(this)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        composeView.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        addView(composeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setContent(content: @androidx.compose.runtime.Composable () -> Unit) {
        composeView.setContent(content)
    }

    fun resume() {
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
    }
}
