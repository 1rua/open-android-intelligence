package com.openandroidintelligence.calls

import android.content.ContentResolver
import android.database.Cursor
import android.provider.CallLog
import com.openandroidintelligence.capability.CallDirection
import com.openandroidintelligence.capability.CallHistoryPolicy
import com.openandroidintelligence.capability.CallNumberPresentation

internal enum class CallLogProviderTarget { CALLS }

/** Read-only adapter for the bounded public call-log provider surface. */
class AndroidCallLogReader private constructor(
    private val queryExecutor: QueryExecutor,
) : CallLogReader {
    constructor(resolver: ContentResolver) : this(
        QueryExecutor { target, projection, selection, selectionArgs, sortOrder, limit ->
            val uri = when (target) {
                CallLogProviderTarget.CALLS -> CallLog.Calls.CONTENT_URI.buildUpon()
                    .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, limit.toString())
                    .build()
            }
            resolver.query(uri, projection, selection, selectionArgs, sortOrder)
        },
    )

    internal constructor(
        queryExecutor: (
            CallLogProviderTarget,
            Array<String>,
            String?,
            Array<String>?,
            String,
            Int,
        ) -> Cursor?,
    ) : this(QueryExecutor(queryExecutor))

    override fun query(request: CallLogQuery): List<CallLogRow> {
        val providerTypes = request.directions.canonicalProviderTypes()
        val clauses = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        request.history.fromEpochMs?.let {
            clauses += "date >= ?"
            arguments += it.toString()
        }
        clauses += "type IN (${providerTypes.joinToString(",") { "?" }})"
        arguments += providerTypes.map(Int::toString)
        request.cursor?.let {
            clauses += "(date > ? OR (date = ? AND _id > ?))"
            arguments += it.startedAtEpochMs.toString()
            arguments += it.startedAtEpochMs.toString()
            arguments += it.providerId.toString()
        }

        val cursor = callOperation({ throw it.asQueryFailure() }) {
            queryExecutor.query(
                CallLogProviderTarget.CALLS,
                PROJECTION,
                clauses.joinToString(" AND "),
                arguments.toTypedArray(),
                SORT_ORDER,
                request.history.maxRecords,
            )
        }
        return cursor?.let { providerCursor ->
            readAndClose(providerCursor, request.history.maxRecords)
        }.orEmpty()
    }

    private fun Exception.asQueryFailure(): RuntimeException = diagnosed(
        this,
        if (this is SecurityException) CallLogPermissionRequiredException() else CallLogQueryException(),
    )

    private fun readAndClose(cursor: Cursor, maxRecords: Int): List<CallLogRow> {
        var readCompleted = false
        try {
            val result = callOperation({ Result.failure(it.asQueryFailure()) }) {
                try {
                    Result.success(readRows(cursor, maxRecords))
                } catch (failure: android.database.CursorIndexOutOfBoundsException) {
                    Result.failure(failure.asQueryFailure())
                } catch (failure: CallLogInvalidRowException) {
                    Result.failure(failure)
                } catch (failure: CallLogPermissionRequiredException) {
                    Result.failure(failure)
                } catch (failure: CallLogQueryException) {
                    Result.failure(failure)
                }
            }
            readCompleted = true
            return result.getOrThrow()
        } finally {
            // 读取与关闭均失败时只交付脱敏后的关闭错误，不能掩盖取消或致命异常。
            callOperation({ failure ->
                if (readCompleted) throw failure.asQueryFailure()
                diagnosed(failure, Unit)
            }) { cursor.close() }
        }
    }

    private fun readRows(cursor: Cursor, maxRecords: Int): List<CallLogRow> {
        val indexes = ColumnIndexes(cursor)
        return buildList {
            while (size < maxRecords && cursor.moveToNext()) {
                add(indexes.read(cursor))
            }
        }
    }

    override fun probe() {
        query(
            CallLogQuery(
                history = CallHistoryPolicy(fromEpochMs = null, maxRecords = 1),
                directions = CallDirection.entries.toSet(),
            ),
        )
    }

    private fun Set<CallDirection>.canonicalProviderTypes(): List<Int> =
        CallDirection.entries.filter(this::contains).map { it.providerType() }

    private class ColumnIndexes(cursor: Cursor) {
        private val providerId = cursor.getColumnIndexOrThrow("_id")
        private val type = cursor.getColumnIndexOrThrow("type")
        private val date = cursor.getColumnIndexOrThrow("date")
        private val duration = cursor.getColumnIndexOrThrow("duration")
        private val number = cursor.getColumnIndexOrThrow("number")
        private val numberPresentation = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER_PRESENTATION)

        fun read(cursor: Cursor): CallLogRow {
            val rawProviderId = cursor.getLong(providerId)
            val rawType = cursor.getInt(type)
            val rawDate = cursor.getLong(date)
            val rawDuration = cursor.getLong(duration)
            val rawNumber = cursor.getString(number)
            val rawNumberPresentation = cursor.getInt(numberPresentation)
            return try {
                CallLogRow(
                    providerId = rawProviderId,
                    direction = rawType.toCallDirection(),
                    startedAtEpochMs = rawDate,
                    durationSeconds = rawDuration,
                    number = rawNumber,
                    numberPresentation = rawNumberPresentation.toNumberPresentation(),
                )
            } catch (failure: CallLogInvalidRowException) {
                throw failure
            } catch (failure: IllegalArgumentException) {
                throw diagnosed(failure, CallLogInvalidRowException())
            } catch (failure: ArithmeticException) {
                throw diagnosed(failure, CallLogInvalidRowException())
            }
        }
    }

    private fun interface QueryExecutor {
        fun query(
            target: CallLogProviderTarget,
            projection: Array<String>,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String,
            limit: Int,
        ): Cursor?
    }

    private companion object {
        val PROJECTION = arrayOf("_id", "type", "date", "duration", "number", CallLog.Calls.NUMBER_PRESENTATION)
        const val SORT_ORDER = "date DESC, _id DESC"
    }
}

private fun CallDirection.providerType(): Int = when (this) {
    CallDirection.INCOMING -> CallLog.Calls.INCOMING_TYPE
    CallDirection.OUTGOING -> CallLog.Calls.OUTGOING_TYPE
    CallDirection.MISSED -> CallLog.Calls.MISSED_TYPE
    CallDirection.REJECTED -> CallLog.Calls.REJECTED_TYPE
}

private fun Int.toCallDirection(): CallDirection = when (this) {
    CallLog.Calls.INCOMING_TYPE -> CallDirection.INCOMING
    CallLog.Calls.OUTGOING_TYPE -> CallDirection.OUTGOING
    CallLog.Calls.MISSED_TYPE -> CallDirection.MISSED
    CallLog.Calls.REJECTED_TYPE -> CallDirection.REJECTED
    else -> throw CallLogInvalidRowException()
}

private fun Int.toNumberPresentation(): CallNumberPresentation = when (this) {
    CallLog.Calls.PRESENTATION_ALLOWED -> CallNumberPresentation.ALLOWED
    CallLog.Calls.PRESENTATION_RESTRICTED -> CallNumberPresentation.RESTRICTED
    CallLog.Calls.PRESENTATION_UNKNOWN -> CallNumberPresentation.UNKNOWN
    CallLog.Calls.PRESENTATION_PAYPHONE -> CallNumberPresentation.PAYPHONE
    CallLog.Calls.PRESENTATION_UNAVAILABLE -> CallNumberPresentation.UNAVAILABLE
    else -> throw CallLogInvalidRowException()
}
