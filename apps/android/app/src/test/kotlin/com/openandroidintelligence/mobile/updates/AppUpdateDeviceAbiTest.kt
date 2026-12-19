package com.openandroidintelligence.mobile.updates

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdateDeviceAbiTest {
    @Test
    fun incompatibleDevicesSkipNetworkOnBothChannels() = runBlocking {
        val http = AppUpdateHttp { _, _ -> error("不兼容的设备不应请求发布信息") }
        val incompatible = AppUpdateResult.Unsupported(AppUpdateUnsupportedReason.DEVICE_ABI)
        for (abis in listOf(setOf("x86_64", "x86"), setOf("armeabi-v7a"), emptySet())) {
            val checker = AppUpdateChecker(installedBuild().copy(supportedAbis = abis), http)
            assertEquals(incompatible, checker.check(AppUpdateChannel.STABLE))
            assertEquals(incompatible, checker.check(AppUpdateChannel.PREVIEW))
        }
    }

    @Test
    fun supportedSecondaryAbiAllowsCheckingPublishedReleases() = runBlocking {
        val installed = installedBuild().copy(supportedAbis = setOf("x86_64", "arm64-v8a"))
        var requests = 0
        val http = AppUpdateHttp { _, _ ->
            requests++
            AppUpdateHttpResponse(404, "")
        }
        assertEquals(AppUpdateResult.NotPublished, AppUpdateChecker(installed, http).check(AppUpdateChannel.STABLE))
        assertEquals(1, requests)
    }
}
