package io.giktek.smile

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Writes finished photos where the user can actually find them.
 *
 * Until now captures went to `getExternalFilesDir()` — app-private storage. They were
 * invisible to the gallery, unshareable, and **deleted on uninstall**. That is
 * invisible during development, because everything was pulled over adb.
 *
 * Two paths, because minSdk is 24:
 *  - API 29+ (scoped storage): insert into MediaStore with `RELATIVE_PATH`, write
 *    through the resolver, and clear `IS_PENDING` so the image only becomes visible
 *    once it is complete. No storage permission needed at all.
 *  - API 24–28: write the file directly into public DCIM and register it with
 *    MediaStore so it is indexed. This needs WRITE_EXTERNAL_STORAGE, declared with
 *    `maxSdkVersion="28"` so newer devices are never asked for it.
 */
object PhotoStore {

    private const val TAG = "smile-store"
    private const val ALBUM = "smile"

    /** True where a runtime storage permission is still required to save. */
    val needsLegacyPermission: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    data class Saved(val uri: Uri?, val displayName: String)

    fun save(context: Context, bitmap: Bitmap, quality: Int = 95): Saved? {
        val name = "smile_${System.currentTimeMillis()}.jpg"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveScoped(context, bitmap, name, quality)
        } else {
            saveLegacy(context, bitmap, name, quality)
        }
    }

    private fun saveScoped(context: Context, bmp: Bitmap, name: String, quality: Int): Saved? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$ALBUM")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.WIDTH, bmp.width)
            put(MediaStore.Images.Media.HEIGHT, bmp.height)
            // Hide the entry until the bytes are actually written, so the gallery
            // never shows a half-decoded thumbnail.
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: run { Log.e(TAG, "MediaStore insert failed"); return null }

        val ok = runCatching {
            resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                ?: false
        }.getOrElse { Log.e(TAG, "write failed", it); false }

        if (!ok) { runCatching { resolver.delete(uri, null, null) }; return null }

        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        runCatching { resolver.update(uri, values, null, null) }
        Log.i(TAG, "saved $name -> $uri")
        return Saved(uri, name)
    }

    /**
     * Saves JPEG bytes exactly as given - no decode, no re-encode - so the camera's
     * own EXIF (ISO, exposure time, white balance) survives. Used for the untouched
     * frames behind a photo, which are what the look is tuned against.
     */
    fun saveJpegBytes(context: Context, bytes: ByteArray, name: String, album: String = "smile-originals"): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$album")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), album)
                if (!dir.exists() && !dir.mkdirs()) return false
                val f = File(dir, name)
                FileOutputStream(f).use { it.write(bytes) }
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    @Suppress("DEPRECATION")
                    put(MediaStore.Images.Media.DATA, f.absolutePath)
                }
                context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                true
            }
        }.getOrElse { Log.e(TAG, "original save failed", it); false }
    }

    @Suppress("DEPRECATION") // the public-directory path is correct below API 29
    private fun saveLegacy(context: Context, bmp: Bitmap, name: String, quality: Int): Saved? {
        val dir = File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DCIM), ALBUM)
        if (!dir.exists() && !dir.mkdirs()) { Log.e(TAG, "cannot create $dir"); return null }
        val file = File(dir, name)
        val ok = runCatching {
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        }.getOrElse { Log.e(TAG, "legacy write failed", it); false }
        if (!ok) return null

        // Register with MediaStore, otherwise the file exists but nothing indexes it
        // and it stays invisible to the gallery.
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = runCatching {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull()
        Log.i(TAG, "saved $name -> ${file.absolutePath} ($uri)")
        return Saved(uri, name)
    }
}
