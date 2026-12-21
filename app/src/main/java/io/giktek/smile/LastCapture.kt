package io.giktek.smile

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size

/** Finds and opens the newest smile capture. */
object LastCapture {

    /** (uri, mime, thumbnail) of the newest photo in DCIM/smile, or null. */
    fun find(context: Context): Triple<Uri, String, Bitmap?>? {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val (selection, args) = if (Build.VERSION.SDK_INT >= 29)
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" to arrayOf("DCIM/smile%")
        else "${MediaStore.MediaColumns.DATA} LIKE ?" to arrayOf("%/DCIM/smile/%")
        context.contentResolver.query(collection, projection, selection, args,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
            if (!c.moveToFirst()) return null
            val uri = ContentUris.withAppendedId(collection, c.getLong(0))
            val thumb = if (Build.VERSION.SDK_INT >= 29)
                runCatching { context.contentResolver.loadThumbnail(uri, Size(140, 248), null) }.getOrNull()
            else null
            return Triple(uri, "image/jpeg", thumb)
        }
        return null
    }

    /**
     * Opens one capture in the gallery. REVIEW is the camera-to-gallery intent most
     * galleries handle with swipe-through of recent shots; VIEW is the fallback.
     */
    fun open(context: Context, uri: Uri, mime: String) {
        fun intent(action: String) = Intent(action).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent("android.provider.action.REVIEW")) }
            .recoverCatching { context.startActivity(intent(Intent.ACTION_VIEW)) }
    }
}
