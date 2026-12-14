package com.openandroidintelligence.mobile.onboarding.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 当前步骤从 1 开始。标题与步骤文字由官方顶栏排布，进度只朗读一次。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingStepHeader(
    categoryTitle: String,
    stepIndex: Int,
    totalSteps: Int = 5,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress by animateFloatAsState(
        targetValue = stepIndex.toFloat() / totalSteps,
        animationSpec = MotionSpecs.morph(LocalMotionPolicy.current.isReduced),
        label = "onboarding-step",
    )
    Column(modifier.fillMaxWidth()) {
        TopAppBar(
            title = { Text(categoryTitle, style = MaterialTheme.typography.titleMedium) },
            navigationIcon = {
                IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(UiR.string.common_action_back))
                }
            },
            actions = {
                val current = stepIndex.toString().padStart(2, '0')
                val total = totalSteps.toString().padStart(2, '0')
                Text(
                    text = "$current/$total",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(end = Dimensions.SpaceMedium).semantics {
                        progressBarRangeInfo = ProgressBarRangeInfo(
                            stepIndex.toFloat(), 1f..totalSteps.toFloat(), (totalSteps - 2).coerceAtLeast(0),
                        )
                    },
                )
            },
        )
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
        )
    }
}
