package com.airlook.lite.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LocalMediaItem(
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val dateAddedSec: Long,
    val legacyFilePath: String? = null
)

object MediaSaver {
    private const val PHOTO_SUBDIR = "AirLookLite"
    private const val VIDEO_SUBDIR = "AirLookLite"

    fun savePhoto(context: Context, bitmap: Bitmap): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val fileName = "EAR_$stamp.jpg"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$PHOTO_SUBDIR")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                PHOTO_SUBDIR
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            try {
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.DATA, file.absolutePath)
                }
                context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: Uri.fromFile(file)
            } catch (_: Exception) {
                null
            }
        }
    }

    fun publishVideoFile(context: Context, tempFile: File): Uri? {
        if (!tempFile.exists() || tempFile.length() == 0L) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "EAR_$stamp.mp4"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$VIDEO_SUBDIR")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out)
                    }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                tempFile.delete()
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                VIDEO_SUBDIR
            )
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, fileName)
            try {
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.DATA, dest.absolutePath)
                }
                context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: Uri.fromFile(dest)
            } catch (_: Exception) {
                null
            }
        }
    }

    fun loadLocalMedia(context: Context): List<LocalMediaItem> {
        val items = mutableListOf<LocalMediaItem>()
        val resolver = context.contentResolver

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryMediaStoreQ(
                resolver = resolver,
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                relativePathLike = "%$PHOTO_SUBDIR%",
                isVideo = false,
                out = items
            )
            queryMediaStoreQ(
                resolver = resolver,
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                relativePathLike = "%$VIDEO_SUBDIR%",
                isVideo = true,
                out = items
            )
        } else {
            @Suppress("DEPRECATION")
            val photoDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                PHOTO_SUBDIR
            )
            photoDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg", true) }?.forEach {
                items.add(
                    LocalMediaItem(
                        uri = Uri.fromFile(it),
                        name = it.name,
                        isVideo = false,
                        dateAddedSec = it.lastModified() / 1000L,
                        legacyFilePath = it.absolutePath
                    )
                )
            }
            @Suppress("DEPRECATION")
            val videoDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                VIDEO_SUBDIR
            )
            videoDir.listFiles()?.filter { it.isFile && it.name.endsWith(".mp4", true) }?.forEach {
                items.add(
                    LocalMediaItem(
                        uri = Uri.fromFile(it),
                        name = it.name,
                        isVideo = true,
                        dateAddedSec = it.lastModified() / 1000L,
                        legacyFilePath = it.absolutePath
                    )
                )
            }
        }

        items.sortByDescending { it.dateAddedSec }
        return items
    }

    private fun queryMediaStoreQ(
        resolver: android.content.ContentResolver,
        collection: Uri,
        relativePathLike: String,
        isVideo: Boolean,
        out: MutableList<LocalMediaItem>
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(relativePathLike)
        resolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol)
                val dateSec = cursor.getLong(dateCol)
                val contentUri = ContentUris.withAppendedId(collection, id)
                out.add(LocalMediaItem(uri = contentUri, name = name, isVideo = isVideo, dateAddedSec = dateSec))
            }
        }
    }

    fun deleteMediaItem(context: Context, item: LocalMediaItem): Boolean {
        return try {
            if (item.legacyFilePath != null) {
                File(item.legacyFilePath).delete()
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        } catch (_: Exception) {
            false
        }
    }
}
