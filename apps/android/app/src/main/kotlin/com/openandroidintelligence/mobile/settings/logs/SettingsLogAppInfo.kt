package com.openandroidintelligence.mobile.settings.logs

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.openandroidintelligence.mobile.updates.InstalledAppBuild
import com.openandroidintelligence.mobile.updates.installedAppBuild

private const val UNKNOWN = "UNKNOWN"
// 版本名沿用构建配置允许的字符，导出文件头额外限制为 64 个字符。
private val versionPattern = Regex("[0-9A-Za-z.+-]{1,64}")
private val commitPattern = Regex("[A-Fa-f0-9]{7,64}")
private val deviceLabelPattern = Regex("[\\p{L}\\p{M}\\p{Nd} ._+()\\-]{1,64}")
private val controlCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
private val buildChannels = setOf("development", "preview", "stable")
private val appDistributions = setOf("full", "play")

// 仅投影公开的安装版本和设备型号信息，统一去除可能改变行结构或显示方向的字符。
internal class SettingsLogAppInfo private constructor(val fields: List<Pair<String, String>>) {
    companion object {
        // 安装元数据缺失时使用固定占位符，不保留系统异常。
        fun read(context: Context): SettingsLogAppInfo {
            val installed = runCatching { installedAppBuild(context) }
                .getOrElse { if (it is PackageManager.NameNotFoundException) null else throw it }
            return from(installed, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT)
        }

        fun from(
            installed: InstalledAppBuild?,
            manufacturer: String?,
            model: String?,
            release: String?,
            api: Int,
        ): SettingsLogAppInfo = SettingsLogAppInfo(
            listOf(
                "app_version" to (installed?.versionName?.takeIf(versionPattern::matches) ?: UNKNOWN),
                "app_version_code" to (installed?.versionCode?.toString() ?: UNKNOWN),
                "build_channel" to approved(installed?.channel, buildChannels),
                "distribution" to approved(installed?.distribution, appDistributions),
                "git_commit" to approved(installed?.commit, commitPattern),
                "device_manufacturer" to approved(manufacturer, deviceLabelPattern),
                "device_model" to approved(model, deviceLabelPattern),
                "android_version" to approved(release, deviceLabelPattern),
                "android_api" to api.toString(),
            ),
        )
    }
}

private fun approved(value: String?, pattern: Regex): String = singleLine(value).takeIf(pattern::matches) ?: UNKNOWN

private fun approved(value: String?, vocabulary: Set<String>): String = singleLine(value).takeIf(vocabulary::contains) ?: UNKNOWN

private fun singleLine(value: String?): String {
    if (value == null || value.length > 256) return ""
    return controlCharacters.replace(value, " ").trim()
}
