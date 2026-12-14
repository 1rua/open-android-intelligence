package com.openandroidintelligence.conversation.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** 沿用系统字族和官方字阶，只放宽中文正文行距。 */
private val systemType = Typography()

val AppTypography = systemType.copy(
    bodyLarge = systemType.bodyLarge.copy(lineHeight = 26.sp),
    bodyMedium = systemType.bodyMedium.copy(lineHeight = 22.sp),
    bodySmall = systemType.bodySmall.copy(lineHeight = 18.sp),
)

/**
 * 排版之外的少量补充样式。
 *
 * 等宽字体只用于真正的技术元数据：时间戳、协议版本、附件大小、错误码。
 * 不要用它排正文，也不要为了"科技感"把普通标签改成等宽。
 */
object AppTextStyles {
    /** 时间戳 / 字节数 / 错误码：等宽、12sp。 */
    val Mono = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    )

    /** 更小的元数据行：等宽、11sp，用于消息下方的状态与时间。 */
    val MonoSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
    )

    /** 品牌字标和执行过程均沿用标准字阶。 */
    val BrandWordmark = AppTypography.titleLarge
    val Thought = AppTypography.bodySmall
}
