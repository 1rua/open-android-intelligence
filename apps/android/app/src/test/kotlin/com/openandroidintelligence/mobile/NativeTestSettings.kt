package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.diagnostics.AndroidAuditStore
import com.openandroidintelligence.mobile.diagnostics.InMemoryAuditSink
import com.openandroidintelligence.mobile.phone.PhoneSettings

internal fun nativeTestSettings(): PlatformSettingsEnvironment {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val sink = InMemoryAuditSink()
    return PlatformSettingsEnvironment(AndroidAuditStore(sink), sink, PhoneSettings(context), AppearancePreferences(context))
}
