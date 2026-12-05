package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.SMS_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.VerifiedCapability
import com.openandroidintelligence.plugin.pkg.PluginIdentity
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CapabilityCatalogTest {
    @Test fun `四个页面只关联各自的官方操作`() {
        assertEquals(listOf("screen", "sms", "notification", "call"), BuiltInDeviceCapability.entries.map { it.routeKey })
        assertEquals(listOf(3, 2, 1, 1), BuiltInDeviceCapability.entries.map { it.operations.size })
        assertEquals(BuiltInDeviceCapability.SMS, builtInPage(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.send@1.0.0"))
        assertNull(builtInPage("org.example.other", "$SMS_PLUGIN_ID.query"))
        assertNull(builtInPage(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.schedule"))
        assertTrue(isBuiltInPlugin(SMS_PLUGIN_ID))
        assertFalse(isBuiltInPlugin("org.example.other"))
    }

    @Test fun `已知能力沿用资源名称而未知能力优先取验签标题和描述`() {
        val smsQuery = capability("$SMS_PLUGIN_ID.query", title = "Other")
        val export = capability("org.example.tools.export", title = "Export notes", description = "Copy notes to a file")
        val archive = capability("org.example.tools.archive", title = "  ", description = "Archive notes")

        val titles = genericCapabilityTitles(listOf(smsQuery, export, archive), ::resourceLabel, ::numberedLabel)

        assertEquals(mapOf(smsQuery.key to "Read SMS", export.key to "Export notes", archive.key to "Archive notes"), titles)
    }

    @Test fun `重名优先使用可辨识的描述再用清单顺序区分`() {
        val share = capability("org.example.tools.share", title = "Notes", description = "Share notes")
        val search = capability("org.example.tools.search", title = "Notes")
        val delete = capability("org.example.tools.delete", title = "Notes")

        val titles = genericCapabilityTitles(listOf(share, search, delete), ::resourceLabel, ::numberedLabel)

        assertEquals(mapOf(share.key to "Share notes · 1", search.key to "Notes · 2", delete.key to "Notes · 3"), titles)
    }

    @Test fun `带能力标识和 UUID 的文案不能成为用户可见标题`() {
        val preview = capability("org.example.tools.preview", title = "Preview (org.example.tools.preview@1.0.0)")
        val save = capability("org.example.tools.save", title = "Save 05366f5a-915c-4f7d-ac95-19a3c8f690bf")
        val filter = capability("org.example.tools.filter", title = "Filter (com.example.other.operation)", description = "Filter notes")

        val titles = genericCapabilityTitles(listOf(preview, save, filter), ::resourceLabel, ::numberedLabel)

        assertEquals("Permissions and capabilities · 1", titles[preview.key])
        assertEquals("Permissions and capabilities · 2", titles[save.key])
        assertEquals("Filter notes · 3", titles[filter.key])
    }

    @Test fun `声明标题与自动序号形式相同时仍能区分能力`() {
        val entries = listOf(
            capability("org.example.tools.copy", title = "Notes"),
            capability("org.example.tools.move", title = "Notes"),
            capability("org.example.tools.duplicate", title = "Notes · 2"),
        )

        val titles = genericCapabilityTitles(entries, ::resourceLabel, ::numberedLabel)

        assertEquals(listOf("Notes · 1", "Notes · 2", "Notes · 2 · 3"), entries.map { titles.getValue(it.key) })
    }

    @Test fun `忽略零宽标题和被零宽字符拆开的能力标识`() {
        val blank = capability("org.example.tools.inspect", title = "\u200B")
        val inspect = capability("org.example.tools.review", title = "org.example.tools.\u200Breview", description = "Review notes")

        val titles = genericCapabilityTitles(listOf(blank, inspect), ::resourceLabel, ::numberedLabel)

        assertEquals("Permissions and capabilities", titles[blank.key])
        assertEquals("Review notes", titles[inspect.key])
    }

    @Test fun `完整 UUID 紧邻文字时仍不能作为能力标题`() {
        val entry = capability("org.example.tools.save", title = "\u200B Save05366f5a-915c-4f7d-ac95-19a3c8f690bfnotes",
            description = "Save notes",
        )

        val titles = genericCapabilityTitles(listOf(entry), ::resourceLabel, ::numberedLabel)

        assertEquals("Save notes", titles[entry.key])
    }

    @Test fun `忽略补充平面标记并保留可读表情中的连接符`() {
        val tag = String(Character.toChars(0xE0061))
        val blank = capability("org.example.tools.inspect", title = tag)
        val inspect = capability("org.example.tools.review", title = "org.example.${tag}tools.review", description = "Review notes")
        val export = capability("org.example.tools.export", title = "👩‍💻 Export notes")

        val titles = genericCapabilityTitles(listOf(blank, inspect, export), ::resourceLabel, ::numberedLabel)

        assertEquals("Permissions and capabilities", titles[blank.key])
        assertEquals("Review notes", titles[inspect.key])
        assertEquals("👩‍💻 Export notes", titles[export.key])
    }

    @Test fun `其他插件标识紧贴中文也会回退到说明`() {
        val entry = capability("org.example.tools.export", title = "导出org.openandroidintelligence.sms.query结果",
            description = "导出短信笔记",
        )

        val titles = genericCapabilityTitles(listOf(entry), ::resourceLabel, ::numberedLabel)

        assertEquals("导出短信笔记", titles[entry.key])
    }

    @Test fun `两段式插件标识会回退而纯数字版本仍可显示`() {
        val export = capability("org.example.tools.export", title = "导出org.notes结果", description = "导出笔记")
        val version = capability("org.example.tools.read", title = "Read version 2.1")

        val titles = genericCapabilityTitles(listOf(export, version), ::resourceLabel, ::numberedLabel)

        assertEquals("导出笔记", titles[export.key])
        assertEquals("Read version 2.1", titles[version.key])
    }

    @Test fun `数字开头的文件名仍保留作为授权标题`() {
        val recent = capability("org.example.tools.recent", title = "读取 2026.csv")
        val older = capability("org.example.tools.older", title = "读取 2025.csv")

        val titles = genericCapabilityTitles(listOf(recent, older), ::resourceLabel, ::numberedLabel)

        assertEquals("读取 2026.csv", titles[recent.key])
        assertEquals("读取 2025.csv", titles[older.key])
    }

    @Test fun `拒绝显式重排名称的字符并保留正常的从右向左文字`() {
        val read = capability("org.example.tools.read", title = "ABC")
        val export = capability("org.example.tools.export", title = "\u202eCBA\u202c", description = "Export notes")
        val archive = capability("org.example.tools.archive", title = "أرشفة")

        val titles = genericCapabilityTitles(listOf(read, export, archive), ::resourceLabel, ::numberedLabel)

        assertEquals("ABC", titles[read.key])
        assertEquals("Export notes", titles[export.key])
        assertEquals("أرشفة", titles[archive.key])
    }

    private fun numberedLabel(label: String, index: Int): String = "$label · $index"

    private fun resourceLabel(resource: Int): String = when (resource) {
        UiR.string.capability_permission_sms_read -> "Read SMS"
        UiR.string.settings_plugin_grant_dialog_title -> "Permissions and capabilities"
        else -> error("未覆盖的能力标题资源 $resource")
    }

    private fun capability(id: String, title: String, description: String = "") = VerifiedCapability(
        identity = PluginIdentity("org.example.tools", "test-author", "1.0.0"),
        id = id,
        version = "1.0.0",
        schema = Json.of(mapOf("type" to "object", "title" to title, "description" to description)),
        risk = "read",
        primitives = emptySet(),
    )
}
