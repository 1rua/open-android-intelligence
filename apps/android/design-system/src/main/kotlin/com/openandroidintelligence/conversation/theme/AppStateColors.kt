package com.openandroidintelligence.conversation.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.google.android.material.color.MaterialColors

/** 成功和待确认分别使用绿色与琥珀色。界面须同时提供文字或图标。 */
@Immutable
data class AppStateColors(
    /** 成功 / 已完成：正文级对比度。 */
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    /** 等待 / 需要确认 / 结果未知：正文级对比度。 */
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
)

// 独立预览沿用品牌回退主题，深浅两套均由同一对种子生成。
val LightAppStateColors by lazy { appStateColors(ThemePalette.EMBER.lightScheme().primary, darkTheme = false) }
val DarkAppStateColors by lazy { appStateColors(ThemePalette.EMBER.darkScheme().primary, darkTheme = true) }

/**
 * 当前主题下的状态色。
 *
 * 默认值取浅色：Composable 预览与独立的界面测试可以在没有主题包裹时仍然取到合法色值，
 * 而不是崩溃或拿到透明色。
 */
val LocalAppStateColors = staticCompositionLocalOf { LightAppStateColors }

/** 依照目标主题主色调和基准状态色，标准明度兼顾所有容器。 */
fun appStateColors(primary: Color, darkTheme: Boolean): AppStateColors {
    val primaryArgb = primary.toArgb()
    fun roles(seed: Color) = MaterialColors.getColorRoles(
        MaterialColors.harmonize(seed.toArgb(), primaryArgb),
        !darkTheme,
    )
    val success = roles(SuccessSeed)
    val warning = roles(WarningSeed)
    return AppStateColors(
        success = Color(success.accent),
        onSuccess = Color(success.onAccent),
        successContainer = Color(success.accentContainer),
        onSuccessContainer = Color(success.onAccentContainer),
        warning = Color(warning.accent),
        onWarning = Color(warning.onAccent),
        warningContainer = Color(warning.accentContainer),
        onWarningContainer = Color(warning.onAccentContainer),
    )
}
