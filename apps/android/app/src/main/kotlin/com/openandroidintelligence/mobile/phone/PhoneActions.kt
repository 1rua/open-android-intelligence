package com.openandroidintelligence.mobile.phone

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import com.openandroidintelligence.control.ScreenAuthorizationException
import com.openandroidintelligence.control.ScreenEffectAuthority
import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.ScreenOperationException
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.diagnostics.AuditOutcome
import com.openandroidintelligence.mobile.screen.accessibilityServiceReady
import com.openandroidintelligence.screen.NativePhoneScreenRegistry
import com.openandroidintelligence.screen.ScreenRequest
import com.openandroidintelligence.screen.screenBlocked
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class PhoneFailure(
    val code: String,
    val denied: Boolean = false,
    val notDispatched: Boolean = false,
) : IllegalArgumentException(code)

class PhoneResult(
    val data: JsonValue.JObject,
    val image: ByteArray? = null,
    val outcomeUnknown: Boolean = false,
    val requireContentAccess: () -> Unit = {},
    val failed: Boolean = false,
)

internal fun denied(code: String): Nothing = throw PhoneFailure(code, denied = true)

/** 连接层提供已验证的主体、请求活性及当前账号待命状态。权限、确认、急停始终由手机决定。 */
class PhoneActions(context: Context) {
    private val app = context.applicationContext
    private val application = app as? OpenAndroidIntelligenceApplication
    private val settings = application?.phoneSettings ?: PhoneSettings(app)
    private val records = app.contentResolver
    private val sms = PhoneSms(app)

    suspend fun execute(
        operation: String, args: JsonValue.JObject, owner: String, requireCurrent: () -> Unit,
        beforeEffect: () -> Unit, awaitingConfirmation: (Boolean) -> Unit, controllerId: String? = null,
        standbyAuthorized: () -> Boolean = { false },
    ): PhoneResult {
        val registry = PhoneLocalControlUiRegistry
        val before = registry.screenAccess
        val blockedAtEntry = if (operation.startsWith("ui.")) app.screenBlocked() else null
        return withContext(Dispatchers.IO) {
            val arguments = PhoneArguments(args)
            requireCurrent()
            if (owner.isBlank() || !BuildConfig.ALLOW_PHONE_CONTROL) denied("PHONE_CONTROL_DISABLED")
            if (operation == "phone.status") return@withContext status(arguments)
            val screenAccess = blockedAtEntry?.let { registry.accessForNewRequest(before, it) } ?: before
            val access = Access(operation, owner, requireCurrent, beforeEffect, awaitingConfirmation,
                controllerId, screenAccess, standbyAuthorized)
            dispatch(access, arguments)
        }
    }

    private suspend fun dispatch(access: Access, arguments: PhoneArguments): PhoneResult {
        var outcome = AuditOutcome.FAILED
        try {
            access.check()
            val result = perform(access, arguments)
            result.requireContentAccess()
            if (!result.failed && !result.outcomeUnknown) outcome = AuditOutcome.ALLOWED
            return result
        } catch (failure: PhoneFailure) {
            if (failure.denied) outcome = AuditOutcome.DENIED
            throw failure
        } catch (failure: SecurityException) {
            outcome = AuditOutcome.DENIED
            throw PhoneFailure("SYSTEM_PERMISSION_REVOKED", true).initCause(failure)
        } finally {
            access.audit(outcome)
        }
    }

    private suspend fun perform(access: Access, arguments: PhoneArguments) = when (access.operation) {
        "notifications.query" -> access.rows(notifications(arguments.filter("packageIds"), access.scope.packageIds))
        "sms.query" -> access.rows(records.sms(arguments.filter("senders")))
        "call_log.query" -> access.rows(records.calls(arguments.filter("directions")))
        "sms.send" -> screenErrors { access.send(arguments) }
        else -> screenErrors { access.screen(arguments) }
    }

    private suspend fun screenErrors(block: suspend () -> PhoneResult): PhoneResult = try {
        block()
    } catch (failure: ControlRequestException) {
        val denied = failure.code.startsWith("LOCAL_") || failure.code == "SCREEN_DEVICE_LOCKED"
        throw PhoneFailure(failure.code, denied).initCause(failure)
    } catch (failure: ScreenAuthorizationException) {
        throw PhoneFailure(failure.code, true).initCause(failure)
    } catch (failure: ScreenEffectNotStartedException) {
        throw PhoneFailure(failure.code, notDispatched = true).initCause(failure)
    } catch (failure: ScreenOperationException) {
        throw PhoneFailure(failure.code).initCause(failure)
    }

