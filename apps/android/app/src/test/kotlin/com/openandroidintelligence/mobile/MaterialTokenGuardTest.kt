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
        val source = """
            import androidx.compose.ui.graphics.Color as Tint
            // Color(0xFFFFFFFF) 只是示例。
            val label = "Color(0xFF000000)"
            val background = Tint(0xFF12_3456)
        """
        assertEquals(listOf("HARDCODED_COLOR"), rulesIn(source))
    }

    @Test fun detectsNativeColorLiteralsWithoutTreatingPixelMasksAsColors() {
        val source = """
            import android.graphics.Color as NativeColor
            val errorContainer = 0xff8c1d18.toInt()
            val hint = NativeColor.parseColor("#00FF00")
            val background = NativeColor.WHITE
            val fill = Color(red = 0.9f, green = 0f, blue = 0f)
            val redChannel = pixels and 0x00ff0000
            val alphaOnly = NativeColor.TRANSPARENT
        """
        assertEquals(List(4) { "HARDCODED_COLOR" }, rulesIn(source))
    }

    @Test fun detectsConvertedColorArgumentsButAcceptsResolvedColorsAndChannelMasks() {
        val source = """
            fun paint(colors: Palette, pixels: Int) {
                setTextColor(0xff8c1d18.toInt())
                view.setBackgroundColor((0xff_12_34_56).toInt())
                drawable.setColor(0xFF001122L.toInt())
                val fill = Color(0xff8c1d18.toInt())
                val border = Color(0xff8c1d18.toLong())
                val dynamic = Color(colors.onSurface.toLong())
                val channel = Color((pixels and 0x00ff0000).toLong())
                view.setTextColor(colors.onSurface)
                view.setBackgroundColor(pixels and 0x00ff0000)
                consume(0xff8c1d18.toInt())
            }
        """
        assertEquals((2..6).map { "HARDCODED_COLOR" to it }, findingsIn(source).map { it.rule to it.line })
    }

    @Test fun detectsAllOverlayColorArgumentsWithoutTreatingOtherPrimaryValuesAsColors() {
        val roles = listOf(
            "surfaceContainerHigh", "onSurface", "onSurfaceVariant", "primary", "onPrimary",
            "secondaryContainer", "onSecondaryContainer", "error", "onError",
        )
        val literal = "0xff8c1d18.toInt()"
        val named = roles.joinToString { "$it = $literal" }
        val positional = roles.joinToString { literal }
        val resolved = roles.joinToString { "colors.$it" }
        val source = """
            val custom = PhoneControlOverlayColors($named)
            val fallback = PhoneControlOverlayColors($positional)
            val signed = PhoneControlOverlayColors(primary = -1, onPrimary = 0)
            val palette = PhoneControlOverlayColors($resolved)
            val flags = Flags(primary = 0x00ff0000)
        """
        val expected = listOf(1, 2).flatMap { line -> List(9) { "HARDCODED_COLOR" to line } } + List(2) { "HARDCODED_COLOR" to 3 }
        assertEquals(expected, findingsIn(source).map { it.rule to it.line })
    }

    @Test fun detectsLiteralTypographyAndMotionFactoriesIncludingAliases() {
        val source = """
            import androidx.compose.ui.unit.sp as fontSize
            import androidx.compose.animation.core.tween as transition
            import androidx.compose.animation.core.keyframes
            val titleSize = (21.5).fontSize
            val fading = transition<Float>(durationMillis = 120)
            val reveal = keyframes<Float> { durationMillis = 250 }
            val bodySize = MaterialTheme.typography.bodyMedium.fontSize
            val standard = MotionSpecs.spatialFast(false)
        """
        assertEquals(listOf("HARDCODED_FONT_SIZE", "HARDCODED_MOTION", "HARDCODED_MOTION"), rulesIn(source).sorted())
    }

    @Test fun detectsDirectDurationSpecsAndExplicitTonalElevation() {
        val source = """
            import androidx.compose.animation.core.TweenSpec as ManualTween
            fun item() {
                val first = ManualTween<Float>(120)
                val second = KeyframesSpec(config)
                Surface(tonalElevation = 2.dp) { Text("title") }
                Surface(shadowElevation = 4.dp) { Text("title") }
            }
        """
        assertEquals(
            listOf("HARDCODED_MOTION", "HARDCODED_MOTION", "TONAL_ELEVATION"),
            rulesIn(source).sorted(),
        )
    }

    @Test fun acceptsOnlyCentralTypographyTokensAndStillChecksComponentsAndOtherRules() {
        val source = """
            import androidx.compose.ui.unit.sp as unit
            val AppTypography = Typography(
                bodyLarge = TextStyle(fontSize = 16.unit, lineHeight = 24.unit, letterSpacing = 0.2.unit),
            )
            object AppTextStyles {
                val Mono = TextStyle(fontSize = 12.unit, color = Color(0xff123456))
                fun Preview() = Text("Preview", fontSize = 17.unit)
            }
            val other = TextStyle(fontSize = 14.unit)
            fun Screen() {
                val AppTypography = Typography(bodySmall = TextStyle(fontSize = 10.unit))
            }
        """.trimIndent()
        val themes = listOf(
            "conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/theme/AppTypography.kt",
            "design-system/src/main/kotlin/com/openandroidintelligence/design/theme/AppTypography.kt",
        )
        MaterialTokenSourceGuard().use { guard ->
            for (path in themes) {
                val findings = guard.inspect(path, source)
                assertEquals(path, listOf(7, 9, 11), findings.filter { it.rule == "HARDCODED_FONT_SIZE" }.map { it.line })
                assertEquals(path, listOf(6), findings.filter { it.rule == "HARDCODED_COLOR" }.map { it.line })
            }
            val outside = listOf(
                "app/src/main/kotlin/com/openandroidintelligence/mobile/theme/AppTypography.kt",
                "design-system/src/main/kotlin/com/openandroidintelligence/design/components/AppTypography.kt",
            )
            for (path in outside) {
                val findings = guard.inspect(path, source)
                val fontLines = findings.filter { it.rule == "HARDCODED_FONT_SIZE" }.map { it.line }
                assertEquals(path, listOf(3, 3, 3, 6, 7, 9, 11), fontLines)
            }
        }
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
        val source = """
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
        """
        assertEquals(List(3) { "RAW_MOTION_PREFERENCE" }, rulesIn(source))
    }

    @Test fun flagsMotionPolicyReadsInsideScopeFunctionsWithoutConfusingNestedPreferences() {
        assertEquals(
            (4..7).map { "RAW_MOTION_PREFERENCE" to it },
            findingsIn(
                """
                import com.openandroidintelligence.ui.design.LocalMotionPolicy
                fun render(settings: AppearanceSettings) {
                    val policy = LocalMotionPolicy.current
                    val immediate = LocalMotionPolicy.current.let { it.reduceMotion }
                    val named = policy.let { current -> current.reduceMotion }
                    val withReceiver = with(policy) { reduceMotion }
                    val withThis = policy.run { this.reduceMotion }
                    val preferred = settings.let { it.reduceMotion }
                    val shadowed = policy.let { listOf(settings).any { it.reduceMotion } }
                    val saved = policy.run { val reduceMotion = settings.reduceMotion; reduceMotion }
                    val resolved = policy.also { update(it.isReduced) }
                    policy.apply { save(reduceMotion = settings.reduceMotion) }
                    settings.run { save(reduceMotion) }
                }
                """,
            ).map { it.rule to it.line },
        )
    }

    @Test fun flagsDelayedSyntheticPressEventsWithoutBlockingNormalBusinessDelays() {
        assertEquals(
            listOf("deferFeedback", "stretchFeedback").map { "DELAYED_PRESS_FEEDBACK" to it },
            findingsIn(
                """
                import androidx.compose.foundation.interaction.PressInteraction as PointerPress
                import kotlinx.coroutines.delay as waitFor
                suspend fun deferFeedback(ripple: MutableInteractionSource) {
                    val pressed = PointerPress.Press(Offset.Zero)
                    waitFor(80)
                    ripple.emit(pressed)
                }
                suspend fun stretchFeedback(ripple: MutableInteractionSource, pressed: PointerPress.Press) {
                    fun emitRelease() { ripple.tryEmit(PointerPress.Release(pressed)) }
                    waitFor(80)
                    emitRelease()
                }
                suspend fun businessWait(events: MutableSharedFlow<PointerPress.Press>, pressed: PointerPress.Press) {
                    waitFor(80)
                    events.emit(pressed)
                }
                suspend fun immediateFeedback(ripple: MutableInteractionSource, pressed: PointerPress.Press) {
                    ripple.emit(pressed)
                    waitFor(80)
                    savePreferences()
                }
                fun independentEffects(ripple: MutableInteractionSource, pressed: PointerPress.Press) {
                    launch { waitFor(80); savePreferences() }
                    launch { ripple.emit(pressed) }
                }
                """,
            ).map { it.rule to it.declaration.substringBefore('/') },
        )
    }

    @Test fun detectsDelayedReplayOfAnIncomingPressWithAnIndependentSource() {
        assertEquals(
            listOf("DELAYED_PRESS_FEEDBACK"),
            rulesIn(
                """
                import kotlinx.coroutines.delay
                fun replay(clicks: InteractionSource) {
                    val visual = remember { MutableInteractionSource() }
                    clicks.interactions.collect { event ->
                        when (event) {
                            is PressInteraction.Press -> launch {
                                delay(timeout)
                                if (stillPressed) visual.emit(event)
                            }
                            is HoverInteraction.Enter -> launch {
                                delay(timeout)
                                visual.emit(event)
                            }
                        }
                    }
                }
                """,
            ),
        )
    }

    @Test fun flagsPressScaleButAcceptsUnrelatedLayoutScale() {
        val source = """
            import androidx.compose.ui.graphics.graphicsLayer as transformLayer
            fun scaleOnPress(source: MutableInteractionSource, pressed: Boolean, zoom: Float) {
                val pushed by source.collectIsPressedAsState()
                val factor by animateFloatAsState(if (pushed) 0.96f else 1f)
                val motion = Modifier.graphicsLayer { scaleX = factor; scaleY = factor }
                Modifier.scale(scale = if (pressed) 0.96f else 1f)
                Modifier.graphicsLayer(factor, factor)
                Modifier.transformLayer(1f, factor)
                Modifier.graphicsLayer(block = { scaleX = if (pressed) 0.95f else 1f })
                Modifier.graphicsLayer({ scaleY = factor })
                Modifier.transformLayer(block = ({ this.scaleY = factor }))
                val shrink: GraphicsLayerScope.() -> Unit = { scaleX = factor }
                Modifier.graphicsLayer(block = shrink)
                Modifier.graphicsLayer(block = { scaleX = zoom; alpha = if (pressed) 0.8f else 1f })
                Modifier.graphicsLayer(({ scaleY = zoom; rotationX = if (pressed) 1f else 0f }))
                val rotate: GraphicsLayerScope.() -> Unit = { rotationX = if (pressed) 1f else 0f }
                Modifier.graphicsLayer(rotate)
                Modifier.scale(scale = zoom)
                Modifier.graphicsLayer(zoom, zoom, if (pressed) 0.75f else 1f)
                Modifier.graphicsLayer { scaleX = 1.25f; scaleY = 1.25f }
            }
        """
        assertEquals(listOf(5, 6, 7, 8, 9, 10, 11, 13).map { "PRESS_SCALE" to it }, findingsIn(source).map { it.rule to it.line })
    }

    @Test fun flagsOnlyScalesControlledByPressBranches() {
        val source = """
            fun transform(pressed: Boolean, zoom: Float, expanded: Boolean, source: InteractionSource) {
                val down by source.collectIsPressedAsState()
                Modifier.graphicsLayer { if (pressed) { scaleX = 0.95f; scaleY = 0.95f } }
                Modifier.graphicsLayer(block = { if (!down) alpha = 1f else this.scaleY = 0.95f })
                Modifier.graphicsLayer({ when (down) { true -> scaleX = 0.95f; false -> Unit } })
                Modifier.graphicsLayer { when { pressed -> scaleY = 0.95f; else -> Unit } }
                Modifier.graphicsLayer { when { !pressed -> Unit; else -> if (expanded) scaleX = 0.95f } }
                Modifier.graphicsLayer { if (pressed) alpha = 0.8f; scaleX = zoom }
                Modifier.graphicsLayer { when (down) { true -> alpha = 0.8f; else -> Unit }; scaleY = zoom }
                Modifier.graphicsLayer { when { expanded -> scaleX = zoom; down -> alpha = 0.8f } }
                Modifier.graphicsLayer { if (expanded) { scaleX = zoom; if (down) alpha = 0.9f } }
                Modifier.graphicsLayer { if (pressed) model.scaleY = 0.95f }
            }
        """
        assertEquals((3..7).map { "PRESS_SCALE" to it }, findingsIn(source).map { it.rule to it.line })
    }

    @Test fun detectsExplicitGraphicsLayerReceiverWithoutFlaggingIndependentZoom() {
        val findings = findingsIn(
            """
            fun transform(pressed: Boolean, zoom: Float) {
                Modifier.graphicsLayer { this.scaleX = if (pressed) 0.96f else 1f }
                Modifier.graphicsLayer { this.scaleY = if (pressed) 0.98f else 1f }
                Modifier.graphicsLayer { this.scaleX = zoom; this.scaleY = zoom }
                Modifier.graphicsLayer { model.scaleX = if (pressed) 0.96f else 1f }
            }
            """,
        )
        assertEquals(listOf(2, 3).map { "PRESS_SCALE" to it }, findings.map { it.rule to it.line })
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

    @Test fun detectsCustomSurfaceTabsAndLocalClickModifiersButAcceptsContainers() {
        val findings = findingsIn(
            """
            fun actions(onTab: () -> Unit) {
                Surface(modifier = Modifier.clickable(role = Role.Tab, onClick = onTab)) { Row { Text(label) } }
                val m = Modifier.clickable(onClick = onTab)
                Row(m) { Icon(vector, description) }
                val p = m.padding(8.dp)
                Row(modifier = p) { Text(label) }
                Surface(onClick = onTab) { Text(label) }
                Surface { Row(Modifier.clickable(onClick = onTab)) { Text(label) } }
                Row(Modifier.padding(8.dp)) { Text(label) }
                Row(Modifier.then(m)) { Text(label) }
                Box(Modifier.fillMaxSize().clickable(onClick = onDismiss)) { DialogContent() }
                Row(Modifier.clickable { }, content = { Text(label) })
                Column(content = ({ Icon(vector, description) }), modifier = m)
                Row(m, Arrangement.Start, Alignment.CenterVertically, { Text(label) })
                val body: @Composable () -> Unit = { Text(label) }
                Surface(modifier = m, content = body)
                Surface(onClick = onTab, content = { Text(label) })
                Row(Modifier.padding(8.dp), content = { Text(label) })
                Box(Modifier.clickable { }, content = { DialogContent() })
            }
            """,
        )
        assertEquals(listOf(2, 4, 6, 8, 10, 12, 13, 14, 16).map { "HAND_DRAWN_CONTROL" to it }, findings.map { it.rule to it.line })
    }

    @Test fun flagsNullClickIndicationButAcceptsNullClickLabel() {
        assertEquals(
            listOf(3, 4, 5).map { Triple("MISSING_INDICATION", "controls", it) },
            findingsIn(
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
            ).map { Triple(it.rule, it.declaration, it.line) },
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

    private fun rulesIn(source: String): List<String> = findingsIn(source).map { it.rule }

    private fun findingsIn(source: String) = MaterialTokenSourceGuard().use { guard ->
        guard.inspect("app/src/main/kotlin/Sample.kt", source.trimIndent())
    }

    @Test fun materialSourcesMustPassWithoutExceptions() {
        val root = androidRoot()
        val exceptions = root.resolve("ci/material-token-baseline.txt").readLines()
            .filter { it.isNotBlank() && !it.startsWith('#') }
        assertTrue("不允许为界面样式添加豁免：$exceptions", exceptions.isEmpty())
        val report = inspectMaterialSources(root).joinToString("\n") {
            "${it.path}:${it.line} [${it.rule}] ${it.declaration} ${it.snippet}"
        }
        assertTrue("Material 3 源码守卫未通过\n$report", report.isEmpty())
    }

    @Test fun guardReportsEveryOccurrenceWithinTheSameDeclaration() {
        val source = "fun item() { Color(0xFF112233); Color(0xFF112233) }"
        assertEquals(List(2) { "HARDCODED_COLOR" }, rulesIn(source))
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
            AppRadius.ExtraSmall, AppRadius.Small, AppRadius.Compact, AppRadius.Medium,
            AppRadius.Large, AppRadius.Bubble, AppRadius.ExtraLarge,
        )
        assertTrue("AppRadius 令牌必须处于合理圆角区间 0.dp..48.dp", radii.all { it in 0.dp..48.dp })
        assertTrue(
            "AppRadius 令牌应保持非递减层级顺序",
            radii.zipWithNext().all { (smaller, larger) -> smaller <= larger },
        )

        val spacings = listOf(
            Dimensions.SpaceTiny, Dimensions.SpaceSmall, Dimensions.SpaceCompact, Dimensions.SpaceMedium,
            Dimensions.ScreenHorizontal, Dimensions.ScreenVertical, Dimensions.SpaceLarge, Dimensions.SpaceXLarge,
        )
        assertTrue("间距令牌必须处于合理正区间 1.dp..64.dp", spacings.all { it in 1.dp..64.dp })
        assertTrue(
            "最小触控热区令牌必须在 48.dp..64.dp",
            Dimensions.MinimumTouchTarget in 48.dp..64.dp,
        )

        val icons = listOf(
            Dimensions.SmallIcon, Dimensions.Icon, Dimensions.LeadingIconContainer,
            Dimensions.DockedBall, Dimensions.BrandMark, Dimensions.Progress,
        )
        assertTrue("图标与浮球尺寸必须在合理区间 12.dp..72.dp", icons.all { it in 12.dp..72.dp })
        assertTrue(
            "图标尺寸层级应满足 SmallIcon <= Icon <= LeadingIconContainer <= DockedBall",
            Dimensions.SmallIcon <= Dimensions.Icon &&
                Dimensions.Icon <= Dimensions.LeadingIconContainer &&
                Dimensions.LeadingIconContainer <= Dimensions.DockedBall,
        )

        // 五档窗口和铰链分隔通过设计系统的 AdaptiveLayoutTest 逐档验证。
    }

    private val HARDCODED_DP_RADIUS = Regex("""RoundedCornerShape\(\s*(\d+)\s*\.dp""")
    private val HARDCODED_PERCENT_RADIUS = Regex("""RoundedCornerShape\(\s*(?:percent\s*=\s*)?(\d+)\s*(?:,|\))""")
}
