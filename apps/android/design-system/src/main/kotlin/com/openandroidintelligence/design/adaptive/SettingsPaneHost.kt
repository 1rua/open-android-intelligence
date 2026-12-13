package com.openandroidintelligence.design.adaptive

import androidx.compose.runtime.compositionLocalOf

/** 侧栏里的设置页按需借用宿主的详情区域，避免用已收窄的列表宽度判断是否能分栏。 */
val LocalSettingsDetailHost = compositionLocalOf<((Boolean) -> Unit)?> { null }
