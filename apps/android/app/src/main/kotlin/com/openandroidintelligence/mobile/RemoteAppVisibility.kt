package com.openandroidintelligence.mobile

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 只在应用实际可用时恢复聊天和手机控制。屏幕熄灭或仍被锁定时仍按后台处理。 */
internal class RemoteAppVisibility(
    private val context: Context,
    private val lifecycle: Lifecycle,
    private val onChanged: (Boolean) -> Unit,
    private val onStarting: () -> Unit,
) : DefaultLifecycleObserver {
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private var starting = false
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) publish(false) else refresh()
        }
    }

    fun start() {
        ContextCompat.registerReceiver(context, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (!screenReady()) return
        starting = true
        onStarting()
    }

    override fun onResume(owner: LifecycleOwner) = refresh()
    override fun onStop(owner: LifecycleOwner) = publish(false)

    private fun screenReady() = context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun refresh() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) publish(screenReady())
    }

    private fun publish(next: Boolean) {
        if (!starting && mutableVisible.value == next) return
        starting = false
        onChanged(next)
        mutableVisible.value = next
    }
}
