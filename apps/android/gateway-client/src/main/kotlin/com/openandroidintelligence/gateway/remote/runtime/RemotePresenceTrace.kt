package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext

/** 每次目录刷新分配进程内流水号，探测结果只保留状态，不保留设备和账号标识。 */
internal class RemotePresenceTrace private constructor(
    val epoch: Long,
    val operation: Long,
    val attempt: Long,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemotePresenceTrace> {
        private val operations = AtomicLong()

        suspend fun check(block: suspend () -> Boolean): Boolean {
            val context = coroutineContext[Key]
            val start = System.nanoTime()
            var result = "FAILED"
            var reason = "DIRECTORY"
            try {
                return block().also { result = if (it) "ONLINE" else "OFFLINE" }
            } catch (error: RemoteRpcException) {
                reason = safeRoleErrorCode(error.code, "OTHER")
                throw error
            } catch (cancelled: CancellationException) {
                result = "CANCELLED"
                throw cancelled
            } finally {
                GatewayLog.connectionEvent("PRESENCE_CHECK", 0, reason, context?.attempt ?: 0, result = result, fields = mapOf(
                    "controlEpoch" to (context?.epoch ?: 0), "operation" to (context?.operation ?: 0),
                    "durationMs" to (System.nanoTime() - start) / 1_000_000))
            }
        }

        suspend fun refresh(
            epoch: Long, attempt: Long, explicit: Boolean, load: suspend () -> List<RemoteHostDevice>?,
        ) {
            val context = RemotePresenceTrace(epoch, operations.incrementAndGet(), attempt)
            val reason = if (explicit) "EXPLICIT" else "HEARTBEAT_OR_HELLO"
            val fields = mapOf("controlEpoch" to epoch, "operation" to context.operation)
            GatewayLog.connectionEvent("PRESENCE_REFRESH", 0, reason, attempt, result = "STARTED", fields = fields)
            val start = System.nanoTime()
            var result = "FAILED"
            var devices: List<RemoteHostDevice>? = null
            try {
                devices = withContext(context) { load() }
                result = if (devices == null) "CANCELLED" else "COMPLETED"
            } catch (cancelled: CancellationException) {
                result = "CANCELLED"
                throw cancelled
            } finally {
                GatewayLog.connectionEvent("PRESENCE_REFRESH", 0, reason, attempt, result = result,
                    fields = fields + mapOf("durationMs" to (System.nanoTime() - start) / 1_000_000,
                        "devices" to devices?.size, "online" to devices?.count { it.online }))
            }
        }
    }
}
