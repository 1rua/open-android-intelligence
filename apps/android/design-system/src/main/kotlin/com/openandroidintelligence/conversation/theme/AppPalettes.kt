package com.openandroidintelligence.conversation.theme

import androidx.compose.material3.ColorScheme

/**
 * 用户关闭动态取色时可选择的预设，枚举名称用于偏好存储和设置备份。
 *
 * 原有色相和色度参数保留为兼容信息。深浅色角色由官方 HCT 工具在开发时生成。
 */
enum class ThemePalette(
    private val light: ColorScheme,
    private val dark: ColorScheme,
    val label: String,
    val description: String,
    val hue: Double,
    val chroma: Double,
    val neutralChroma: Double = 2.4,
    val tertiaryHue: Double = (hue + 60.0) % 360.0,
) {
    /** 炽橙（图标同款）：温暖醒目的品牌橙色，与 OAI 图标核心原色一致。 */
    EMBER(EmberLight, EmberDark, "炽橙", "OAI 标志性品牌橙色，与应用图标同款配色", hue = 46.0, chroma = 80.0, tertiaryHue = 18.0),

    /** 靛蓝：沉稳的蓝紫，接近 Material 3 基准蓝。 */
    INDIGO(IndigoLight, IndigoDark, "靛蓝", "沉稳的蓝紫，适合长时间阅读", hue = 265.0, chroma = 52.0),

    /** 青碧：清透的青蓝，比绿色更中性。 */
    AZURE(AzureLight, AzureDark, "青碧", "清透的青蓝，界面更轻盈", hue = 205.0, chroma = 44.0),

    /** 紫罗兰：更有表现力的紫，适合内容型界面。 */
    VIOLET(VioletLight, VioletDark, "紫罗兰", "鲜明的紫罗兰，强调动作更醒目", hue = 312.0, chroma = 48.0),

    /** 暖橙：温暖的琥珀橙，媒体与附件场景更亲切。 */
    CORAL(CoralLight, CoralDark, "暖橙", "温暖的琥珀橙，消息氛围更亲切", hue = 40.0, chroma = 58.0, tertiaryHue = 15.0),

    /** 石墨：近乎中性的单色方案，最安静。 */
    GRAPHITE(GraphiteLight, GraphiteDark, "石墨", "近乎中性的单色，最安静克制", hue = 250.0, chroma = 6.0, neutralChroma = 1.2),
    ;

    fun lightScheme(): ColorScheme = light
    fun darkScheme(): ColorScheme = dark
}
