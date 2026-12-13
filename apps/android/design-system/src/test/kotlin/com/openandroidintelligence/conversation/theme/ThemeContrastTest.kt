package com.openandroidintelligence.conversation.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * 主题守卫测试。
 *
 * 默认外观走系统动态取色（Monet），但用户随时可能关掉它去选一套预设，所以**每一套预设**
 * 都必须独立满足可读性要求：不能只有"默认那套"经过验证。
 */
class ThemeContrastTest {

    private val allSchemes = ThemePalette.entries.flatMap { palette ->
        listOf(palette.label to palette.lightScheme(), palette.label + "-dark" to palette.darkScheme())
    }

    @Test
    fun everyPresetKeepsReadableTextOnAllUsedTonalSurfaces() {
        allSchemes.forEach { (name, scheme) ->
            surfaces(scheme).forEach { background ->
                assertContrast("$name outline", scheme.outline, background, minimum = 3.0)
            }
            val surfaces = surfaces(scheme) + listOf(
                scheme.surfaceVariant,
                scheme.secondaryContainer,
                scheme.primaryContainer,
                scheme.tertiaryContainer,
            )
            surfaces.forEach { background ->
                assertContrast("$name onSurface", scheme.onSurface, background)
                assertContrast("$name onSurfaceVariant", scheme.onSurfaceVariant, background)
            }
            listOf(
                "onPrimary" to (scheme.onPrimary to scheme.primary),
                "onPrimaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
                "onSecondary" to (scheme.onSecondary to scheme.secondary),
                "onSecondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
                "onTertiary" to (scheme.onTertiary to scheme.tertiary),
                "onTertiaryContainer" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                "onError" to (scheme.onError to scheme.error),
                "onErrorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
                "inversePrimary" to (scheme.inversePrimary to scheme.inverseSurface),
                "inverseOnSurface" to (scheme.inverseOnSurface to scheme.inverseSurface),
            ).forEach { (role, pair) ->
                assertContrast("$name $role", pair.first, pair.second)
            }
        }
    }

    @Test
    fun savedPresetIdsAndSelectionOrderAreStable() {
        assertEquals(
            listOf("EMBER", "INDIGO", "AZURE", "VIOLET", "CORAL", "GRAPHITE"),
            ThemePalette.entries.map { it.name },
        )
    }

    /** 逐个检查 DESIGN.md 的标准明度，包含主色、反色与中性表面的全部角色。 */
    @Test
    fun presetTonesFollowMaterialToneLadder() {
        ThemePalette.entries.forEach { palette ->
            val light = palette.lightScheme()
            val dark = palette.darkScheme()
            assertTones(palette.label, surfaces(light), listOf(98, 100, 96, 94, 92, 90, 98, 87))
            assertTones(palette.label, surfaces(dark), listOf(6, 4, 10, 12, 17, 22, 24, 6))
            assertTones(palette.label, neutralRoles(light), listOf(98, 10, 10, 90, 30, 20, 95, 80, 50, 80))
            assertTones(palette.label, neutralRoles(dark), listOf(6, 90, 90, 30, 80, 90, 20, 40, 60, 30))
            accents(light).forEach { assertTones(palette.label, it, listOf(40, 100, 90, 10)) }
            accents(dark).forEach { assertTones(palette.label, it, listOf(80, 20, 30, 90)) }
        }
    }

    private fun neutralRoles(scheme: ColorScheme) = with(scheme) {
        listOf(
            background, onBackground, onSurface, surfaceVariant, onSurfaceVariant,
            inverseSurface, inverseOnSurface, inversePrimary, outline, outlineVariant,
        )
    }

    private fun accents(scheme: ColorScheme) = with(scheme) {
        listOf(
            listOf(primary, onPrimary, primaryContainer, onPrimaryContainer),
            listOf(secondary, onSecondary, secondaryContainer, onSecondaryContainer),
            listOf(tertiary, onTertiary, tertiaryContainer, onTertiaryContainer),
            listOf(error, onError, errorContainer, onErrorContainer),
        )
    }

    @Test
    fun fixedRolesKeepEachPresetsColorsAndReadabilityAcrossModes() {
        ThemePalette.entries.forEach { palette ->
            val light = palette.lightScheme()
            val dark = palette.darkScheme()
            assertEquals(palette.name, fixedRoles(light), fixedRoles(dark))
            fixedRoles(light).forEachIndexed { index, roles ->
                assertTones(palette.label, roles, listOf(90, 80, 10, 30))
                // 同一强调色阶的固定角色应与相同明度的容器及前景共用颜色。
                assertEquals(accents(light)[index][2], roles[0])
                assertEquals(accents(dark)[index][0], roles[1])
                assertEquals(accents(light)[index][3], roles[2])
                assertEquals(accents(dark)[index][2], roles[3])
            }
        }
        allSchemes.forEach { (name, scheme) ->
            fixedRoles(scheme).forEach { (fixed, dim, onFixed, variant) ->
                assertContrast("$name fixed", onFixed, fixed)
                assertContrast("$name fixedDim", onFixed, dim)
                assertContrast("$name fixedVariant", variant, fixed)
                assertContrast("$name fixedDimVariant", variant, dim)
            }
        }
    }

