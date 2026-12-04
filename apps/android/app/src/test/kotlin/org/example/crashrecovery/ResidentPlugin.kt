package org.example.crashrecovery

import com.openandroidintelligence.kernel.NativePlugin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 由宿主按真实入口类名实例化，允许测试让重载停在卸载回调中。 */
class ResidentPlugin : NativePlugin {
    override val pluginId = ID

    override fun invoke(input: ByteArray): ByteArray = input

    override fun stop() {
        stopEntered.countDown()
        check(releaseStop.await(10, TimeUnit.SECONDS))
    }

    companion object {
        const val ID = "org.example.crashrecovery"
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
    }
}
