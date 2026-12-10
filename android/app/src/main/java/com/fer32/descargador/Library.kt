package com.fer32.descargador

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Archivos que la app ha guardado en Descargas/Universal F32: listarlos, abrirlos, compartirlos y
 * borrarlos. La interfaz solo conoce el id; nunca se aceptan rutas ni Uris que vengan de fuera.
 */
object Library {
    private val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @Suppress("DEPRECATION")
    private fun legacyDir() =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), Downloader.FOLDER_NAME)

    private fun legacyFile(id: String): File? =
        legacyDir().listFiles()?.firstOrNull { it.isFile && it.name == id }

    fun list(context: Context): JSONArray {
        val out = JSONArray()
        if (modern) {
            val cols = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE,
            )
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, cols,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf("${Environment.DIRECTORY_DOWNLOADS}/${Downloader.FOLDER_NAME}/"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    out.put(item(c.getLong(0).toString(), c.getString(1) ?: "", c.getLong(2), (c.getString(3) ?: "").startsWith("audio")))
                }
            }
        } else {
            legacyDir().listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.forEach {
                out.put(item(it.name, it.name, it.length(), it.extension.lowercase() in setOf("mp3", "m4a", "opus", "ogg")))
            }
        }
        return out
    }

    private fun item(id: String, name: String, size: Long, audio: Boolean) = JSONObject()
        .put("id", id)
        .put("title", name.substringBeforeLast('.'))
        .put("ext", name.substringAfterLast('.', "").uppercase())
        .put("size", size)
        .put("audio", audio)

    fun uri(context: Context, id: String): Uri? = if (modern) {
        id.toLongOrNull()?.let { ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it) }
    } else {
        legacyFile(id)?.let { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }
    }

    fun delete(context: Context, id: String): Boolean =
        if (modern) uri(context, id)?.let { context.contentResolver.delete(it, null, null) > 0 } ?: false
        else legacyFile(id)?.delete() ?: false

    /** Miniatura en JPEG: un fotograma del vídeo o la carátula del MP3. */
    fun thumbnail(context: Context, id: String): ByteArray? {
        val uri = uri(context, id) ?: return null
        val bmp: Bitmap? = if (modern) {
            runCatching { context.contentResolver.loadThumbnail(uri, Size(320, 320), null) }.getOrNull()
        } else {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                mmr.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } ?: mmr.getFrameAtTime(1_000_000)
            } catch (_: Exception) { null } finally { runCatching { mmr.release() } }
        }
        return bmp?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray() }
    }
}
