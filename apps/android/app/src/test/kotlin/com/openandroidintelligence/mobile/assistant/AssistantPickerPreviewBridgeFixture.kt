package com.openandroidintelligence.mobile.assistant

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDiskIOException
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.shadows.ShadowContentResolver

internal fun verifyPickerAttachmentThumbnails() = withAssistantScreenImportBridge {
    val files = mapOf("red" to png("picked-red", Color.RED), "blue" to png("picked-blue", Color.BLUE))
    GalleryProvider(files).register()
    val initialSession = state.sessionId

    send("presence") { putBoolean("visible", true) }
    val redId = importPickerImage("red")
    // 一个提供方文件出错后，同批后续的照片仍须进入草稿。
    val blueId = importPickerImage("broken", "unsupported", "invalid-state", "blue")
    assertEquals(listOf("photo.png", "photo.png"), state.attachments.map { it.filename })
    val red = pixel(previews.getValue(redId))
    val blue = pixel(previews.getValue(blueId))
    assertTrue(Color.red(red) > Color.blue(red))
    assertTrue(Color.blue(blue) > Color.red(blue))

    val visibleRevision = state.revision
    send("presence") { putBoolean("visible", false) }
    await { state.revision > visibleRevision && previews.isEmpty() }
    assertEquals(setOf(redId, blueId), state.attachments.map { it.draftId }.toSet())
    send("presence") { putBoolean("visible", true) }
    await { previews.keys.containsAll(setOf(redId, blueId)) }

    send("session.new")
    await { state.sessionReady && state.sessionId != initialSession }
    assertTrue(state.attachments.isEmpty())
    assertTrue(previews.isEmpty())
}

internal fun verifyQuickSendWaitsForTheFullPickerBatch() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
    val files = mapOf("red" to png("quick-red", Color.RED), "blue" to png("quick-blue", Color.BLUE))
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    GalleryProvider(files) { path ->
        if (path == "blue") {
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
        }
    }.register()
    send("presence") { putBoolean("visible", true) }
    send("attachment") {
        putStringArray("uris", files.keys.map { "content://$PICKER_AUTHORITY/$it" }.toTypedArray())
        putInt("count", files.size)
    }
    try {
        await { entered.count == 0L && state.attachments.size == 1 }
        send("send") {
            putString("text", "两张图片一起发送")
            putString("sendRequestId", "quick-send")
        }
        assertNull(state.sendReceipt)
        assertEquals(1, state.attachments.size)
    } finally {
        release.countDown()
    }
    await { state.sendReceipt?.requestId == "quick-send" }
    val clientId = requireNotNull(state.sendReceipt?.clientMessageId)
    val sent = frames.first { frame -> frame.state.timeline.any { it.clientMessageId == clientId } }
    val attachments = sent.state.timeline.single { it.clientMessageId == clientId }.attachments
    assertEquals(2, attachments.size)
    assertTrue(attachments.all { it.draftId in sent.previewIds })
}

private suspend fun AssistantScreenImportBridgeFixture.Bridge.importPickerImage(vararg paths: String): String {
    val known = state.attachments.mapTo(mutableSetOf()) { it.draftId }
    send("attachment") {
        putStringArray("uris", paths.map { "content://$PICKER_AUTHORITY/$it" }.toTypedArray())
        putInt("count", paths.size)
    }
    await { state.attachments.any { it.draftId !in known && it.draftId in previews } }
    return state.attachments.single { it.draftId !in known }.draftId
}

private fun pixel(bytes: ByteArray): Int {
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    return try { bitmap.getPixel(0, 0) } finally { bitmap.recycle() }
}

internal class GalleryProvider(
    private val files: Map<String, File>,
    private val displayName: (String?) -> String = { "photo.png" },
    private val beforeRead: (String?) -> Unit = {},
) : ContentProvider() {
    fun register() {
        attachInfo(ApplicationProvider.getApplicationContext(), ProviderInfo().apply { authority = PICKER_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(PICKER_AUTHORITY, this)
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?): MatrixCursor {
        beforeRead(uri.lastPathSegment)
        if (uri.lastPathSegment == "broken") throw SQLiteDiskIOException("测试相册读取失败")
        if (uri.lastPathSegment == "unsupported") throw UnsupportedOperationException("测试相册未实现查询")
        if (uri.lastPathSegment == "invalid-state") throw IllegalStateException("测试相册已失效")
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(displayName(uri.lastPathSegment))) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(files.getValue(uri.lastPathSegment.orEmpty()), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri = error("相册只读")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

internal const val PICKER_AUTHORITY = "test.assistant.picker"
