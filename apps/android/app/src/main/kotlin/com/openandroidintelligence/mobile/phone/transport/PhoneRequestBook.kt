package com.openandroidintelligence.mobile.phone.transport

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.openandroidintelligence.gateway.schema.Json
import java.io.File

/** 仅保存认证主体与任务编号的摘要和执行状态。正文到期后仍需保留标记，防止旧编号再次触发写入。 */
internal class PhoneRequestBook(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "phone-requests-v1.db").path, null, 1,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE requests (id TEXT PRIMARY KEY, state TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("PHONE_REQUEST_VERSION_UNSUPPORTED")

    override fun onConfigure(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA synchronous=FULL", null).use { it.moveToFirst() }
    }

    fun key(owner: String, id: String) = Json.sha256(Json.of(listOf(owner, id)))

    fun start(key: String): String? = transaction {
        val previous = lookup(key)
        if (previous == null) execSQL("INSERT INTO requests VALUES (?, 'pending')", arrayOf(key))
        previous
    }

    /** 写操作先提交不可重试标记。进程在系统调用与回执之间退出时，只能报告结果未知。 */
    fun beforeEffect(key: String) = transaction {
        check(lookup(key) == "pending") { "PHONE_REQUEST_RETIRED" }
        write(key, "outcome_unknown")
    }

    /** 事务内决定谁先完成，已取消的读取即使返回正文也不能改变回执。 */
    fun complete(key: String, state: String): String = transaction {
        if (lookup(key) == "cancelled") "cancelled" else state.also { write(key, it) }
    }

    fun cancel(key: String): String = transaction {
        when (val current = lookup(key)) {
            null -> {
                execSQL("INSERT INTO requests VALUES (?, 'cancelled')", arrayOf(key))
                "cancelled"
            }
            "pending" -> "cancelled".also { write(key, it) }
            else -> current
        }
    }

    fun status(key: String): String? = readableDatabase.lookup(key)

    private fun SQLiteDatabase.lookup(key: String): String? =
        rawQuery("SELECT state FROM requests WHERE id=?", arrayOf(key)).use { row ->
            if (row.moveToFirst()) row.getString(0) else null
        }

    private fun SQLiteDatabase.write(key: String, state: String) =
        execSQL("UPDATE requests SET state=? WHERE id=?", arrayOf(state, key))

    private fun <T> transaction(block: SQLiteDatabase.() -> T): T = with(writableDatabase) {
        beginTransaction()
        try {
            block().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }
}
