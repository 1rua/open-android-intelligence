package com.openandroidintelligence.screen

import com.openandroidintelligence.ui.resources.R

import android.content.res.Configuration
import android.view.View.MeasureSpec
import android.widget.Button
import android.widget.ScrollView
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [31, 34], qualifiers = "w640dp-h320dp-land-mdpi")
class PhoneControlOverlayLayoutTest {
    @Test
    fun confirmationKeepsAllActionsTouchableWhenTheDetailNeedsScrolling() {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val config = Configuration(service.resources.configuration).apply { fontScale = 1.5f }
        val context = service.createConfigurationContext(config)
        val density = context.resources.displayMetrics.density
        val panel = PhoneControlOverlayView(
            context, systemPhoneControlOverlayColors(context),
            context.getString(R.string.remote_phone_sms_confirmation_title),
            context.getString(R.string.remote_phone_sms_confirmation, "+15550000777", 7, "1234567890\n".repeat(80)),
            { error("测量时不能批准") }, { error("测量时不能停止") },
        )
        fun limit(dp: Int) = MeasureSpec.makeMeasureSpec((dp * density).roundToInt(), MeasureSpec.AT_MOST)
        panel.measure(limit(640), limit(320))
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        val detail = panel.getChildAt(1) as ScrollView
        assertTrue(detail.height > 0 && detail.canScrollVertically(1))
        for (index in 2..4) {
            val button = panel.getChildAt(index) as Button
            val target = (48 * density).roundToInt()
            assertTrue("${button.text} 实际热区 ${button.width} × ${button.height}", minOf(button.width, button.height) >= target)
            assertTrue(button.bottom <= panel.height - panel.paddingBottom)
        }
    }
}
