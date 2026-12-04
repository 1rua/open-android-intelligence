package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.control.remote.ControlOperation
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.PhoneControlCompletion
import com.openandroidintelligence.control.remote.PhoneControlExecutor
import com.openandroidintelligence.control.remote.PhoneControlResult
import com.openandroidintelligence.control.remote.PhoneExecutionContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/** 手机执行边界只记录本机实际派发及执行结果，回执交付仍由总线复核。 */
internal class DiagnosticPhoneControlExecutor(
    private val delegate: PhoneControlExecutor,
    private val diagnostics: RuntimeDiagnostics,
) : PhoneControlExecutor by delegate {
    override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
        val dispatched = AtomicBoolean(false)
        fun recordDispatch() {
            if (dispatched.compareAndSet(false, true)) {
                diagnostics.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CAPABILITY_DISPATCHED, operation.logCode())
            }
        }
        val observed = context.copy(
            beforeDispatch = { context.beforeDispatch(); recordDispatch() },
            consumeSmsSendEffect = { context.consumeSmsSendEffect(); recordDispatch() },
        )
        return runCatching { delegate.execute(observed, operation).also { recordResult(it.completion) } }.getOrElse { failure ->
            if (failure is Exception) recordFailure(failure)
            throw failure
        }
    }

    private fun recordFailure(failure: Exception) {
        if (failure is CancellationException) {
            diagnostics.record(RuntimeLogLevel.WARN, RuntimeLogEvent.CAPABILITY_RESULT, RuntimeLogCode.CANCELLED)
            return
        }
        val code = (failure as? ControlRequestException)?.code
        val denied = code in authorizationCodes
        val level = if (denied) RuntimeLogLevel.WARN else RuntimeLogLevel.ERROR
        diagnostics.record(level, RuntimeLogEvent.CAPABILITY_RESULT, if (denied) RuntimeLogCode.DENIED else RuntimeLogCode.FAILED)
    }

    private fun recordResult(completion: PhoneControlCompletion) {
        val unknown = completion == PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN
        val code = if (unknown) RuntimeLogCode.SEND_OUTCOME_UNKNOWN else RuntimeLogCode.SUCCESS
        val level = if (unknown) RuntimeLogLevel.WARN else RuntimeLogLevel.INFO
        diagnostics.record(level, RuntimeLogEvent.CAPABILITY_RESULT, code)
    }
}

private val authorizationCodes = setOf(
    "REMOTE_AUTHORIZATION_CHANGED", "CAPABILITY_DENIED", "PERMISSION_DENIED", "CAPABILITY_NOT_AUTHORIZED",
    "LOCAL_USER_REJECTED", "LOCAL_CAPABILITY_DISABLED", "BACKGROUND_PERMISSION_REQUIRED", "LOCAL_EMERGENCY_STOP", "PLUGIN_DISABLED",
    "SYSTEM_PERMISSION_REQUIRED", "FOREGROUND_PERMISSION_REQUIRED", "TEMPORARY_APPROVAL_REQUIRED",
    "LOCAL_AUTHORIZATION_CHANGED", "LOCAL_GRANT_REQUIRED", "FIELD_ACCESS_NOT_GRANTED", "PACKAGE_NOT_ALLOWED",
    "POLICY_REVISION_STALE", "AUTHORIZATION_REVISION_STALE", "REMOTE_BACKGROUND_AUTHORIZATION_CHANGED",
    "NOTIFICATION_ACCESS_REQUIRED", "READ_SMS_REQUIRED", "SEND_SMS_REQUIRED", "READ_CALL_LOG_REQUIRED", "SCREEN_PERMISSION_REQUIRED",
)

private fun ControlOperation.logCode(): RuntimeLogCode = when (this) {
    is ControlOperation.DumpTree -> RuntimeLogCode.SCREEN_READ
    ControlOperation.CaptureSom -> RuntimeLogCode.SCREEN_CAPTURE
    is ControlOperation.Screen -> RuntimeLogCode.SCREEN_CONTROL
    is ControlOperation.PluginInvoke -> RuntimeLogCode.PLUGIN_INVOKE
    is ControlOperation.Delivery -> RuntimeLogCode.PUSH_DELIVERY
    else -> RuntimeLogCode.UNKNOWN
}
