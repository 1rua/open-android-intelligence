package com.openandroidintelligence.design.components

import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LoadingIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/** 减少动态时固定在不定进度图形的第一帧，保持加载语义且不启动循环。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppLoadingIndicator(modifier: Modifier = Modifier) {
    if (LocalMotionPolicy.current.isReduced) {
        LoadingIndicator(
            progress = { 0f },
            modifier = modifier.progressSemantics(),
            polygons = LoadingIndicatorDefaults.IndeterminateIndicatorPolygons,
        )
    } else {
        LoadingIndicator(modifier = modifier)
    }
}
