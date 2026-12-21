package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolCallCardTest : ToolCallCardFixture() {
    @Test
    fun collapsedSuccessCardShowsBadgeAndStatusWithoutCommandOrOutput() {
        val block = toolCall(output = "package:com.demo", summary = "执行成功")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("[adb_shell]").assertIsDisplayed()
        compose.onNodeWithText("执行成功").assertIsDisplayed()
        compose.onNodeWithContentDescription("执行成功").assertIsDisplayed()
        // 完成态默认收起：命令与输出都不参与组合，也没有第二层「查看输出」开关。
        compose.onNodeWithText("pm list packages -3").assertDoesNotExist()
        compose.onNodeWithText("package:com.demo").assertDoesNotExist()
        compose.onNodeWithText("查看输出").assertDoesNotExist()
    }

    @Test
    fun hermesInvocationCardShowsCalledStatusWithoutFakingSuccess() {
        val block = toolCall(toolName = "execute_code", command = "").copy(invocationOnly = true)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("已调用").assertIsDisplayed()
        compose.onNodeWithText("执行成功").assertDoesNotExist()

        compose.onNodeWithText("已调用").performClick()
        // 规格与需求 R1: 彻底移除硬编码文案 "Hermes 在消息中未提供命令参数"
        compose.onNodeWithText("Hermes 在消息中未提供命令参数").assertDoesNotExist()
        // 无参时自动隐藏参数行
        compose.onNodeWithText("命令").assertDoesNotExist()
        compose.onNodeWithText("此调用未附带返回值").assertIsDisplayed()
    }

    @Test
    fun t1_F1_01_ToolName_Extraction_Various_Agents() {
        // 验证来自不同 Agent 的工具名称正确显示在卡片徽标中
        val agentsTools = listOf("read_file", "web_search", "bash", "execute_code", "browser_action")
        compose.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    agentsTools.forEach { name ->
                        MarkdownToolCallView(block = toolCall(toolName = name, command = "test_arg"))
                    }
                }
            }
        }
        agentsTools.forEach { name ->
            compose.onNodeWithText("[$name]").assertIsDisplayed()
        }
    }

    @Test
    fun t1_F1_02_Input_Args_Object_Formatted_String() {
        // 验证格式化 JSON 对象入参在展开后正确呈现
        val jsonArgs = """{"query": "open android intelligence", "limit": 10}"""
        val block = toolCall(toolName = "web_search", command = jsonArgs)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("open android intelligence", substring = true).assertIsDisplayed()
        compose.onNodeWithText("limit", substring = true).assertIsDisplayed()
    }

    @Test
    fun t1_F1_03_Output_Result_Extraction() {
        // 验证输出结果在展开后正确呈现为输出内容
        val block = toolCall(output = "Device connected: Pixel 9 Pro", summary = "查询成功")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("查询成功").performClick()
        compose.onNodeWithText("输出").assertIsDisplayed()
        compose.onNodeWithText("Device connected: Pixel 9 Pro").assertIsDisplayed()
    }

    @Test
    fun t1_F1_04_No_Params_Hide_Label() {
        // 验证无参数时自动隐藏参数/命令行，不报错
        val block = toolCall(toolName = "get_network_info", command = "", output = "WiFi Connected")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        // 无参时命令/参数标签与代码块都不存在
        compose.onNodeWithText("命令").assertDoesNotExist()
        compose.onNodeWithText("Hermes 在消息中未提供命令参数").assertDoesNotExist()
        compose.onNodeWithText("输出").assertIsDisplayed()
        compose.onNodeWithText("WiFi Connected").assertIsDisplayed()
    }

    @Test
    fun t1_F1_05_Non_Shell_Tool_Label() {
        // 验证非 shell 工具（如 web_search）在有参数时标签或内容正常展示，且不显示 shell 专属硬编码
        val block = toolCall(toolName = "web_search", command = "https://android.google.com")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("https://android.google.com").assertIsDisplayed()
        compose.onNodeWithText("Hermes 在消息中未提供命令参数").assertDoesNotExist()
    }

    @Test
    fun t2_F1_01_Empty_Command_Never_Shows_Hermes_Copy() {
        // 边界测试：即使 command 为纯空白字符，也绝不漏出 Hermes 提示词
        val block = toolCall(toolName = "unknown_agent_tool", command = "   \n\t  ")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("Hermes 在消息中未提供命令参数").assertDoesNotExist()
        compose.onNodeWithText("参数来自 Hermes 预览，可能已被截断").assertDoesNotExist()
    }

    @Test
    fun t2_F1_02_Malformed_Json_Arguments() {
        // 边界测试：非合法 JSON 的原始字符串入参能够安全展示
        val malformedJson = "{ unclosed_key: 'value' "
        val block = toolCall(toolName = "legacy_tool", command = malformedJson)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText(malformedJson, substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F1_03_Deeply_Nested_Arguments() {
        // 边界测试：多层极深嵌套 JSON 入参安全展示
        val deeplyNested = """{"a":{"b":{"c":{"d":{"e":"deep_value"}}}}}"""
        val block = toolCall(toolName = "config_tool", command = deeplyNested)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("deep_value", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F1_04_Huge_Output_Text() {
        // 边界测试：巨量文本输出（上万字）正常展开不崩溃
        val hugeOutput = "LOG_LINE_OUTPUT: " + "A".repeat(10_000)
        val block = toolCall(toolName = "logcat", output = hugeOutput)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("输出").assertIsDisplayed()
        compose.onNodeWithText("LOG_LINE_OUTPUT", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F1_05_Escaped_Special_Chars() {
        // 边界测试：入参及输出包含特殊转义字符、换行符及 Unicode Emoji
        val specialCommand = "echo \"Hello\tWorld\nSpecial: \uD83D\uDE80 & < > ' \""
        val specialOutput = "Output: \uD83D\uDE80 Line1\nLine2\r\nLine3"
        val block = toolCall(toolName = "echo_tool", command = specialCommand, output = specialOutput)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText(specialCommand, substring = true).assertIsDisplayed()
        compose.onNodeWithText(specialOutput, substring = true).assertIsDisplayed()
    }

    @Test
    fun collapsedSummaryBarShowsTheRealResultBeforeExpanding() {
        val block = toolCall(summary = "设置应用已成功打开")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        // 规格 §4.2：状态徽标栏显示「执行成功（或 summary）」；summary 不再被藏到展开态。
        compose.onNodeWithText("设置应用已成功打开").assertIsDisplayed()
        compose.onNodeWithText("pm list packages -3").assertDoesNotExist()

        compose.onNodeWithText("设置应用已成功打开").performClick()
        compose.onNodeWithText("命令").assertIsDisplayed()
        compose.onNodeWithText("pm list packages -3").assertIsDisplayed()
    }

    @Test
    fun expandingSuccessCardShowsCommandOutputAndCopyAction() {
        val detailedOutput = "package:com.demo.alpha\npackage:com.demo.beta"
        val block = toolCall(output = detailedOutput)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()

        compose.onNodeWithText("命令").assertIsDisplayed()
        compose.onNodeWithText("pm list packages -3").assertIsDisplayed()
        compose.onNodeWithText("输出").assertIsDisplayed()
        compose.onNodeWithText("package:com.demo.alpha", substring = true).assertIsDisplayed()
        compose.onNodeWithText("复制").assertIsDisplayed()
        // 只有一层展开：旧版「查看输出/收起输出」开关已移除。
        compose.onNodeWithText("查看输出").assertDoesNotExist()
        compose.onNodeWithText("收起输出").assertDoesNotExist()

        // 再次点击摘要栏收起详情。
        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("命令").assertDoesNotExist()
        compose.onNodeWithText("pm list packages -3").assertDoesNotExist()
    }

    @Test
    fun copyCommandShowsCopiedFeedback() {
        val block = toolCall(command = "pm list packages -3")

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()
        compose.onNodeWithText("复制").performClick()

        compose.onNodeWithText("已复制").assertIsDisplayed()
    }

    @Test
    fun runningToolCallDefaultsToCollapsedWithLiveStatusAndExpandsOnClick() {
        val block = toolCall(command = "dumpsys battery", isRunning = true)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block, isStreaming = true)
            }
        }

        compose.onNodeWithText("执行中").assertIsDisplayed()
        compose.onNodeWithContentDescription("执行中").assertIsDisplayed()
        // 需求 3：工具卡片即使在运行中也默认折叠，不自动展开命令详情。
        compose.onNodeWithText("命令").assertDoesNotExist()
        compose.onNodeWithText("dumpsys battery").assertDoesNotExist()

        compose.onNodeWithText("执行中").performClick()
        compose.onNodeWithText("命令").assertIsDisplayed()
        compose.onNodeWithText("dumpsys battery").assertIsDisplayed()
        // 运行中还没有输出，不显示「无输出」误导用户。
        compose.onNodeWithText("无输出").assertDoesNotExist()
    }

    @Test
    fun unknownNativeStatusExplicitlyShowsNoResultLabelInSummaryAndDetails() {
        val block = TimelineBlock.ToolCallBlock(
            toolName = "bash",
            command = "echo hello",
            output = null,
            isSuccess = true,
            isRunning = false,
            executionStatus = NativeExecutionStatus.UNKNOWN,
        )

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("未返回结果").assertIsDisplayed()
        compose.onNodeWithContentDescription("未返回结果").assertIsDisplayed()
        compose.onNodeWithText("结果未知").assertDoesNotExist()

        compose.onNodeWithText("未返回结果").performClick()
        compose.onAllNodesWithText("未返回结果").assertCountEquals(2)
        compose.onNodeWithText("未收到工具结果").assertDoesNotExist()
    }
}

abstract class ToolCallCardFixture {
    @get:Rule
    val compose = createComposeRule()

    internal fun toolCall(
        toolName: String = "adb_shell",
        command: String = "pm list packages -3",
        output: String? = null,
        isSuccess: Boolean = true,
        summary: String? = null,
        isRunning: Boolean = false,
    ) = TimelineBlock.ToolCallBlock(
        toolName = toolName,
        command = command,
        output = output,
        isSuccess = isSuccess,
        summary = summary,
        isRunning = isRunning,
    )
}
