package com.openandroidintelligence.conversation.theme

import androidx.compose.material3.ColorScheme
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 用户关闭动态取色时可选择的预设，枚举名称用于偏好存储和设置备份。
 *
 * 原有色相和色度参数保留为兼容信息。深浅色角色由官方 HCT 工具在开发时生成。
 */
enum class ThemePalette(
    private val light: ColorScheme,
    private val dark: ColorScheme,
    val labelRes: Int,
    val descriptionRes: Int,
    val hue: Double,
    val chroma: Double,
    val neutralChroma: Double = 2.4,
    val tertiaryHue: Double = (hue + 60.0) % 360.0,
) {
    /** 炽橙（图标同款）：温暖醒目的品牌橙色，与 OAI 图标核心原色一致。 */
    EMBER(EmberLight, EmberDark, UiR.string.conv_palette_ember_name, UiR.string.conv_palette_ember_desc, hue = 46.0, chroma = 80.0, tertiaryHue = 18.0),

    /** 靛蓝：沉稳的蓝紫，接近 Material 3 基准蓝。 */
    INDIGO(IndigoLight, IndigoDark, UiR.string.conv_palette_indigo_name, UiR.string.conv_palette_indigo_desc, hue = 265.0, chroma = 52.0),

    /** 青碧：清透的青蓝，比绿色更中性。 */
    AZURE(AzureLight, AzureDark, UiR.string.conv_palette_azure_name, UiR.string.conv_palette_azure_desc, hue = 205.0, chroma = 44.0),

    /** 紫罗兰：更有表现力的紫，适合内容型界面。 */
    VIOLET(VioletLight, VioletDark, UiR.string.conv_palette_violet_name, UiR.string.conv_palette_violet_desc, hue = 312.0, chroma = 48.0),

    /** 暖橙：温暖的琥珀橙，媒体与附件场景更亲切。 */
    CORAL(CoralLight, CoralDark, UiR.string.conv_palette_coral_name, UiR.string.conv_palette_coral_desc, hue = 40.0, chroma = 58.0, tertiaryHue = 15.0),

    /** 石墨：近乎中性的单色方案，最安静。 */
    GRAPHITE(GraphiteLight, GraphiteDark, UiR.string.conv_palette_graphite_name, UiR.string.conv_palette_graphite_desc, hue = 250.0, chroma = 6.0, neutralChroma = 1.2),
    ;

    fun lightScheme(): ColorScheme = light
    fun darkScheme(): ColorScheme = dark
}