    private fun status(arguments: PhoneArguments): PhoneResult {
        arguments.only()
        val policies = BuiltInDeviceCapability.entries.associate { group ->
            val policy = settings.policy(group)
            group.routeKey to mapOf("enabled" to policy.enabled, "mode" to policy.mode.name.lowercase())
        }
        val system = mapOf(
            "accessibility" to accessibilityServiceReady(app),
            "notifications" to isNotificationListenerReady(),
            "readSms" to granted(Manifest.permission.READ_SMS),
            "sendSms" to granted(Manifest.permission.SEND_SMS),
            "readPhoneState" to granted(Manifest.permission.READ_PHONE_STATE),
            "readCallLog" to granted(Manifest.permission.READ_CALL_LOG),
        )
        return PhoneResult(Json.of(mapOf("policies" to policies, "permissions" to system,
            "locked" to locked(), "emergencyStopped" to settings.emergencyStopped.value)) as JsonValue.JObject)
    }

    private fun locked() = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requirePermission(permission: String, code: String) {
        if (!granted(permission)) denied(code)
    }

    private inner class Access(
        val operation: String,
        val owner: String,
        val requireCurrent: () -> Unit,
        val beforeEffect: () -> Unit,
        val awaiting: (Boolean) -> Unit,
        val controllerId: String?,
        val screenAccess: PhoneLocalControlUiRegistry.ScreenAccess,
        val standbyAuthorized: () -> Boolean,
    ) {
        val group = when (operation) {
            "sms.send", "sms.query" -> BuiltInDeviceCapability.SMS
            "notifications.query" -> BuiltInDeviceCapability.NOTIFICATION
            "call_log.query" -> BuiltInDeviceCapability.CALL
            else -> if (operation.startsWith("ui.")) BuiltInDeviceCapability.SCREEN
                else throw PhoneFailure("CONTROL_OPERATION_UNSUPPORTED")
        }
        val scope = settings.notificationScope.snapshot()
        val initial = settings.state.value
        val policy = group.normalize(initial.capabilityPolicy(group.policyKey))
        val writing = operation == "sms.send" ||
            group == BuiltInDeviceCapability.SCREEN && operation !in setOf("ui.dump_tree", "ui.capture_som")
        val ask = writing && policy.mode == CapabilityAuthorizationMode.MANUAL
        val requestId = UUID.randomUUID().toString()
        val snapshotOwner = "$owner:${initial.revision}"
        @Volatile private var usedStandby = false

        private fun source(): String =
            controllerId?.takeIf(::safeDisplayValue) ?: denied("LOCAL_CONFIRMATION_SOURCE_REQUIRED")

        fun audit(outcome: AuditOutcome) {
            val store = application?.auditStore ?: return
            val action = if (operation in AUDITED) operation else return
            try {
                store.record("phone", "local", "local", action, outcome, requestId)
            } catch (failure: java.io.IOException) {
                android.util.Log.w("PhoneAudit", "AUDIT_WRITE_FAILED:" + failure.javaClass.simpleName)
            }
        }

        fun check() {
            requireCurrent()
            if (settings.emergencyStopped.value) denied("LOCAL_EMERGENCY_STOP")
            checkDeviceLock()
            if (settings.state.value !== initial) denied("LOCAL_AUTHORIZATION_CHANGED")
            if (!policy.enabled) denied("LOCAL_CAPABILITY_DISABLED")
            if (writing && policy.mode == CapabilityAuthorizationMode.READ_ONLY) denied("LOCAL_READ_ONLY")
            if (group == BuiltInDeviceCapability.SCREEN) screenAccess.failure()?.let(::denied)
            checkSystem()
        }

        /** 锁屏只允许已授权的后台数据读取。即使后来解锁，旧正文仍受原待命授权约束。 */
        private fun checkDeviceLock() {
            val locked = if (group == BuiltInDeviceCapability.SCREEN) app.screenBlocked() else locked()
            if (locked) {
                if (writing || group == BuiltInDeviceCapability.SCREEN) denied("SCREEN_DEVICE_LOCKED")
                usedStandby = true
            }
            if (usedStandby && !standbyAuthorized()) {
                denied(if (locked) "SCREEN_DEVICE_LOCKED" else "LOCAL_AUTHORIZATION_CHANGED")
            }
        }

        private fun checkSystem() {
            when (operation) {
                "sms.send" -> {
                    requirePermission(Manifest.permission.SEND_SMS, "SEND_SMS_REQUIRED")
                    requirePermission(Manifest.permission.READ_PHONE_STATE, "READ_PHONE_STATE_REQUIRED")
                }
                "sms.query" -> requirePermission(Manifest.permission.READ_SMS, "READ_SMS_REQUIRED")
                "call_log.query" -> requirePermission(Manifest.permission.READ_CALL_LOG, "READ_CALL_LOG_REQUIRED")
                "notifications.query" -> checkNotifications()
                else -> if (!accessibilityServiceReady(app)) denied("ACCESSIBILITY_SERVICE_UNAVAILABLE")
            }
        }

        private fun checkNotifications() {
            if (!scope.installed || scope !== settings.notificationScope.snapshot()) denied("LOCAL_AUTHORIZATION_CHANGED")
            if (!hasSystemNotificationListenerAccess(app)) denied("NOTIFICATION_ACCESS_REQUIRED")
            if (!isNotificationListenerReady()) denied("NOTIFICATION_LISTENER_UNAVAILABLE")
        }

        fun rows(page: RecordPage): PhoneResult {
            val body = mapOf("records" to page.records, "truncated" to page.truncated)
            return PhoneResult(Json.of(body) as JsonValue.JObject, requireContentAccess = ::check)
        }

        private suspend fun withConfirmation(parameters: String?, block: suspend () -> PhoneResult): PhoneResult {
            val ui = PhoneLocalControlUiRegistry.current ?: denied("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
            try {
                if (ask) {
                    awaiting(true)
                    val approved = try {
                        ui.confirm(requestId, operation, parameters, ::check)
                    } finally {
                        awaiting(false)
                    }
                    if (!approved) denied("LOCAL_USER_REJECTED")
                } else {
                    ui.executing(requestId, ::check)
                }
                currentCoroutineContext().ensureActive()
                if (PhoneLocalControlUiRegistry.current !== ui) denied("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
                check()
                return block()
            } finally {
                ui.finish(requestId)
            }
        }

        /** 持久标记已写入，但这次复核若拒绝，仍能确定系统尚未接到短信。 */
        private fun beforeSystemCall() {
            try {
                check()
            } catch (failure: PhoneFailure) {
                throw PhoneFailure(failure.code, failure.denied, notDispatched = true).initCause(failure)
            } catch (failure: SecurityException) {
                throw PhoneFailure("SYSTEM_PERMISSION_REVOKED", true, true).initCause(failure)
            }
        }

        suspend fun send(args: PhoneArguments): PhoneResult {
            val message = sms.prepare(args)
            val context = currentCoroutineContext()
            suspend fun submit() = sms.send(message) { submit ->
                context.ensureActive()
                check()
                beforeEffect()
                synchronized(settings) {
                    context.ensureActive()
                    beforeSystemCall()
                    submit()
                }
            }
            return if (ask) withConfirmation(message.confirmation(source())) { submit() } else submit()
        }

        suspend fun screen(args: PhoneArguments): PhoneResult {
            val command = args.screenCommand(operation)
            val screen = NativePhoneScreenRegistry.current ?: denied("ACCESSIBILITY_SERVICE_UNAVAILABLE")
            val details = if (ask && command is com.openandroidintelligence.screen.ScreenCommand.Screen) {
                val foreground = screen.snapshotPackage(snapshotOwner, command.snapshotId)
                screenConfirmation(app, source(), foreground, command.action)
            } else null
            return withConfirmation(details) {
                val context = currentCoroutineContext()
                fun validate() {
                    context.ensureActive()
                    try {
                        check()
                    } catch (failure: PhoneFailure) {
                        throw ScreenAuthorizationException(failure.code).initCause(failure)
                    }
                    if (NativePhoneScreenRegistry.current !== screen) throw ScreenAuthorizationException("ACCESSIBILITY_SERVICE_UNAVAILABLE")
                }
                val request = ScreenRequest(snapshotOwner, requestId, beforeDispatch = {
                    validate()
                    beforeEffect()
                })
                val authority = ScreenEffectAuthority { effect ->
                    synchronized(settings) { validate(); effect() }
                }
                val response = screen.execute(request, command, ::validate, authority) {
                    screenAccess.failure() == null && settings.state.value === initial && !settings.emergencyStopped.value && !app.screenBlocked()
                }
                val result = response.result + response.ui.orEmpty()
                PhoneResult(Json.of(result) as JsonValue.JObject, response.image, requireContentAccess = ::check)
            }
        }
    }

    private companion object {
        val AUDITED = setOf(
            "sms.send", "sms.query", "notifications.query", "call_log.query", "ui.tap", "ui.long_press",
            "ui.swipe", "ui.drag", "ui.scroll", "ui.global_action", "ui.input_text", "ui.launch_app",
            "ui.dump_tree", "ui.capture_som",
        )
    }
}
