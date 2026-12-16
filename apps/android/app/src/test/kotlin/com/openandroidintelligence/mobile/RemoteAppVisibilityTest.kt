package com.openandroidintelligence.mobile

import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteAppVisibilityTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }
    private val transitions = mutableListOf<Boolean>()
    private var starts = 0

    @Test
    fun 进程尚未恢复或已经停止时系统解锁不会提前唤醒连接() {
        val visibility = RemoteAppVisibility(app, owner.lifecycle, transitions::add) { starts++ }
        visibility.start()
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        broadcast(Intent.ACTION_USER_PRESENT)
        assertFalse(visibility.visible.value)
        assertEquals(1, starts)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        broadcast(Intent.ACTION_SCREEN_ON)
        broadcast(Intent.ACTION_USER_PRESENT)
        assertEquals(listOf(true, false), transitions)
    }

    @Test
    fun 锁屏后点亮仍锁定时保持休眠且解锁只唤醒一次() {
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        val visibility = RemoteAppVisibility(app, owner.lifecycle, transitions::add) { starts++ }
        visibility.start()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        broadcast(Intent.ACTION_SCREEN_OFF)
        broadcast(Intent.ACTION_SCREEN_OFF)
        lock.setKeyguardLocked(true)
        broadcast(Intent.ACTION_SCREEN_ON)
        assertEquals(listOf(true, false), transitions)
        lock.setKeyguardLocked(false)
        broadcast(Intent.ACTION_USER_PRESENT)
        broadcast(Intent.ACTION_USER_PRESENT)
        assertEquals(listOf(true, false, true), transitions)
    }

    @Test
    fun 进入页面后未获得焦点就退回后台仍会重新放行预缓存() {
        val visibility = RemoteAppVisibility(app, owner.lifecycle, transitions::add) { starts++ }
        visibility.start()
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(1, starts)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertEquals(listOf(false), transitions)
    }

    private fun broadcast(action: String) {
        app.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
