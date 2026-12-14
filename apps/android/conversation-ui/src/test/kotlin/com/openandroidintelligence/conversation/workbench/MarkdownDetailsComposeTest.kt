package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Markdown `<details>` / `<summary>` 折叠块 Compose 渲染与交互回归测试。
 * 验证默认折叠/展开、缺省标题资源、嵌套内容、同消息多块/嵌套块独立状态、流式更新与动效降级。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownDetailsComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private fun mountMarkdown(
        markdown: String,
        isStreaming: Boolean = false,
        motionPolicy: MotionPolicy = MotionPolicy(),
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides motionPolicy) {
                MaterialTheme {
                    MarkdownDocumentView(
                        blocks = MarkdownParser.parse(markdown),
                        isStreaming = isStreaming,
                    )
                }
            }
        }
    }

    @Test
    fun defaultCollapsedDetailsExpandsAndCollapsesOnHeaderClick() {
        mountMarkdown(
            """
            下面是折叠内容测试，请点击标题：
            <details>
            <summary>点击展开：折叠内容</summary>
            这里是折叠区域中的 **Markdown** 内容。
            - 第一项
            - 第二项
            </details>
            如果你看到的是 `<details>` 等原始标签，说明未渲染。
            """.trimIndent(),
        )

        compose.onNodeWithText("下面是折叠内容测试，请点击标题：").assertIsDisplayed()
        compose.onNodeWithText("点击展开：折叠内容").assertIsDisplayed()
        compose.onNodeWithText("第一项").assertDoesNotExist()
        compose.onNodeWithText("第二项").assertDoesNotExist()
        // 行内代码中的 `<details>` 仍原样保留在尾段文本里
        compose.onNodeWithText("<details>", substring = true).assertIsDisplayed()

        compose.onNodeWithText("点击展开：折叠内容").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("这里是折叠区域中的 Markdown 内容。").assertIsDisplayed()
        compose.onNodeWithText("第一项").assertIsDisplayed()
        compose.onNodeWithText("第二项").assertIsDisplayed()

        compose.onNodeWithText("点击展开：折叠内容").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("第一项").assertDoesNotExist()
    }

    @Test
    fun detailsOpenAttributeStartsExpandedAndCanBeCollapsed() {
        mountMarkdown(
            """
            <details open>
            <summary>默认展开标题</summary>
            默认可见正文
            </details>
            """.trimIndent(),
        )

        compose.onNodeWithText("默认展开标题").assertIsDisplayed()
        compose.onNodeWithText("默认可见正文").assertIsDisplayed()

        compose.onNodeWithText("默认展开标题").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("默认可见正文").assertDoesNotExist()
    }

    @Test
    fun omittedSummaryDisplaysResourceDefaultTitle() {
        val defaultTitle = RuntimeEnvironment.getApplication()
            .getString(UiR.string.conv_md_details_default_summary)
        mountMarkdown(
            """
            <details>
            无标题折叠正文
            </details>
            """.trimIndent(),
        )

        compose.onNodeWithText(defaultTitle).assertIsDisplayed()
        compose.onNodeWithText("无标题折叠正文").assertDoesNotExist()

        compose.onNodeWithText(defaultTitle).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("无标题折叠正文").assertIsDisplayed()
    }

    @Test
    fun multipleSiblingAndNestedDetailsMaintainIndependentExpandedState() {
        mountMarkdown(
            """
            <details>
            <summary>查看详情</summary>
            第一块正文
            </details>

            <details>
            <summary>查看详情</summary>
            第二块正文
            </details>

            <details>
            <summary>外层折叠</summary>
            <details>
            <summary>内层一</summary>
            内层一正文
            </details>
            <details>
            <summary>内层二</summary>
            内层二正文
            </details>
            </details>
            """.trimIndent(),
        )

        // 点击第一张同名折叠卡，仅第一块展开，第二块仍保持折叠
        compose.onAllNodesWithText("查看详情")[0].performClick()
        compose.waitForIdle()
        compose.onNodeWithText("第一块正文").assertIsDisplayed()
        compose.onNodeWithText("第二块正文").assertDoesNotExist()

        // 展开外层并仅展开内层一，内层二保持折叠
        compose.onNodeWithText("外层折叠").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("内层一").assertIsDisplayed()
        compose.onNodeWithText("内层一正文").assertDoesNotExist()
        compose.onNodeWithText("内层一").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("内层一正文").assertIsDisplayed()
        compose.onNodeWithText("内层二正文").assertDoesNotExist()

        // 收起并重新展开外层时，内层一仍保持独立展开状态
        compose.onNodeWithText("外层折叠").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("内层一正文").assertDoesNotExist()
        compose.onNodeWithText("外层折叠").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("内层一正文").assertIsDisplayed()
        compose.onNodeWithText("内层二正文").assertDoesNotExist()
    }

    @Test
    fun nestedRichMarkdownInsideDetailsRendersCodeBlockQuoteAndInlineSummary() {
        mountMarkdown(
            """
            <details open>
            <summary>包含 **强调** 标题</summary>

            > 引用正文

            ```kotlin
            val answer = 42
            ```
            </details>
            """.trimIndent(),
        )

        compose.onNodeWithText("包含 强调 标题").assertIsDisplayed()
        compose.onNodeWithText("引用正文").assertIsDisplayed()
        compose.onNodeWithText("kotlin").assertIsDisplayed()
        compose.onNodeWithText("val answer = 42").assertIsDisplayed()

        // 标题走无选择器的行内渲染，点击标题文本本身仍可正常收起
        compose.onNodeWithText("包含 强调 标题").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("引用正文").assertDoesNotExist()
    }

    @Test
    fun streamingUnclosedDetailsHidesRawTagsAndPreservesUserExpandedState() {
        var source by mutableStateOf("<details>\n<summary>流式折叠</summary>\n第一段")
        var streaming by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    val doc = rememberStreamingMarkdownDocument(source)
                    val presentation = StreamingTextPresentation(
                        batchId = 1L,
                        sourceRevealStart = source.length,
                        sourceRevealEnd = source.length,
                        active = streaming,
                        reduceMotion = true,
                        onVisibleAdvance = {},
                        hapticSourceRanges = emptyList(),
                    )
                    StreamingMarkdownContainer(
                        sourceText = source,
                        presentation = presentation,
                        document = doc,
                    ) {
                        MarkdownDocumentView(blocks = doc.blocks, isStreaming = streaming)
                    }
                }
            }
        }

        compose.onNodeWithText("流式折叠").assertIsDisplayed()
        compose.onNodeWithText("<details>", substring = true).assertDoesNotExist()
        compose.onNodeWithText("<summary>", substring = true).assertDoesNotExist()

        compose.onNodeWithText("流式折叠").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("第一段").assertIsDisplayed()

        compose.runOnIdle {
            source = "<details>\n<summary>流式折叠</summary>\n第一段\n\n第二段\n</det"
        }
        compose.waitForIdle()
        compose.onNodeWithText("第一段").assertIsDisplayed()
        compose.onNodeWithText("第二段").assertIsDisplayed()
        compose.onNodeWithText("</det", substring = true).assertDoesNotExist()

        compose.runOnIdle {
            source = "<details>\n<summary>流式折叠</summary>\n第一段\n\n第二段\n</details>"
            streaming = false
        }
        compose.waitForIdle()
        compose.onNodeWithText("第一段").assertIsDisplayed()
        compose.onNodeWithText("第二段").assertIsDisplayed()
        compose.onNodeWithText("</details>", substring = true).assertDoesNotExist()
    }

    @Test
    fun reducedMotionPolicyExpandsAndCollapsesCleanly() =
        assertDetailsMoveTheFollowingTextDirectly(MotionPolicy(reduceMotion = true))

    @Test
    fun disabledSystemAnimationsExpandAndCollapseDetailsCleanly() =
        assertDetailsMoveTheFollowingTextDirectly(MotionPolicy(durationScale = 0f))

    private fun assertDetailsMoveTheFollowingTextDirectly(policy: MotionPolicy) {
        mountMarkdown(
            """
            <details>
            <summary>减弱动效折叠</summary>
            减弱动效正文
            </details>

            后续正文
            """.trimIndent(),
            motionPolicy = policy,
        )

        val body = compose.onNodeWithText("减弱动效正文")
        val header = compose.onNodeWithText("减弱动效折叠")
        val followingText = compose.onNodeWithText("后续正文")
        body.assertDoesNotExist()
        val collapsedTop = followingText.fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = false
        val openingPositions = try {
            header.performClick()
            // 每帧读取已完成测量的布局坐标，避免只等时钟而没有刷新 Android 布局。
            List(2) {
                compose.mainClock.advanceTimeByFrame()
                followingText.fetchSemanticsNode().boundsInRoot.top
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        body.assertIsDisplayed()
        val expandedTop = followingText.fetchSemanticsNode().boundsInRoot.top
        assertTrue("展开后应为详情正文腾出空间", expandedTop > collapsedTop)
        assertTrue("首帧只能是原位置或展开后的最终位置", openingPositions.first() in setOf(collapsedTop, expandedTop))
        assertEquals("减少动态时后续正文应一步到达最终位置", expandedTop, openingPositions.last(), 0.5f)
        header.performClick()
        body.assertDoesNotExist()
    }

    @Test
    fun insertingPrefaceBlocksAndStreamingSummaryCompletionKeepExpandedChoiceBoundToOriginalCard() {
        var markdown by mutableStateOf(
            """
            <details>
            <summary>甲</summary>
            甲正文
            </details>

            <details>
            <summary>乙</summary>
            乙正文
            </details>
            """.trimIndent(),
        )
        var streaming by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    MarkdownDocumentView(blocks = MarkdownParser.parse(markdown), isStreaming = streaming)
                }
            }
        }

        // 只展开乙，甲保持折叠
        compose.onNodeWithText("乙").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("甲正文").assertDoesNotExist()
        compose.onNodeWithText("乙正文").assertIsDisplayed()

        // 非追加更正：在甲、乙之前补入前言段落，展开态不得串位到甲
        compose.runOnIdle {
            markdown = "补入的前言说明\n\n$markdown"
        }
        compose.waitForIdle()
        compose.onNodeWithText("补入的前言说明").assertIsDisplayed()
        compose.onNodeWithText("甲正文").assertDoesNotExist()
        compose.onNodeWithText("乙正文").assertIsDisplayed()

        // 追加流式未闭合第三张卡，标题在展开后继续补全时仍保持展开
        compose.runOnIdle {
            markdown = "$markdown\n\n<details>\n<summary>流式"
        }
        compose.waitForIdle()
        compose.onNodeWithText("流式").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            markdown = markdown.removeSuffix("<summary>流式") + "<summary>流式完整标题</summary>\n第三卡正文\n</details>"
            streaming = false
        }
        compose.waitForIdle()
        compose.onNodeWithText("第三卡正文").assertIsDisplayed()
        compose.onNodeWithText("乙正文").assertIsDisplayed()
        compose.onNodeWithText("甲正文").assertDoesNotExist()
    }

    @Test
    fun nestedPathEncodingAndBlockquoteDetailsKeepIndependentStateAcrossPrefaceEdits() {
        var markdown by mutableStateOf(
            """
            <details open>
            <summary>A</summary>
            <details>
            <summary>B</summary>
            子卡B正文
            </details>
            </details>

            <details>
            <summary>A#0/d/s:B</summary>
            伪冲突顶层卡正文
            </details>

            > <details>
            > <summary>引用甲</summary>
            > 引用甲正文
            > </details>
            >
            > <details>
            > <summary>引用乙</summary>
            > 引用乙正文
            > </details>
            """.trimIndent(),
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    MarkdownDocumentView(blocks = MarkdownParser.parse(markdown), isStreaming = false)
                }
            }
        }

        // 点击 A 下的子卡 B，不得误展开标题含路径分隔符的顶层卡 A#0/d/s:B
        compose.onNodeWithText("B").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("子卡B正文").assertIsDisplayed()
        compose.onNodeWithText("伪冲突顶层卡正文").assertDoesNotExist()

        // 在引用内仅展开「引用乙」，随后在引用开头补入前言，状态不得串位到「引用甲」
        compose.onNodeWithText("引用乙").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("引用乙正文").assertIsDisplayed()
        compose.onNodeWithText("引用甲正文").assertDoesNotExist()

        compose.runOnIdle {
            markdown = markdown.replace("> <details>\n> <summary>引用甲</summary>", "> 引用前言\n>\n> <details>\n> <summary>引用甲</summary>")
        }
        compose.waitForIdle()
        compose.onNodeWithText("引用前言").assertIsDisplayed()
        compose.onNodeWithText("引用乙正文").assertIsDisplayed()
        compose.onNodeWithText("引用甲正文").assertDoesNotExist()
    }
}
