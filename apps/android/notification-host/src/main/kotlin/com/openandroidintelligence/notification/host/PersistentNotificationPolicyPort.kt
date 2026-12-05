package com.openandroidintelligence.notification.host

import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.PolicyRevisionRace
import com.openandroidintelligence.core.model.sortNotificationPackageIds
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicySnapshot
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.policy.NotificationAuthoritySnapshot
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import com.openandroidintelligence.policy.PolicyStateCorrupted
import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * `NotificationPolicyPort` 的权威实现：快照与更新全部落在同一个
 * [PersistentNotificationPolicyAuthority] 上——
 * snapshot().granted 就是 NotificationAgentQueryGateway 读的那个授权位，
 * 设置页写入的每一笔都进同一个持久化权威，授权不再有两套账本。
 *
 * 每次接受更新都会推进权威的 authorizationRevision。
 */
class PersistentNotificationPolicyPort(
    private val authority: PersistentNotificationPolicyAuthority,
) : NotificationPolicyPort {

    override fun snapshot(): NotificationPolicySnapshot = authority.snapshot().toPortSnapshot()

    override fun observe(): Flow<NotificationPolicySnapshot> = callbackFlow {
        val emissionLock = Any()
        // 先注册再读。多个写入的回调可能交错，发送时统一读取权威的当前值。
        fun emitCurrent() { synchronized(emissionLock) { trySend(snapshot()) } }
        val registration = authority.addListener { emitCurrent() }
        emitCurrent()
        awaitClose { registration.close() }
    }

    override fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome {
        val current = authority.snapshot()
        if (request.expectedRevision != current.authorizationRevision) {
            return NotificationPolicyUpdateOutcome.Rejected(REVISION_STALE)
        }
        return try {
            val committed = authority.localController().compareAndApply(
                request.expectedRevision,
                nextPolicy(current.policy, request),
                granted = request.granted ?: current.granted,
            )
            NotificationPolicyUpdateOutcome.Accepted(committed.toPortSnapshot())
        } catch (failure: IllegalArgumentException) {
            reject(failure)
        } catch (race: PolicyRevisionRace) {
            reject(race)
        } catch (corrupted: PolicyStateCorrupted) {
            reject(corrupted)
        } catch (failure: IOException) {
            reject(failure)
        } catch (failure: SecurityException) {
            reject(failure)
        }
    }

    private fun reject(failure: Exception): NotificationPolicyUpdateOutcome.Rejected {
        val reason = when (failure) {
            is PolicyRevisionRace -> REVISION_STALE
            is PolicyStateCorrupted -> LOCAL_POLICY_CORRUPTED
            is IllegalArgumentException -> INVALID_PACKAGE_IDS
            is IOException, is SecurityException -> "LOCAL_POLICY_SAVE_FAILED"
            else -> throw failure
        }
        // 日志仅记录固定状态码，避免输出包名、存储路径和异常消息。
        logger.warning(reason)
        return NotificationPolicyUpdateOutcome.Rejected(reason)
    }

    /**
     * 读取授权范围内包含正文。策略内容发生变化时推进采集器的 policyRevision。
     */
    private fun nextPolicy(
        current: NotificationCollectionPolicyV1,
        request: NotificationPolicyUpdate,
    ): NotificationCollectionPolicyV1 {
        val packageIds = request.packageIds?.let(::sortedPackageIds) ?: current.packageIds
        return if (packageIds != current.packageIds) {
            current.copy(
                packageIds = packageIds,
                policyRevision = current.policyRevision + 1uL,
            )
        } else {
            current
        }
    }

    /** 包名白名单按 Unicode 码点重排；空白/重复包名在这里被拒绝为 INVALID_PACKAGE_IDS。 */
    private fun sortedPackageIds(values: List<String>): List<String> = sortNotificationPackageIds(values)

    private fun NotificationAuthoritySnapshot.toPortSnapshot(): NotificationPolicySnapshot =
        NotificationPolicySnapshot(
            installed = true,
            granted = granted,
            packageIds = policy.packageIds.toList(),
            fieldAccess = policy.fieldAccess,
            revision = authorizationRevision,
        )

    private companion object {
        val logger: Logger = Logger.getLogger(PersistentNotificationPolicyPort::class.java.name)
        const val REVISION_STALE = "REVISION_STALE"
        const val INVALID_PACKAGE_IDS = "INVALID_PACKAGE_IDS"
        const val LOCAL_POLICY_CORRUPTED = "LOCAL_POLICY_CORRUPTED"
    }
}
