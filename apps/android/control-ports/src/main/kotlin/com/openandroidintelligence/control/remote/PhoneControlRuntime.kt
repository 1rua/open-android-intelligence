package com.openandroidintelligence.control.remote

import com.openandroidintelligence.control.ScreenEffectConfirmation

enum class ControlRequestState(val wire: String) {
    ACCEPTED("accepted"), AWAITING_CONFIRMATION("awaiting_confirmation"), RUNNING("running"),
    COMPLETED("completed"), FAILED("failed"), DENIED("denied"), CANCELLED("cancelled"), OUTCOME_UNKNOWN("outcome_unknown");
    val terminal: Boolean get() = when (this) {
        ACCEPTED, AWAITING_CONFIRMATION, RUNNING -> false
        COMPLETED, FAILED, DENIED, CANCELLED, OUTCOME_UNKNOWN -> true
    }
}

enum class ControlExecutionStatus(val wire: String) {
    NOT_STARTED("not_started"), SUCCEEDED("succeeded"), FAILED("failed"), UNKNOWN("unknown")
}

/** 可信手机执行器在进入插件运行时之前确认缺少后台许可。 */
class PluginBackgroundPermissionDeniedBeforeStart : IllegalArgumentException("BACKGROUND_PERMISSION_REQUIRED")

/** 可信短信发送路径已消费派发许可，复核后台权限后确认未进入系统发送。 */
class SmsSendBackgroundPermissionDeniedBeforeSystemEffect : IllegalArgumentException("BACKGROUND_PERMISSION_REQUIRED")

/** 该记录只能包含最小执行元数据；正文、树、输入和产物字节没有持久入口。 */
data class ControlRequestMetadata(
    val ownerKey: String,
    val requestId: String,
    val taskSessionId: String,
    val operation: String,
    val parameterDigest: String,
    val state: ControlRequestState,
    val execution: ControlExecutionStatus,
    val executionFence: Boolean = false,
    val cancellationTarget: String? = null,
    val errorCode: String? = null,
    /** 原生端口已确认完整屏幕动作，仅保存执行事实。 */
    val screenEffectConfirmed: Boolean = false,
) {
    val key: String get() = "$ownerKey:$requestId"

    /** 生命周期中断与进程恢复使用相同的持久事实，先落账的终态保持有效。 */
    fun settleInterrupted(code: String): ControlRequestMetadata = when {
        state.terminal -> this
        executionFence && screenEffectConfirmed -> copy(
            state = ControlRequestState.COMPLETED, execution = ControlExecutionStatus.SUCCEEDED, errorCode = null,
        )
        executionFence -> copy(
            state = ControlRequestState.OUTCOME_UNKNOWN, execution = ControlExecutionStatus.UNKNOWN, errorCode = code,
        )
        else -> copy(
            state = ControlRequestState.CANCELLED, execution = ControlExecutionStatus.NOT_STARTED, errorCode = code,
        )
    }
}

/** 实现必须在写入成功后才发布新状态，失败时不能授予副作用执行权。 */
interface ControlMetadataLedger {
    /** 读取已发布的快照，同一映射实例发布后不能再修改。 */
    fun <T> read(query: (Map<String, ControlRequestMetadata>) -> T): T = transaction { query(it.toMap()) }

    fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T
}

/** 由可信手机执行器给出的终态；插件的任意 JSON 字段不能直接决定控制账本。 */
enum class PhoneControlCompletion { SUCCEEDED, SMS_SEND_OUTCOME_UNKNOWN }

data class PhoneControlResult(
    val result: ControlValue.Object,
    val artifacts: List<ControlArtifact> = emptyList(),
    val ui: ControlValue.Object? = null,
    val completion: PhoneControlCompletion = PhoneControlCompletion.SUCCEEDED,
    /** 首次交付或回读正文、流和产物时，使用此时已认证的连接重新复核本机许可。 */
    val requireContentAccess: ((ControlAccessBinding) -> Unit)? = null,
    /** 由可信执行器核实的安全元数据，仅在正文失权且复核通过后交付。 */
    val contentUnavailableResult: ControlValue.Object? = null,
    val requireContentUnavailableAccess: ((ControlAccessBinding) -> Unit)? = null,
)

data class ControlArtifact(val id: String, val mimeType: String, val version: String, val bytes: ByteArray)

data class PhoneExecutionContext(
    val scope: ControlRequestScope,
    val access: ControlAccessBinding,
    val parameterDigest: String,
    /** 真正进入原生端口之前调用；原子复核取消并持久记录栅栏。 */
    val beforeDispatch: () -> Unit,
    /** 只投影手机本机确认事实，不向远端提供可回答的审批句柄。 */
    val awaitingConfirmation: (Boolean) -> Unit,
    /** 短信专用：持久消费本请求唯一发送权；不能复用可重复的普通执行检查。 */
    val consumeSmsSendEffect: () -> Unit = { throw ControlRequestException("SMS_EXECUTION_FENCE_REQUIRED") },
    /** 原生屏幕端口在系统动作完成后持久记录执行事实。 */
    val confirmScreenEffect: () -> Unit = {},
    /** 租约可在系统确认时立即写入，供持久写入前发生的中断读取。 */
    val screenEffectConfirmation: ScreenEffectConfirmation = ScreenEffectConfirmation(),
    /** 挂窗前快速复核原请求与原连接的展示许可。 */
    val requirePresentationCurrent: () -> Unit = {},
)

interface PhoneControlExecutor {
    /** 仅核对当前可信连接；本机急停不使合法主体失去最小回执查询权。 */
    fun requireCurrentAccess(access: ControlAccessBinding)
    suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult
    fun cancel(scope: ControlRequestScope)
    fun capabilities(access: ControlAccessBinding): ControlValue.Object
}
