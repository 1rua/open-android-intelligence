package com.openandroidintelligence.mobile.plugins

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** 记录权限从可重试变为不可请求的系统信号，供同一权限的不同入口复用。 */
internal class DeviceCapabilityPermissionRequests(private val context: Context) {
    private val confirmedDenials = context.getSharedPreferences("device_capability_permission_requests", Context.MODE_PRIVATE)

    fun canRequest(permission: String): Boolean {
        if (context.permissionActivity() == null) return false
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) return false
        return !isBlocked(permission)
    }

    fun isBlocked(permission: String): Boolean =
        context.packageManager.isPermissionRevokedByPolicy(permission, context.packageName) ||
            (confirmedDenials.getBoolean(permission, false) && !showsRationale(permission))

    fun showsRationale(permission: String): Boolean =
        context.permissionActivity()?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, permission) } == true

    fun recordResult(permission: String, hadRationale: Boolean, granted: Boolean) {
        if (granted || showsRationale(permission)) {
            clearDenial(permission)
        } else if (hadRationale) {
            // 首次请求按返回也可能收到 DENIED。只有系统从可重试变为不可重试才记录永久拒绝。
            confirmedDenials.edit().putBoolean(permission, true).apply()
        }
    }

    fun clearDenial(permission: String) {
        if (confirmedDenials.contains(permission)) confirmedDenials.edit().remove(permission).apply()
    }
}

internal tailrec fun Context.permissionActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.permissionActivity()
    else -> null
}
