package com.openandroidintelligence.mobile.phone.standby

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.ui.resources.R as UiR

/** 电池优化豁免只影响系统的后台限制，不能替用户开启当前账号的待命。 */
internal fun Context.phoneBackgroundAllowed(): Boolean? = try {
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName)
} catch (failure: SecurityException) {
    Log.w(TAG, "BACKGROUND_STATUS_UNAVAILABLE " + failure.javaClass.simpleName)
    null
}

/** 优先请求本应用的电池优化豁免。部分系统仅提供优化列表或应用详情入口。 */
internal fun requestPhoneBackgroundAccess(context: Context) {
    if (!BuildConfig.ALLOW_PHONE_CONTROL) return
    val app = Uri.fromParts("package", context.packageName, null)
    val candidates = buildList {
        if (context.phoneBackgroundAllowed() != true) {
            add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app))
        }
        add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
    }
    for (intent in candidates) {
        try {
            context.startActivity(intent)
            return
        } catch (failure: ActivityNotFoundException) {
            Log.i(TAG, "BACKGROUND_SETTINGS_MISSING " + failure.javaClass.simpleName)
        } catch (failure: SecurityException) {
            Log.w(TAG, "BACKGROUND_SETTINGS_RESTRICTED " + failure.javaClass.simpleName)
        }
    }
    Toast.makeText(context, UiR.string.phone_background_unavailable, Toast.LENGTH_LONG).show()
}

private const val TAG = "OAI-Remote-Standby"
