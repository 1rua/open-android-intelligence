package com.openandroidintelligence.mobile.settings.backup

import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.PairingGrantState
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicySnapshot
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome

/** 失败回滚仅处理本次提交，版本冲突时保留权威的当前值。 */
internal class SettingsBackupAuthorizationWrites(
    private val notificationPolicy: NotificationPolicyPort,
    private val grants: PairingGrantStateHolder,
) {
    private var notificationRestore: NotificationPolicyUpdate? = null
    private var capabilityRestore: CapabilityRestore? = null
    private var capabilityWritePending = false

    fun recordNotificationCommit(before: NotificationPolicySnapshot, committed: NotificationPolicySnapshot) {
        notificationRestore = NotificationPolicyUpdate(committed.revision, packageIds = before.packageIds)
    }

    fun commitCapabilities(before: PairingGrantState, changed: Map<String, CapabilityPolicy>): Boolean {
        capabilityWritePending = true
        val committed = grants.compareAndSetCapabilityPolicies(before.revision, changed)
        capabilityWritePending = false
        if (committed == null) return false
        val previous = changed.keys.associateWith(before.capabilityPolicies::get)
        capabilityRestore = CapabilityRestore(committed.revision, previous)
        return true
    }

    fun restoreNotificationCollection(): Boolean {
        val request = notificationRestore ?: return true
        return notificationPolicy.update(request) is NotificationPolicyUpdateOutcome.Accepted
    }

    fun restoreCapabilities(): Boolean {
        // 写盘或审计中断可留下拒绝屏障，报告失败并保留屏障。
        if (capabilityWritePending && grants.state.value?.localError == "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE") return false
        val restore = capabilityRestore ?: return true
        return grants.compareAndSetCapabilityPolicies(restore.committedRevision, restore.previous) != null
    }

    private data class CapabilityRestore(val committedRevision: Long, val previous: Map<String, CapabilityPolicy?>)
}

/** 能力策略合并的结果：可写回的策略，以及在本机没有对应声明的条数。 */
internal data class MergedCapabilityPolicies(
    val policies: Map<String, CapabilityPolicy>,
    val unmatched: Int,
)

/**
 * 把备份里的能力策略合并到本机现值上。
 *
 * 两条不可动摇的规则：
 * 1. 只写回本机**真实存在**的声明（`installed`），文件里多出来的键不创建条目；
 * 2. 本机基线**必须来自授权权威**（`baselineOf`）。没有显式条目的能力在
 *    `PairingGrantStateHolder.capabilityPolicy()` 里是 `CapabilityPolicy()`（`enabled = true`），
 *    能否真正执行由既有的原语授权检查决定。若在这里自己造一个 `enabled = false`，
 *    导入会把「默认开启」的能力悄悄关掉，与「总开关沿用本机值」的承诺正好相反。
 */
internal fun mergeCapabilityPolicies(
    incoming: Map<String, CapabilityPolicyValue>,
    installed: Set<String>,
    current: Map<String, CapabilityPolicy>,
    baselineOf: (String) -> CapabilityPolicy,
): MergedCapabilityPolicies {
    val policies = mutableMapOf<String, CapabilityPolicy>()
    var unmatched = 0
    incoming.forEach { (key, value) ->
        if (key !in installed) { unmatched++; return@forEach }
        policies[key] = value.appliedTo(current[key] ?: baselineOf(key))
    }
    return MergedCapabilityPolicies(policies, unmatched)
}
