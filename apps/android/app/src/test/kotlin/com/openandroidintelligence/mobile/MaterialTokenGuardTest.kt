package com.openandroidintelligence.mobile

import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视觉令牌守卫。
 *
 * 1. 硬编码色值会让系统动态取色（Monet）和深浅主题被悄悄绕过，必须严格禁止；
 * 2. 圆角与尺寸守卫采用合理区间（Sanity Bounds）策略，既防止极端异常值或层级倒置，
 *    又避免微调视觉参数时因死板白名单产生误报阻塞。
 */
class MaterialTokenGuardTest {

    @Test fun detectsAliasedComposeColorAndIgnoresCommentsAndStrings() {
        assertEquals(
            listOf("HARDCODED_COLOR"),
            rulesIn(
                """
                import androidx.compose.ui.graphics.Color as Tint
                // Color(0xFFFFFFFF) 只是示例。
                val label = "Color(0xFF000000)"
                val background = Tint(0xFF12_3456)
                """,
            ),
        )
    }

    @Test fun detectsNativeColorLiteralsWithoutTreatingPixelMasksAsColors() {
        assertEquals(
            List(4) { "HARDCODED_COLOR" },
            rulesIn(
                """
                import android.graphics.Color as NativeColor
                val errorContainer = 0xff8c1d18.toInt()
                val hint = NativeColor.parseColor("#00FF00")
                val background = NativeColor.WHITE
                val fill = Color(red = 0.9f, green = 0f, blue = 0f)
                val redChannel = pixels and 0x00ff0000
                val alphaOnly = NativeColor.TRANSPARENT
                """,
            ),
        )
    }

    @Test fun detectsLiteralTypographyAndMotionFactoriesIncludingAliases() {
        assertEquals(
            listOf("HARDCODED_FONT_SIZE", "HARDCODED_MOTION", "HARDCODED_MOTION"),
            rulesIn(
                """
                import androidx.compose.ui.unit.sp as fontSize
                import androidx.compose.animation.core.tween as transition
                import androidx.compose.animation.core.keyframes
                val titleSize = (21.5).fontSize
                val fading = transition<Float>(durationMillis = 120)
                val reveal = keyframes<Float> { durationMillis = 250 }
                val bodySize = MaterialTheme.typography.bodyMedium.fontSize
                val standard = MotionSpecs.spatialFast(false)
                """,
            ).sorted(),
        )
    }

    @Test fun detectsLegacyControlsAndComposedUsedThroughImports() {
        assertEquals(
            listOf("COMPOSED_MODIFIER", "LEGACY_COMPONENT", "LEGACY_COMPONENT"),
            rulesIn(
                """
                import androidx.compose.ui.composed as composeModifier
                import com.openandroidintelligence.conversation.components.M3MorphingButton as OldButton
                fun controls() {
                    OldButton(onClick = {})
                    Modifier.bouncyClickable {}
                    Modifier.composeModifier { this }
                    Button(onClick = {}) {}
                }
                """,
            ).sorted(),
        )
    }

    @Test fun flagsRawMotionPolicyReadsButAcceptsPreferencesAndResolvedFlags() {
        assertEquals(
            List(3) { "RAW_MOTION_PREFERENCE" },
            rulesIn(
                """
                import com.openandroidintelligence.ui.design.LocalMotionPolicy as PolicyLocal
                import com.openandroidintelligence.ui.design.MotionPolicy as Policy
                fun render(settings: AppearanceSettings, external: Policy) {
                    val policy = PolicyLocal.current
                    val saved = settings.reduceMotion
                    val a = PolicyLocal.current.reduceMotion
                    val b = policy.reduceMotion
                    val c = external.reduceMotion
                    val reduced = policy.isReduced
                }
                """,
            ),
        )
    }

    @Test fun flagsPressScaleButAcceptsUnrelatedLayoutScale() {
        assertEquals(
            listOf("PRESS_SCALE"),
            rulesIn(
                """
                fun scaleOnPress(source: MutableInteractionSource) {
                    val pushed by source.collectIsPressedAsState()
                    val factor by animateFloatAsState(if (pushed) 0.96f else 1f)
                    val motion = Modifier.graphicsLayer { scaleX = factor; scaleY = factor }
                    val zoom = Modifier.graphicsLayer { scaleX = 1.25f; scaleY = 1.25f }
                }
                """,
            ),
        )
    }

