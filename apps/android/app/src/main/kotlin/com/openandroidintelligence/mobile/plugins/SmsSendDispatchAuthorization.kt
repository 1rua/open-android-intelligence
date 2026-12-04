package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.SmsSendDeniedBeforeSystemEffect
import com.openandroidintelligence.kernel.CapabilityDenied

internal val VerifiedCapability.isSmsSend: Boolean get() =
    identity.pluginId == SMS_PLUGIN_ID && key == "$SMS_PLUGIN_ID.send@1.0.0" && primitives == setOf("kernel.sms.send")

/** 将未派发证明绑定到本次短信的落盘后检查。 */
internal class SmsSendDispatchAuthorization(
    val persistFence: () -> Unit,
    private val requireRequestCurrent: () -> Unit,
) {
    private var preDispatchDenial: CapabilityDenied? = null

    fun recheck(systemTarget: () -> Unit, localAuthorization: () -> Unit) {
        try {
            systemTarget()
            requireRequestCurrent()
            localAuthorization()
        } catch (denied: CapabilityDenied) {
            preDispatchDenial = denied
            throw denied
        } catch (denied: ControlRequestException) {
            throw CapabilityDenied(denied.code).apply {
                initCause(denied)
                preDispatchDenial = this
            }
        }
    }

    fun proofFor(denied: CapabilityDenied): SmsSendDeniedBeforeSystemEffect? =
        if (denied === preDispatchDenial) SmsSendDeniedBeforeSystemEffect(denied.primitive).apply { initCause(denied) } else null
}