    private fun fixedRoles(scheme: ColorScheme) = with(scheme) {
        listOf(
            listOf(primaryFixed, primaryFixedDim, onPrimaryFixed, onPrimaryFixedVariant),
            listOf(secondaryFixed, secondaryFixedDim, onSecondaryFixed, onSecondaryFixedVariant),
            listOf(tertiaryFixed, tertiaryFixedDim, onTertiaryFixed, onTertiaryFixedVariant),
        )
    }

    @Test
    fun everyPresetCoversEveryContainerRoleDistinctly() {
        allSchemes.forEach { (name, scheme) ->
            val containers = listOf(
                scheme.surface,
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
            )
            assertTrue(
                "$name: surface container 层级必须逐级变化，否则容器深浅无法表达: $containers",
                containers.distinct().size == containers.size,
            )
            assertTrue("$name: surfaceTint 必须跟随 primary", scheme.surfaceTint == scheme.primary)
            assertTrue("$name: scrim 必须是纯黑遮罩", scheme.scrim.luminance() == 0f)
        }
    }

    @Test
    fun standaloneStateColorsUseTheBrandFallback() {
        val palette = ThemePalette.EMBER
        assertEquals(appStateColors(palette.lightScheme().primary, darkTheme = false), LightAppStateColors)
        assertEquals(appStateColors(palette.darkScheme().primary, darkTheme = true), DarkAppStateColors)
    }

    @Test
    fun stateColorsKeepReadableContrast() {
        assertStateContrast("浅色基准", LightAppStateColors)
        assertStateContrast("深色基准", DarkAppStateColors)
        ThemePalette.entries.forEach { palette ->
            assertHarmonizedContrast(palette.label, palette.lightScheme(), dark = false)
            assertHarmonizedContrast(palette.label, palette.darkScheme(), dark = true)
        }
    }

    private fun assertStateContrast(label: String, state: AppStateColors) {
        assertContrast("$label success", state.success, state.onSuccess)
        assertContrast("$label successContainer", state.onSuccessContainer, state.successContainer)
        assertContrast("$label warning", state.warning, state.onWarning)
        assertContrast("$label warningContainer", state.onWarningContainer, state.warningContainer)
    }

    private fun assertHarmonizedContrast(name: String, scheme: ColorScheme, dark: Boolean) {
        val label = "$name dark=$dark"
        val state = appStateColors(scheme.primary, dark)
        assertStateContrast(label, state)
        surfaces(scheme).forEach { background ->
            assertContrast("$label success", state.success, background)
            assertContrast("$label warning", state.warning, background)
        }
    }

    private fun surfaces(scheme: ColorScheme) = listOf(
        scheme.surface,
        scheme.surfaceContainerLowest,
        scheme.surfaceContainerLow,
        scheme.surfaceContainer,
        scheme.surfaceContainerHigh,
        scheme.surfaceContainerHighest,
        scheme.surfaceBright,
        scheme.surfaceDim,
    )

    @Test
    fun statusHuesFollowTheSelectedPrimaryAndKeepTheirMeaning() {
        listOf(false, true).forEach { dark ->
            // 选择分别落在绿色和琥珀色两侧的主色，避免同向调和达到同一上限。
            val warm = appStateColors(Color.Red, dark)
            val cool = appStateColors(Color.Cyan, dark)
            assertNotEquals(warm.success, cool.success)
            assertNotEquals(warm.warning, cool.warning)
            listOf(warm, cool).forEach { state ->
                val green = state.success
                val amber = state.warning
                assertTrue(green.green > green.red && green.green > green.blue)
                assertTrue(amber.red > amber.green && amber.green > amber.blue)
            }
        }
    }

    private fun assertContrast(label: String, foreground: Color, background: Color, minimum: Double = 4.5) {
        val a = foreground.luminance()
        val b = background.luminance()
        val ratio = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        assertTrue("$label 对比度不足: $foreground / $background = $ratio", ratio >= minimum)
    }

    private fun assertTones(name: String, colors: List<Color>, expected: List<Int>) {
        assertEquals(name, expected.size, colors.size)
        colors.zip(expected).forEach { (color, tone) ->
            assertTone("$name $color", color, tone.toDouble())
        }
    }

    // 以独立的 CIE L* 测量值核验 HCT 明度，允许 8 位色值取整产生的误差。
    private fun assertTone(label: String, color: Color, expected: Double) {
        val lab = DoubleArray(3)
        ColorUtils.RGBToLAB(
            (color.red * 255).roundToInt(),
            (color.green * 255).roundToInt(),
            (color.blue * 255).roundToInt(),
            lab,
        )
        assertEquals(label, expected, lab[0], 0.3)
    }
}