    @Test fun detectsClickableLayoutUsedAsAControlButAcceptsOfficialControls() {
        assertEquals(
            listOf("HAND_DRAWN_CONTROL"),
            rulesIn(
                """
                import androidx.compose.foundation.layout.Row as Horizontal
                fun actions(onCopy: () -> Unit, onDismiss: () -> Unit) {
                    Horizontal(Modifier.clickable(onClick = onCopy)) { Icon(vector, description) }
                    IconButton(onClick = onCopy) { Icon(vector, description) }
                    Box(Modifier.fillMaxSize().clickable(onClick = onDismiss)) {
                        DialogContent()
                    }
                }
                """,
            ),
        )
    }

    @Test fun flagsNullClickIndicationButAcceptsNullClickLabel() {
        assertEquals(
            List(3) { "MISSING_INDICATION" },
            rulesIn(
                """
                fun controls(source: MutableInteractionSource) {
                    val noRipple = null
                    Modifier.clickable(source, null) {}
                    Modifier.clickable(interactionSource = source, indication = noRipple) {}
                    Modifier.toggleable(false, source, if (pressed) null else LocalIndication.current) {}
                    Modifier.clickable(false, null) {}
                    Modifier.clickable(onClickLabel = null) {}
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim)
                        .clickable(interactionSource = source, indication = null,
                            onClickLabel = dismissLabel, onClick = onDismiss))
                }
                """,
            ),
        )
    }

    @Test fun flagsPressedColorWithTheSameRippleButAcceptsSeparateSources() {
        assertEquals(
            listOf("DOUBLE_PRESS_FEEDBACK"),
            rulesIn(
                """
                fun actions(source: MutableInteractionSource, other: MutableInteractionSource) {
                    val isDown by source.collectIsPressedAsState()
                    val target = if (isDown) MaterialTheme.colorScheme.primary else Color.Transparent
                    val paint by animateColorAsState(target)
                    Surface(onClick = {}, color = paint, interactionSource = source) {}
                    Surface(onClick = {}, color = paint, interactionSource = other) {}
                    val style = rememberStyle(scalePressed = isDown)
                    Surface(onClick = {}, color = style.containerColor, interactionSource = source) {}
                }
                """,
            ),
        )
    }

    private fun rulesIn(source: String): List<String> = MaterialTokenSourceGuard().use { guard ->
        guard.inspect("app/src/main/kotlin/Sample.kt", source.trimIndent()).map { it.rule }
    }

    @Test fun materialSourcesDoNotAddOrKeepStaleExceptions() {
        val root = androidRoot()
        val baseline = root.resolve("ci/material-token-baseline.txt").readLines()
        val report = materialBaselineReport(baseline, inspectMaterialSources(root))
        assertTrue("Material 3 源码守卫未通过\n$report", report.isEmpty())
    }

    @Test fun consumesOneExistingExceptionAndReportsNewAndRemovedOccurrences() {
        val source = """
            fun old() = Color(0xFF112233)
            fun moved() = Color(0xFF112233)
            fun removed() = Color(0xFF112233)
        """.trimIndent()
        MaterialTokenSourceGuard().use { guard ->
            val path = "plugin-ui/src/main/kotlin/Sample.kt"
            val original = guard.inspect(path, source)
            val originalEntries = materialBaselineEntries(original).keys
            val revised = guard.inspect(path, "\n\n" + source.replace("fun removed() = Color(0xFF112233)", "")) +
                guard.inspect("assistant-holder/src/main/kotlin/Sample.kt", "fun old() = Color(0xFF112233)")
            assertEquals("", materialBaselineReport(originalEntries.toList(), original))
            val report = materialBaselineReport(originalEntries.toList(), revised)
            assertTrue(report.contains("新增违规：assistant-holder/src/main/kotlin/Sample.kt:1"))
            assertTrue(report.contains("删除已失效的存量条目") && report.contains("\tremoved\t"))
            assertTrue(!report.contains("新增违规：plugin-ui"))
        }
    }

