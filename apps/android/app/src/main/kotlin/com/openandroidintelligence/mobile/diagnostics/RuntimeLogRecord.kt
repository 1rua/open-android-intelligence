package com.openandroidintelligence.mobile.diagnostics

import java.time.Instant

internal enum class RuntimeLogLevel { DEBUG, INFO, WARN, ERROR }

internal enum class RuntimeLogProcess { MAIN, ASSISTANT_SESSION, ASSISTANT_KEEPER }

internal enum class RuntimeLogEvent {
    CONNECTION_ATTEMPT,
    CONNECTION_ESTABLISHED,
    CONNECTION_FAILED,
    CONNECTION_REUSED,
    CONNECTION_DISCONNECTED,
    SESSION_ACTIVATED,
    SESSION_SWITCHED,
    CAPABILITY_DISPATCHED,
    CAPABILITY_RESULT,
    ASSISTANT_HANDOFF_RESULT,
    RTC_DIAGNOSTIC,
    UNCAUGHT_EXCEPTION,
}

internal enum class RuntimeLogCode {
    SUCCESS,
    FAILED,
    DENIED,
    CANCELLED,
    TIMEOUT,
    CONFLICT,
    UNKNOWN,
    SEND_OUTCOME_UNKNOWN,
    LAN,
    P2P,
    TURN,
    RELAY,
    SCREEN_READ,
    SCREEN_CAPTURE,
    SCREEN_CONTROL,
    PLUGIN_INVOKE,
    PUSH_DELIVERY,
    AUTH_REQUIRED,
    HOST_UNAVAILABLE,
    RTC_TEXT_DECODE_FAILED,
    RTC_CLOSE_NOTIFICATION_FAILED,
    RTC_CLOSE_CALLBACK_FAILED,
    RTC_PORT_UNREGISTER_FAILED,
    RTC_PORT_CLOSE_FAILED,
    RTC_PORT_DISPOSE_FAILED,
    RTC_CHANNEL_CREATE_FAILED,
    RTC_CHANNEL_LABEL_INVALID,
    SECURE_RTC_CLOSE_FAILED,
}

internal data class RuntimeLogRecord(
    val timestamp: Instant,
    val level: RuntimeLogLevel,
    val event: RuntimeLogEvent,
    val process: RuntimeLogProcess,
    val code: RuntimeLogCode? = null,
    val crash: RuntimeCrashDetails? = null,
)

internal data class RuntimeCrashDetails(val exceptionClass: String, val frames: List<RuntimeStackFrame>)

internal data class RuntimeStackFrame(val className: String, val methodName: String, val lineNumber: Int?)

internal data class RuntimeLogSnapshot(val records: List<RuntimeLogRecord>, val issue: RuntimeLogIssue? = null)

internal enum class RuntimeLogIssue { UNREADABLE, PARTIAL_RECORD, WRITE_FAILED }
