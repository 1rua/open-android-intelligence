package com.openandroidintelligence.mobile.assistant

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.shadows.ShadowContentResolver

internal fun verifyPickerAttachmentThumbnails() = withAssistantScreenImportBridge {
    val files = mapOf("red" to png("picked-red", Color.RED), "blue" to png("picked-blue", Color.BLUE))
    GalleryProvider(files).register()
    val initialSession = state.sessionId

    val redId = importPickerImage("red")
    val blueId = importPickerImage("blue")
    assertEquals(listOf("photo.png", "photo.png"), state.attachments.map { it.filename })
    val red = pixel(previews.getValue(redId))
    val blue = pixel(previews.getValue(blueId))
    assertTrue(Color.red(red) > Color.blue(red))
    assertTrue(Color.blue(blue) > Color.red(blue))

    send("session.new")
    await { state.sessionReady && state.sessionId != initialSession }
    assertTrue(state.attachments.isEmpty())
    assertTrue(previews.isEmpty())
}

private suspend fun AssistantScreenImportBridgeFixture.Bridge.importPickerImage(path: String): String {
    val known = state.attachments.mapTo(mutableSetOf()) { it.draftId }
    send("attachment") {
        putStringArray("uris", arrayOf("content://$PICKER_AUTHORITY/$path"))
        putInt("count", 1)
    }
    await { state.attachments.any { it.draftId !in known && it.draftId in previews } }
    return state.attachments.single { it.draftId !in known }.draftId
}

private fun pixel(bytes: ByteArray): Int {
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    return try { bitmap.getPixel(0, 0) } finally { bitmap.recycle() }
}

private class GalleryProvider(private val files: Map<String, File>) : ContentProvider() {
    fun register() {
        attachInfo(ApplicationProvider.getApplicationContext(), ProviderInfo().apply { authority = PICKER_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(PICKER_AUTHORITY, this)
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?) = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("photo.png")) }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(files.getValue(uri.lastPathSegment.orEmpty()), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri = error("相册只读")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

private const val PICKER_AUTHORITY = "test.assistant.picker"
