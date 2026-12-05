package com.klipper.app.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object Exporter {
    private const val FOLDER = "Клиппер"

    /** Копирует клип в галерею: Movies/Клиппер. */
    fun saveClip(ctx: Context, file: File): Uri? {
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        r.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
        cv.clear(); cv.put(MediaStore.Video.Media.IS_PENDING, 0)
        r.update(uri, cv, null, null)
        return uri
    }

    /** Собирает ZIP со всеми клипами в Download/Клиппер. */
    fun saveZip(ctx: Context, files: List<File>, listing: String): Uri? {
        val name = "klipper_${System.currentTimeMillis() / 1000}.zip"
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
        r.openOutputStream(uri)?.use { raw ->
            ZipOutputStream(raw.buffered()).use { z ->
                z.setLevel(0) // mp4 уже сжат
                for (f in files) {
                    z.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                }
                z.putNextEntry(ZipEntry("clips.txt"))
                z.write(listing.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
        r.update(uri, cv, null, null)
        return uri
    }
}
