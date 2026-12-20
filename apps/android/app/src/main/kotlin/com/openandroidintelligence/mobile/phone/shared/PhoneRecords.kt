package com.openandroidintelligence.mobile.phone

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 仅多取一条已通过授权及查询条件的记录，用于判断是否截断。 */
internal class RecordPage(matches: List<Map<String, Any?>>, limit: Int) {
    val records = matches.take(limit)
    val truncated = matches.size > limit
}

internal suspend fun ContentResolver.queryRecords(
    uri: Uri,
    projection: Array<String>,
    filter: RecordFilter,
    read: (Cursor) -> Map<String, Any?>?,
): RecordPage {
    val context = currentCoroutineContext()
    context.ensureActive()
    val since = filter.after?.let { "date >= ?" }
    val args = filter.after?.let { arrayOf(it.toString()) }
    val result = mutableListOf<Map<String, Any?>>()
    val rows = query(uri, projection, since, args, "date DESC, _id DESC")
        ?: throw PhoneFailure("PROVIDER_UNAVAILABLE")
    rows.use { cursor ->
        if (cursor.columnNames.toList() != projection.toList()) throw PhoneFailure("PROVIDER_COLUMNS_INVALID")
        while (result.size <= filter.limit && cursor.moveToNext()) {
            context.ensureActive()
            read(cursor)?.let(result::add)
        }
    }
    return RecordPage(result, filter.limit)
}
