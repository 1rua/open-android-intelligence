package com.openandroidintelligence.conversation.theme

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 主题定义由设计系统统一提供，会话组件只能使用语义颜色。 */
class ConversationColorUsageTest {
    @Test
    fun uiComposablesNeverHardcodeColors() {
        val root = listOf(File("."), File("../conversation-ui"), File("../../.."))
            .firstOrNull { File(it, "src/main/kotlin").exists() }
        checkNotNull(root) { "找不到 UI 源码根目录" }

        val offenders = File(root, "src/main/kotlin")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to it.relativeToOrSelf(File(root, "src/main/kotlin")).path }
            .filter { (file, _) -> hardcodedColor.containsMatchIn(file.readText()) }
            .map { (_, relative) -> relative }
            .toList()

        assertTrue(
            "界面不得硬编码 Color(0x...)：请改用 MaterialTheme.colorScheme 的语义角色\n${offenders.joinToString()}",
            offenders.isEmpty(),
        )
    }

    private val hardcodedColor = Regex("""Color\(\s*0[xX][0-9A-Fa-f]{6,8}""")
}
