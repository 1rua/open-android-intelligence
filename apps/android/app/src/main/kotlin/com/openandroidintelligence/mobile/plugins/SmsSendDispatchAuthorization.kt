package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.capability.SmsSendSubscriptionBinding
import com.openandroidintelligence.capability.SmsSendResult
import com.openandroidintelligence.capability.SmsSendStatus
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.SmsSendDeniedBeforeSystemEffect
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.PairingGrantStateHolder

internal val VerifiedCapability.isSmsSend: Boolean get() =
    identity.pluginId == SMS_PLUGIN_ID && key == "$SMS_PLUGIN_ID.send@1.0.0" && primitives == setOf("kernel.sms.send")

internal data class BoundSmsInvocation(
    val requestId: String,
    val entry: VerifiedCapability,
    val parameters: JsonValue,
    val binding: SmsSendSubscriptionBinding,
)

/** 将未派发证明绑定到本次短信的落盘后检查。 */
internal class SmsSendDispatchAuthorization(
    val persistFence: () -> Unit,
    private val requireRequestCurrent: () -> Unit,
) {
    private var preDispatchDenial: CapabilityDenied? = null
    private var submittedRevision: Long? = null
    private var completedReceipt: SmsSendResult? = null

    fun submit(grants: PairingGrantStateHolder, revision: Long, systemTarget: () -> Unit,
        localAuthorization: () -> Unit, submitToSystem: () -> Unit) {
        var started = false
        try {
            val snapshot = grants.state.value?.takeIf { it.revision == revision }
                ?: throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
            grants.withCurrentGrantSnapshot(snapshot) {
                systemTarget()
                requireRequestCurrent()
                localAuthorization()
                // 只保护同步提交。发送回执可能随后在另一个线程到达。
                started = true
                submittedRevision = revision
                submitToSystem()
            } ?: throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
        } catch (denied: CapabilityDenied) {
            if (!started) preDispatchDenial = denied
            throw denied
        } catch (denied: ControlRequestException) {
            throw CapabilityDenied(denied.code).apply {
                initCause(denied)
                if (!started) preDispatchDenial = this
            }
        }
    }

    fun proofFor(denied: CapabilityDenied): SmsSendDeniedBeforeSystemEffect? =
        if (denied === preDispatchDenial) SmsSendDeniedBeforeSystemEffect(denied.primitive).apply { initCause(denied) } else null

    fun recordResult(result: SmsSendResult) {
        if (submittedRevision != null && result.status in setOf(SmsSendStatus.SENT, SmsSendStatus.FAILED)) {
            completedReceipt = result
        }
    }

    fun receiptAfterPolicyChange(revision: Long?): SmsSendResult? = completedReceipt?.takeIf { revision != submittedRevision }
}
