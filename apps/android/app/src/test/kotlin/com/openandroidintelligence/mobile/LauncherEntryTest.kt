package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LauncherEntryTest {
    @Test
    fun firstLaunchKeepsTheInstalledLauncherEnabledWhenPreferencesAreLoaded() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val installedLauncher = launcher(app)

        val appearance = AppearancePreferences(app)
        assertFalse(appearance.settings.value.dynamicIconColor)
        assertEquals(installedLauncher, launcher(app))
        assertEquals(LauncherIconManager.ALIAS_CLASSIC, installedLauncher)
    }

    @Test
    fun explicitIconChoicesSurvivePreferenceReloadsAndKeepOneLauncher() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val appearance = AppearancePreferences(app)
        appearance.setDynamicIconColor(true)
        assertEquals(LauncherIconManager.ALIAS_THEMED, launcher(app))
        val reloaded = AppearancePreferences(app)
        assertTrue(reloaded.settings.value.dynamicIconColor)
        assertEquals(LauncherIconManager.ALIAS_THEMED, launcher(app))
        reloaded.setDynamicIconColor(false)
        assertEquals(LauncherIconManager.ALIAS_CLASSIC, launcher(app))
        assertFalse(AppearancePreferences(app).settings.value.dynamicIconColor)
        assertEquals(LauncherIconManager.ALIAS_CLASSIC, launcher(app))
    }

    private fun launcher(app: Application): String {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        return app.packageManager.queryIntentActivities(intent, 0).single().activityInfo.name
    }
}