    @Test fun detectsAdditionalOccurrenceInsideAnExistingDeclaration() {
        MaterialTokenSourceGuard().use { guard ->
            val path = "app/src/main/kotlin/Sample.kt"
            val base = guard.inspect(path, "fun item() { Color(0xFF112233) }")
            val changed = guard.inspect(path, "fun item() { Color(0xFF112233); Color(0xFF112233) }")
            val report = materialBaselineReport(materialBaselineEntries(base).keys.toList(), changed)
            assertTrue(report.contains("新增违规：app/src/main/kotlin/Sample.kt:1"))
        }
    }

    @Test fun appScreensCornerRadiusWithinSanityBounds() {
        val root = androidRoot().resolve("app/src/main/kotlin")
        assertTrue("找不到 UI 源码根目录", root.exists())

        val dpBounds = 0..48
        val percentBounds = 0..100
        val offenders = mutableListOf<String>()

        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                HARDCODED_DP_RADIUS.findAll(text)
                    .map { it.groupValues[1].toInt() }
                    .filter { it !in dpBounds }
                    .forEach { offenders += "${file.name}:${it}dp" }
                HARDCODED_PERCENT_RADIUS.findAll(text)
                    .map { it.groupValues[1].toInt() }
                    .filter { it !in percentBounds }
                    .forEach { offenders += "${file.name}:${it}%" }
            }

        assertTrue(
            "圆角字面量超出合理区间（dp: $dpBounds, percent: $percentBounds）：${offenders.joinToString()}",
            offenders.isEmpty(),
        )
    }

    @Test fun designTokenRadiusAndDimensionsWithinSanityBounds() {
        val radii = listOf(
            AppRadius.ExtraSmall,
            AppRadius.Small,
            AppRadius.Compact,
            AppRadius.Medium,
            AppRadius.Bubble,
            AppRadius.Large,
            AppRadius.ExtraLarge,
        )
        assertTrue("AppRadius 令牌必须处于合理圆角区间 0.dp..48.dp", radii.all { it in 0.dp..48.dp })
        assertTrue(
            "AppRadius 令牌应保持非递减层级顺序",
            radii.zipWithNext().all { (smaller, larger) -> smaller <= larger },
        )

        val spacings = listOf(
            Dimensions.SpaceTiny,
            Dimensions.SpaceSmall,
            Dimensions.SpaceCompact,
            Dimensions.SpaceMedium,
            Dimensions.ScreenHorizontal,
            Dimensions.ScreenVertical,
            Dimensions.SpaceLarge,
            Dimensions.SpaceXLarge,
        )
        assertTrue("间距令牌必须处于合理正区间 1.dp..64.dp", spacings.all { it in 1.dp..64.dp })
        assertTrue(
            "最小触控热区令牌必须在 48.dp..64.dp",
            Dimensions.MinimumTouchTarget in 48.dp..64.dp,
        )

        val icons = listOf(
            Dimensions.SmallIcon,
            Dimensions.Icon,
            Dimensions.LeadingIconContainer,
            Dimensions.DockedBall,
            Dimensions.BrandMark,
            Dimensions.Progress,
        )
        assertTrue("图标与浮球尺寸必须在合理区间 12.dp..72.dp", icons.all { it in 12.dp..72.dp })
        assertTrue(
            "图标尺寸层级应满足 SmallIcon <= Icon <= LeadingIconContainer <= DockedBall",
            Dimensions.SmallIcon <= Dimensions.Icon &&
                Dimensions.Icon <= Dimensions.LeadingIconContainer &&
                Dimensions.LeadingIconContainer <= Dimensions.DockedBall,
        )

        assertTrue(
            "窗口断点必须在合理区间且满足 Medium < Expanded",
            Dimensions.MediumWindow in 480.dp..720.dp &&
                Dimensions.ExpandedWindow in 720.dp..1200.dp &&
                Dimensions.MediumWindow < Dimensions.ExpandedWindow,
        )
    }

    private val HARDCODED_DP_RADIUS = Regex("""RoundedCornerShape\(\s*(\d+)\s*\.dp""")
    private val HARDCODED_PERCENT_RADIUS = Regex("""RoundedCornerShape\(\s*(?:percent\s*=\s*)?(\d+)\s*(?:,|\))""")
}
