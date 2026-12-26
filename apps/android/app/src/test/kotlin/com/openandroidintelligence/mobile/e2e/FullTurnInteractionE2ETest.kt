package com.openandroidintelligence.mobile.e2e

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteAttachmentCoordinator
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.SystemPromptSanitizer
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.E2EAttachmentRecovery
import com.openandroidintelligence.mobile.E2EAttachmentStaging
import com.openandroidintelligence.mobile.E2ERpcChannel
import com.openandroidintelligence.mobile.util.ContentResolverExtensions
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 覆盖跨功能组合与完整会话场景，使用真实控制器、消息时间线和通知发布器。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FullTurnInteractionE2ETest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var context: Context
    private lateinit var notifications: FullTurnNotifications
    private lateinit var voiceScenarios: FullTurnVoiceScenarios
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        notifications = FullTurnNotifications(context)
        voiceScenarios = FullTurnVoiceScenarios(compose, coroutineScope, notifications)
    }

    @After
    fun tearDown() {
        coroutineScope.cancel()
    }

    // Tier 3 跨功能组合测试。

    @Test
    @Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    fun t3_Combo_01_Heterogeneous_Order_With_General_Tools() {
        // Combo 1 (F1 + F3): 异构时序流中穿插通用工具调用与 Markdown 文本
        // 验证思考 -> 通用工具(read_file) -> 叙述文本 -> 通用工具(bash) 严格线性排列且无大空行
        val text = """
            <tool_call name="read_file">
              <command>{"path": "build.gradle.kts"}</command>
              <result status="success">plugins { id("com.android.application") }</result>
            </tool_call>
            文件读取完毕，接下来运行校验。
            <tool_call name="bash">
              <command>./gradlew test</command>
              <result status="success">BUILD SUCCESSFUL</result>
            </tool_call>
            所有测试均已成功通过！
        """.trimIndent()
        val reasoning = listOf(MessageReasoning("r1", "准备读取工程配置并执行校验", 0, true))
        val entry = assistantEntry(text = text, reasoning = reasoning)

        compose.showTimeline(entry, GenerationState.COMPLETED)

        // 过程正文隔开两张工具卡。分别展开后，思考、工具、正文仍严格按顺序排列。
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()

        val cards = compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
        val progress = compose.onNodeWithText("文件读取完毕，接下来运行校验。")
        val collapsed = listOf(cards[0], progress, cards[1], compose.onNodeWithText("所有测试均已成功通过！"))
        val positions = collapsed.map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertTrue("两张工具卡应分列过程气泡前后，终答位于最后", positions.zipWithNext().all { (a, b) -> a < b })

        cards[0].performClick()
        compose.onNodeWithText("[bash]").assertDoesNotExist()
        cards[1].performClick()
        val expanded = listOf(
            compose.onNodeWithText("已思考", substring = true), compose.onNodeWithText("[read_file]"), progress,
            compose.onNodeWithText("[bash]"), compose.onNodeWithText("所有测试均已成功通过！"),
        )
        val expandedPositions = expanded.map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertTrue("展开后思考、读取、进度、校验、终答的顺序应保持不变", expandedPositions.zipWithNext().all { (a, b) -> a < b })
    }

    @Test
    fun t3_Combo_02_Air_Bubble_And_Prompt_Sanitization() {
        // Combo 2 (F2 + F6): 消息仅包含系统提示词与时区，三层脱敏剥离后变为空
        // 验证：真实 SystemPromptSanitizer 清洗能力、空消息拦截判定、UI 绝无兜底空气泡
        val systemPromptOnly = """
            <system-reminder>Browser time zone for this request: Asia/Shanghai</system-reminder>
            Browser time zone for this request: Asia/Shanghai
        """.trimIndent()

        // 1. 真实脱敏清洗验证
        val sanitizedText = SystemPromptSanitizer.sanitize(systemPromptOnly)
        assertTrue("系统提示词及标签必须被完全剥离清洗为空", sanitizedText.isBlank())

        // 2. 真实空消息丢弃判定验证
        val shouldDrop = SystemPromptSanitizer.shouldDropMessage(
            text = sanitizedText,
            hasAttachments = false,
            hasSteps = false,
            hasReasoning = false,
            isMeta = false,
        )
        assertTrue("纯系统提示词脱敏后为空且无附件/步骤/思考的消息，必须判定为丢弃不上屏", shouldDrop)

        // 3. UI 渲染出口兜底防线校验（通过真实 MessageTimeline 宿主）
        val entry = assistantEntry(text = sanitizedText)
        compose.showTimeline(entry, GenerationState.COMPLETED)

        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
        compose.onNodeWithText("Browser time zone", substring = true).assertDoesNotExist()
        compose.onNodeWithText("system-reminder", substring = true).assertDoesNotExist()

        assertMetadataOmittedFromTimeline()
    }

    @Test
    fun t3_Combo_03_Streaming_Thought_With_Tool_Call() {
        // Combo 3 (F3 + F5): 思维链流式输出进行中，模型同时产生工具调用事件
        // 在回复结束前打开过程卡，验证流式思考与工具的时序。
        val toolXml = """
            <tool_call name="search_db">
              <command>SELECT * FROM users</command>
              <result status="success">2 records found</result>
            </tool_call>
        """.trimIndent()
        val reasoning = listOf(MessageReasoning("r1", "正在分析数据库表结构...", 0, false))
        val entry = assistantEntry(text = toolXml, streaming = true, reasoning = reasoning)

        compose.showTimeline(entry, GenerationState.RUNNING)

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("[search_db]").assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        val thoughtTop = compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val toolTop = compose.onNodeWithText("[search_db]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("流式思考卡片必须在工具卡片之上", thoughtTop < toolTop)
    }

    @Test
    fun t3_Combo_04_Voice_Completed_Cancels_Live_Notif_Resets_Lock() = voiceScenarios.voiceCompletionRestoresMicrophone()

    @Test
    fun t3_Combo_05_Streaming_Interrupted_ByUser() = voiceScenarios.userInterruptRestoresMicrophone()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun t3_Combo_06_Multimodal_Image_And_Tool_Analysis() {
        // Combo 6 (F1 + F8): 多模态会话中发送图片并调用分析工具
        // 1. 注册 2560x1440 高分辨率真实虚拟图片
        val imageUri = context.registerTestImage("content://test.picker/diagram_large", 2560, 1440, "image/png")

        // 支持的原图在限额内直发，工具分析仍使用原图元数据。
        val (bytes, mimeType) = ContentResolverExtensions.compressImageUri(context.contentResolver, imageUri)
        assertEquals("image/png", mimeType)
        assertTrue(context.contentResolver.openInputStream(imageUri)!!.use { it.readBytes() }.contentEquals(bytes))
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(2560, decoded.width)
        assertEquals(1440, decoded.height)
        decoded.recycle()

        val attachment = TimelineAttachment("att_img_combo", "diagram.png", mimeType)
        val toolXml = """
            <tool_call name="ocr_image">
              <command>{"attachment": "diagram.png"}</command>
              <result status="success">Text extracted: System Architecture</result>
            </tool_call>
            图片解析结果如上。
        """.trimIndent()
        val entry = assistantEntry(text = toolXml, attachments = listOf(attachment))

        // 通过真实时间线验证工具卡和回复正文。
        compose.showTimeline(entry, GenerationState.COMPLETED)

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        compose.onNodeWithText("[ocr_image]").assertIsDisplayed()
        compose.onNodeWithText("图片解析结果如上。").assertIsDisplayed()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
    }

    @Test
    fun t3_Combo_07_System_Prompt_Filtered_With_Title_Update() {
        // Combo 7 (F2 + F4 + F6): 事件流夹带系统提示词与通知标题更新
        // 验证：真实提示词脱敏、空消息丢弃防空气泡、通知标题更新及未提供标题时的回退逻辑

        // 1. 系统提示词脱敏与丢弃判定 (F6 + F2)
        val rawEventText = """
            Instructions from: ~/.dsh/AGENTS.md
            - Rule A: Decoy
            - Rule B: Chinese
            
            <system-reminder>System prompt secret</system-reminder>
        """.trimIndent()
        val filteredText = SystemPromptSanitizer.sanitize(rawEventText)
        assertTrue("提示词块必须被完全清洗为空", filteredText.isBlank())
        assertTrue(
            "脱敏后为空且无附件/步骤的消息必须丢弃不上屏",
            SystemPromptSanitizer.shouldDropMessage(filteredText)
        )

        val entry = assistantEntry(text = filteredText)
        compose.showTimeline(entry, GenerationState.COMPLETED)
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
        compose.onNodeWithText("AGENTS.md", substring = true).assertDoesNotExist()
        compose.onNodeWithText("system-reminder", substring = true).assertDoesNotExist()

        notifications.assertTitleFallbackAndUpdate()
    }

    @Test
    fun t3_Combo_08_Voice_Stream_Queue_To_Finish_Flow() = voiceScenarios.voiceQueueStreamsToCompletion()

    // Tier 4 完整会话场景。

    @Test
    fun t4_Scenario_01_Full_Turn_Voice_Conversation() = voiceScenarios.voiceConversationCompletesFullTurn()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun t4_Scenario_02_Multimodal_Image_Consultation() {
        // 从系统选图入口到真实 DSH 载体，保留高清 JPEG 的完整字节与文件名。
        val photoUri = context.registerTestImage("content://test.picker/camera_high_res", 3840, 2160, "image/jpeg")
        val selection = ContentResolverExtensions.resolveAttachment(context.contentResolver, photoUri)
        val original = context.contentResolver.openInputStream(photoUri)!!.use { it.readBytes() }
        assertEquals("image/jpeg", selection.mediaType)
        val channel = E2ERpcChannel(setOf("harness.remote.v3"))
        val carrier = HarnessSessionCarrier(channel)
        val coordinator = RemoteAttachmentCoordinator(carrier, coroutineScope, E2EAttachmentStaging(), E2EAttachmentRecovery())
        val draft = runBlocking { coordinator.prepare(selection) }
        val block = runBlocking {
            coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
            coordinator.promptContent(RemoteLocalIds.encode("session_e2e_photo"), draft.id.value).single() as JsonValue.JObject
        }
        assertFalse(channel.calls.any { it.startsWith("workspace.upload.") })
        assertEquals("image", JsonFields.string(block, "type"))
        assertEquals("image/jpeg", JsonFields.string(block, "mediaType"))
        assertEquals(selection.filename, JsonFields.string(block, "name"))
        assertEquals(Base64.getEncoder().encodeToString(original), JsonFields.string(block, "data"))
        assertEquals(setOf("type", "mediaType", "data", "name"), block.fields.map { it.first }.toSet())

        // 在真实消息时间线上展示回复。
        val replyText = "已成功接收并分析该高清架构图，识别到三层解耦服务架构。"
        val entry = assistantEntry(
            text = replyText,
            attachments = listOf(TimelineAttachment(draft.id.value, selection.filename, selection.mediaType)),
        )
        compose.showTimeline(entry, GenerationState.COMPLETED)
        compose.onNodeWithText(replyText).assertIsDisplayed()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
    }

    @Test
    fun t4_Scenario_03_Multi_Step_Tool_Calls_Without_Narrative() {
        // Scenario 3: 思考中连续调用两次工具，中间无任何正文输出
        // 未生成最终正文也要保留过程卡，展开后仍按原顺序显示两张工具卡。
        val doubleToolText = """
            <tool_call name="search_file">
              <command>find . -name "*.kt"</command>
              <result status="success">5 files found</result>
            </tool_call>
            <tool_call name="grep_code">
              <command>grep "fun main" *.kt</command>
              <result status="success">Main.kt: fun main()</result>
            </tool_call>
        """.trimIndent()
        val entry = assistantEntry(text = doubleToolText)

        compose.showTimeline(entry, GenerationState.COMPLETED)

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()

        compose.onNodeWithText("[search_file]").assertDoesNotExist()
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val firstTop = compose.onNodeWithText("[search_file]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val secondTop = compose.onNodeWithText("[grep_code]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("两次工具调用必须按顺序纵向排列", firstTop < secondTop)
    }

    @Test
    fun t4_Scenario_04_Unclosed_System_Prompt_Streaming_Sanitization() {
        // Scenario 4: 流式输出中夹带未闭合系统指令，剥离后纯净正文流畅刷出
        val streamedWithSystem = "正在查询数据... <system-reminder>Unfinished system injection block"

        // 1. 调用真实 SystemPromptSanitizer 验证未闭合流式片段截断能力
        val sanitized = SystemPromptSanitizer.sanitize(streamedWithSystem)
        assertEquals("正在查询数据...", sanitized)
        assertFalse("未闭合标签内部内容必须被完全剔除", sanitized.contains("Unfinished system injection block"))
        assertFalse("标签名本身不可残留", sanitized.contains("<system-reminder>"))

        // 2. 验证非空正文不丢弃
        assertFalse(
            "包含有效正文的消息绝不能被判定为丢弃",
            SystemPromptSanitizer.shouldDropMessage(text = sanitized, hasAttachments = false, hasSteps = false, hasReasoning = false, isMeta = false)
        )

        // 3. UI 呈现纯净正文，无提示词无空气泡（通过真实 MessageTimeline 宿主）
        val entry = assistantEntry(text = sanitized, streaming = true)
        compose.showTimeline(entry, GenerationState.RUNNING)

        compose.onNodeWithText("正在查询数据...").assertIsDisplayed()
        compose.onNodeWithText("Unfinished system injection block").assertDoesNotExist()
        compose.onNodeWithText("<system-reminder>", substring = true).assertDoesNotExist()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
    }

    @Test
    fun t4_Scenario_05_Exception_And_Interrupt_Recovery() = voiceScenarios.failureAndInterruptRestoreMicrophone()

    private fun assertMetadataOmittedFromTimeline() {
        // 4. 控制器 UI 出口规范化校验：isMeta == true 的消息在 renderTimeline 中直接丢弃不上屏
        val metaGateway = FakeWorkbenchGateway(
            timelineMessages = listOf(
                TimelineMessage(
                    id = "meta_msg_1",
                    sender = "user",
                    parts = listOf(MessagePart.Text("隐藏元数据指令")),
                    timestamp = 100L,
                    isMeta = true,
                ),
                TimelineMessage(
                    id = "visible_msg_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("真实可见回复")),
                    timestamp = 200L,
                    isMeta = false,
                ),
            ),
        )
        val controller = createWorkbenchController(coroutineScope, metaGateway)
        controller.openThread("session_meta_test")
        compose.waitUntil(3_000) { controller.state.value.timeline is Loadable.Ready }
        val rendered = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("isMeta == true 的消息必须被控制器丢弃不上屏", listOf("visible_msg_1"), rendered.map { it.key })
        controller.cancel()
    }
}
