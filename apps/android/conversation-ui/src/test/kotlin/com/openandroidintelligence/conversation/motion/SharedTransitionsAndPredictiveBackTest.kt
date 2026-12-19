package com.openandroidintelligence.conversation.motion

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.runtime.Composable

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedTransitionsAndPredictiveBackTest : SharedTransitionsAndPredictiveBackFixture() {
    @Test
    fun sharedTransitionKeysProvideStableUniqueEnglishKeys() {
        val keys = setOf(
            SharedTransitionKeys.rootSurface(),
            SharedTransitionKeys.rootSurface("login"),
            SharedTransitionKeys.loginCard(),
            SharedTransitionKeys.loginCard("oauth"),
            SharedTransitionKeys.settingsCategoryCard("appearance"),
            SharedTransitionKeys.composerContainer(),
            SharedTransitionKeys.composerAction(),
            SharedTransitionKeys.composerAction("send-stop"),
            SharedTransitionKeys.expandableCard("thought-1"),
            SharedTransitionKeys.morphingButton("primary-submit"),
        )
        assertEquals(10, keys.size)
        assertTrue(SharedTransitionKeys.settingsCategoryCard("gateway").startsWith("settings_category_card:"))
    }

    @OptIn(ExperimentalSharedTransitionApi::class)
    @Test
    fun boundsTransformUsesExpressiveOrStandardSpringAndSnapsWhenReduced() {
        val from = Rect(0f, 0f, 100f, 100f)
        val to = Rect(20f, 20f, 220f, 220f)

        for (expressive in listOf(true, false)) {
            val scheme = if (expressive) MotionScheme.expressive() else MotionScheme.standard()
            val bounds = MotionSpecs.boundsTransform(false, expressive).createAnimationSpec(from, to)
            val expected = TargetBasedAnimation(scheme.defaultSpatialSpec(), Rect.VectorConverter, from, to)
            val actual = TargetBasedAnimation(bounds, Rect.VectorConverter, from, to)
            assertEquals(expected.getValueFromNanos(64_000_000L), actual.getValueFromNanos(64_000_000L))
            assertEquals(Rect.VisibilityThreshold, (bounds as SpringSpec<Rect>).visibilityThreshold)
        }

        val reduced = MotionSpecs.boundsTransform(reduced = true, expressive = true).createAnimationSpec(from, to)
        assertTrue(reduced is SnapSpec<Rect>)
    }

    @OptIn(ExperimentalSharedTransitionApi::class)
    @Test
    fun m3SharedBoundsAndElementDegradeSafelyWithoutHostScope() {
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = false) {
                Box(
                    Modifier
                        .size(120.dp)
                        .m3SharedBounds(key = SharedTransitionKeys.loginCard(), clipShape = RoundedCornerShape(16.dp))
                        .m3SharedElement(key = SharedTransitionKeys.morphingButton("save")),
                ) {
                    Text("NoHostFallback")
                }
            }
        }
        compose.onNodeWithText("NoHostFallback").assertIsDisplayed()
    }

    @OptIn(ExperimentalSharedTransitionApi::class)
    @Test
    fun ensureSharedTransitionHostReusesOuterScopeWithoutDoubleNesting() {
        var outerScope: SharedTransitionScope? = null
        var innerScope: SharedTransitionScope? = null

        compose.setContent {
            AppSharedTransitionHost {
                outerScope = LocalSharedTransitionScope.current
                EnsureSharedTransitionHost {
                    innerScope = LocalSharedTransitionScope.current
                    Text("NestedHost")
                }
            }
        }
        compose.waitForIdle()
        assertNotNull(outerScope)
        assertSame("外层已提供作用域时不应重复创建新 SharedTransitionLayout", outerScope, innerScope)
    }

    @Test
    fun sharedBoundsAndElementTransitionInStandardMode() {
        verifySharedBoundsAndElementTransition(reduceMotion = false)
    }

    @Test
    fun sharedBoundsAndElementTransitionInReducedMode() {
        verifySharedBoundsAndElementTransition(reduceMotion = true)
    }

    @OptIn(ExperimentalSharedTransitionApi::class)
    private fun verifySharedBoundsAndElementTransition(reduceMotion: Boolean) {
        var expanded by mutableStateOf(false)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = reduceMotion) {
                EnsureSharedTransitionHost {
                    Box(Modifier.size(260.dp)) {
                        AnimatedContent(
                            targetState = expanded,
                            transitionSpec = {
                                (fadeIn(MotionSpecs.fade(reduceMotion)) togetherWith fadeOut(MotionSpecs.fade(reduceMotion))).using(null)
                            },
                            label = "shared-bounds-test",
                        ) { isExpanded ->
                            ProvideSharedVisibilityScope {
                                SharedBoundsCard(isExpanded)
                            }
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("CollapsedCard").assertIsDisplayed()
        val startPx = with(compose.density) { 100.dp.toPx() }
        val endPx = with(compose.density) { 220.dp.toPx() }

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { expanded = true }
        compose.waitForIdle()
        repeat(3) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        if (!reduceMotion) {
            val midWidth = compose.onNodeWithTag("shared-card-expanded").fetchSemanticsNode().boundsInRoot.width
            assertTrue(
                "标准模式下共享边界中段宽度应处于起止之间 ($startPx..$endPx), actual=$midWidth",
                midWidth in (startPx + 1f)..(endPx - 1f),
            )
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("ExpandedCard").assertIsDisplayed()
        assertEquals(endPx, compose.onNodeWithTag("shared-card-expanded").fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @OptIn(ExperimentalSharedTransitionApi::class)
    @Composable
    private fun SharedBoundsCard(isExpanded: Boolean) {
        if (!isExpanded) {
            Box(
                Modifier
                    .m3SharedBounds(
                        key = SharedTransitionKeys.expandableCard("card-1"),
                        clipShape = RoundedCornerShape(12.dp),
                    )
                    .size(100.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Text(
                    "CollapsedCard",
                    modifier = Modifier.m3SharedElement(
                        key = SharedTransitionKeys.morphingButton("icon-1"),
                        clipShape = RoundedCornerShape(8.dp),
                    ),
                )
            }
        } else {
            Box(
                Modifier
                    .m3SharedBounds(
                        key = SharedTransitionKeys.expandableCard("card-1"),
                        resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                        clipShape = RoundedCornerShape(20.dp),
                    )
                    .size(220.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Box(Modifier.fillMaxSize().testTag("shared-card-expanded")) {
                    Text(
                        "ExpandedCard",
                        modifier = Modifier.m3SharedElement(
                            key = SharedTransitionKeys.morphingButton("icon-1"),
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun navEnterProducesMidTransitionHorizontalSlideOnlyInStandardMode() {
        var reduceMotion by mutableStateOf(false)
        var page by mutableStateOf(0)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = reduceMotion) {
                key(reduceMotion) {
                    AnimatedContent(
                        targetState = page,
                        transitionSpec = {
                            AppTransitions.navEnter(reduceMotion) togetherWith AppTransitions.navExit(reduceMotion)
                        },
                        label = "nav-enter-clock-test",
                    ) { target ->
                        Box(Modifier.size(240.dp).testTag("nav-page-$target")) {
                            Text("Page $target")
                        }
                    }
                }
            }
        }

        fun sampleMidFrameOffset(reduced: Boolean): Float {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle {
                reduceMotion = reduced
                page = 0
            }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            compose.runOnIdle { page = 1 }
            compose.waitForIdle()
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            val left = compose.onNodeWithTag("nav-page-1").fetchSemanticsNode().positionInRoot.x
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            return left
        }

        val standardMidX = sampleMidFrameOffset(reduced = false)
        assertTrue("标准态 navEnter 中段应仍在右侧滑入中: $standardMidX", standardMidX > 10f)
        val reducedMidX = sampleMidFrameOffset(reduced = true)
        assertEquals(0f, reducedMidX, 0.5f)
    }

    @Test
    fun navPageTransitionDecorationDegradesSafelyAndAppliesEffectsSpecs() {
        var page by mutableStateOf(0)
        var reducedDecorationSame = false
        var noScopeDecorationSame = false
        val probeBase = Modifier.padding(2.dp)

        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = false) {
                reducedDecorationSame = probeBase.navPageTransitionDecoration(
                    roleProvider = { NavPageTransitionRole.FOREGROUND },
                    reduced = true,
                ) === probeBase
                noScopeDecorationSame = probeBase.navPageTransitionDecoration(
                    roleProvider = { NavPageTransitionRole.BACKGROUND },
                    reduced = false,
                ) === probeBase

                AnimatedContent(
                    targetState = page,
                    transitionSpec = {
                        (AppTransitions.navEnter(false) togetherWith AppTransitions.navExit(false)).apply {
                            targetContentZIndex = 1f
                        }
                    },
                    label = "nav-decoration-test",
                ) { target ->
                    ProvideSharedVisibilityScope {
                        DecoratedPage(target, page)
                    }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(reducedDecorationSame)
        assertTrue(noScopeDecorationSame)
        compose.onNodeWithText("DecoratedPage 0").assertIsDisplayed()

        compose.runOnIdle { page = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("DecoratedPage 1").assertIsDisplayed()
    }

    @Composable
    private fun DecoratedPage(target: Int, page: Int) {
        val role = if (target == page) NavPageTransitionRole.FOREGROUND else NavPageTransitionRole.BACKGROUND
        Box(
            Modifier
                .size(200.dp)
                .background(MaterialTheme.colorScheme.surface)
                .navPageTransitionDecoration(
                    roleProvider = { role },
                    reduced = false,
                ),
        ) {
            Text("DecoratedPage $target")
        }
    }
}

abstract class SharedTransitionsAndPredictiveBackFixture {
    @get:Rule
    val compose = createComposeRule()
}
