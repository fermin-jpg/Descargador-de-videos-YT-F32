package com.fer32.descargador

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port de la lógica de app.py (FastAPI + yt-dlp) a Android.
 * Las respuestas JSON tienen la misma forma que en la versión de PC, así la interfaz no cambia.
 */
object Downloader {
    private const val TAG = "F32Downloader"
    const val FOLDER_NAME = "Universal F32"

    private lateinit var appContext: Context

    /** Igual que downloads_db en Python. */
    val jobs = ConcurrentHashMap<String, JSONObject>()

    /** Ficheros ya guardados en Descargas (id -> Uri) para poder abrirlos. */
    val savedUris = ConcurrentHashMap<String, Uri>()
    @Volatile var lastSaved: Uri? = null

    // En el móvil no lanzamos todas las descargas a la vez como en el PC: máximo 2 simultáneas.
    private val executor = Executors.newFixedThreadPool(2)
    val activeCount = AtomicInteger(0)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // ─── Detección DRM (idéntica a detect_drm_platform) ───────────────────────
    fun detectDrmPlatform(url: String): String? {
        val u = url.lowercase()
        if ("amazon." in u) {
            return if (listOf("/gp/video/", "/dp/", "/video/", "/prime-video/", "/gp/product/").any { it in u })
                "Amazon Prime Video" else null
        }
        val sites = linkedMapOf(
            "netflix.com" to "Netflix",
            "primevideo.com" to "Amazon Prime Video",
            "disneyplus.com" to "Disney+",
            "hbo.com" to "Max / HBO",
            "hbomax.com" to "Max / HBO",
            "max.com" to "Max",
            "apple.com/apple-tv" to "Apple TV+",
            "starplus.com" to "Star+",
            "hulu.com" to "Hulu",
            "peacocktv.com" to "Peacock",
            "paramountplus.com" to "Paramount+",
        )
        return sites.entries.firstOrNull { it.key in u }?.value
    }

    // ─── /api/info ────────────────────────────────────────────────────────────
    fun fetchInfo(url: String): JSONObject {
        detectDrmPlatform(url)?.let { platform ->
            return JSONObject()
                .put("type", "drm_blocked")
                .put("platform", platform)
                .put("message", "Esta plataforma utiliza protección de cifrado DRM avanzada. No es posible descargar este contenido.")
        }
        Engine.awaitReady()

        val info = dumpJson(url, flat = true)
        val entries = info.optJSONArray("entries")
        if (info.optString("_type") == "playlist" || entries != null) {
            val videos = JSONArray()
            if (entries != null) for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                val id = e.optString("id")
                val vidUrl = e.optString("url").ifBlank { e.optString("webpage_url") }
                    .ifBlank { "https://www.youtube.com/watch?v=$id" }
                var thumb = e.optString("thumbnail")
                if (thumb.isBlank()) {
                    val thumbs = e.optJSONArray("thumbnails")
                    if (thumbs != null && thumbs.length() > 0) thumb = thumbs.optJSONObject(thumbs.length() - 1)?.optString("url") ?: ""
                }
                videos.put(JSONObject()
                    .put("id", id)
                    .put("url", vidUrl)
                    .put("title", e.optString("title").ifBlank { "Sin título" })
                    .put("duration", fmtDuration(e.opt("duration")))
                    .put("thumbnail", thumb)
                    .put("uploader", e.optString("uploader").ifBlank { e.optString("channel") }.ifBlank { info.optString("uploader") }))
            }
            val firstUrl = if (videos.length() > 0) videos.getJSONObject(0).getString("url") else url
            return JSONObject()
                .put("type", "playlist")
                .put("playlist_title", info.optString("title").ifBlank { "Lista de reproducción" })
                .put("playlist_uploader", info.optString("uploader").ifBlank { info.optString("channel") })
                .put("count", videos.length())
                .put("videos", videos)
                .put("qualities", playlistQualities(firstUrl))
        }

        return JSONObject()
            .put("type", "video")
            .put("title", info.optString("title").ifBlank { "Sin título" })
            .put("duration", fmtDuration(info.opt("duration")))
            .put("uploader", info.optString("uploader").ifBlank { "Canal / Plataforma" })
            .put("thumbnail", info.optString("thumbnail"))
            .put("qualities", buildQualities(info.optJSONArray("formats")))
            .put("url", url)
    }

    private fun dumpJson(url: String, flat: Boolean): JSONObject {
        val req = YoutubeDLRequest(url)
            .addOption("--dump-single-json")
            .addOption("--no-warnings")
        if (flat) req.addOption("--flat-playlist")
        val resp = try {
            YoutubeDL.execute(req)
        } catch (e: Exception) {
            throw IllegalArgumentException("No se pudo obtener información: ${cleanError(e.message)}")
        }
        val out = resp.out.trim()
        val jsonStart = out.indexOf('{')
        if (jsonStart < 0) throw IllegalArgumentException("No se pudo obtener información: respuesta vacía")
        return JSONObject(out.substring(jsonStart))
    }

    private fun playlistQualities(firstUrl: String): JSONArray = try {
        buildQualities(dumpJson(firstUrl, flat = false).optJSONArray("formats"))
    } catch (_: Exception) {
        JSONArray()
            .put(quality("1080p", "Full HD (1080p)", 1080))
            .put(quality("720p", "HD (720p)", 720))
            .put(quality("mp3_320k", "Audio MP3 (320kbps)", 0, true))
    }

    private fun buildQualities(formats: JSONArray?): JSONArray {
        val heights = mutableSetOf<Int>()
        if (formats != null) for (i in 0 until formats.length()) {
            val h = formats.optJSONObject(i)?.optInt("height", 0) ?: 0
            if (h > 0) heights.add(h)
        }
        val out = JSONArray()
        if (heights.isEmpty()) {
            out.put(quality("best_video", "Máxima Calidad Disponible", 9999))
        } else {
            listOf(2160 to "4K (2160p)", 1440 to "2K (1440p)", 1080 to "Full HD (1080p)",
                720 to "HD (720p)", 480 to "SD (480p)", 360 to "SD (360p)").forEach { (h, label) ->
                if (heights.any { it >= h }) out.put(quality("${h}p", label, h))
            }
            // Vídeos muy antiguos o pequeños (menos de 360p): ofrecer igualmente el vídeo.
            if (out.length() == 0) out.put(quality("best_video", "Máxima Calidad Disponible (${heights.max()}p)", heights.max()))
        }
        // En Android FFmpeg siempre va incluido, así que siempre hay MP3.
        out.put(quality("mp3_320k", "Audio MP3 (320kbps)", 0, true))
        return out
    }

    private fun quality(id: String, label: String, height: Int, audio: Boolean = false) =
        JSONObject().put("id", id).put("label", label).put("height", height).apply { if (audio) put("is_audio", true) }

    private fun fmtDuration(v: Any?): String {
        val sec = when (v) { is Number -> v.toInt(); is String -> v.toDoubleOrNull()?.toInt() ?: 0; else -> 0 }
        if (sec <= 0) return "?:??"
        val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ─── /api/download ────────────────────────────────────────────────────────
    fun startDownload(url: String, qualityId: String, title: String? = null): String {
        val id = UUID.randomUUID().toString().replace("-", "")
        jobs[id] = JSONObject().put("status", "starting").put("percent", 0.0)
            .put("speed", "0 B/s").put("eta", "En cola...").apply { if (title != null) put("title", title) }
        activeCount.incrementAndGet()
        DownloadService.refresh(appContext)
        executor.execute {
            try {
                runDownload(id, url, qualityId)
            } finally {
                activeCount.decrementAndGet()
                DownloadService.refresh(appContext)
            }
        }
        return id
    }

    private val MEDIA_EXTENSIONS = setOf("mp3", "mp4", "m4a", "webm", "mkv", "opus", "ogg", "mov")

    /** Coletillas típicas de YouTube que sobran en el título de una canción. */
    private const val TITLE_JUNK =
        """(?i)\s*[\(\[][^\)\]]*(lyric|letra|sub\.|subt|official|oficial|video|vídeo|audio|visuali[sz]er|from|hd|4k|traducid|español|english)[^\)\]]*[\)\]]"""

    private val speedRegex = Regex("""at\s+(~?\s*[\d.]+\s*[KMG]?i?B/s)""")

    private fun update(id: String, block: JSONObject.() -> Unit) {
        jobs[id]?.let { synchronized(it) { it.block() } }
    }

    private fun runDownload(id: String, url: String, qualityId: String) {
        val workDir = File(appContext.cacheDir, "dl/$id").apply { mkdirs() }
        try {
            Engine.awaitReady()
            update(id) { put("eta", "Conectando...") }

            val req = YoutubeDLRequest(url)
                .addOption("--no-playlist")
                .addOption("--no-mtime")
                .addOption("--newline")
                .addOption("--retries", 5)
                .addOption("--fragment-retries", 5)
                // fulltitle = título original del vídeo (el "title" puede limpiarse abajo para las etiquetas del MP3)
                .addOption("-o", File(workDir, "%(fulltitle).150B.%(ext)s").absolutePath)

            when {
                qualityId == "mp3_320k" || qualityId == "best_audio_no_ffmpeg" -> req
                    .addOption("-f", "bestaudio/best")
                    .addOption("-x")
                    .addOption("--audio-format", "mp3")
                    .addOption("--audio-quality", "320K")
                    .addOption("--embed-metadata")
                    // Carátula: la miniatura del vídeo, recortada en cuadrado como una portada de álbum.
                    .addOption("--embed-thumbnail")
                    .addOption("--convert-thumbnails", "jpg")
                    .addOption("--ppa", "ThumbnailsConvertor+FFmpeg_o:-c:v mjpeg -qmin 1 -qscale:v 2 -vf crop=\"'if(gt(ih,iw),iw,ih)':'if(gt(iw,ih),ih,iw)'\"")
                    // "Artista - Canción (Lyrics) [Sub. Español]" -> artista y título limpios en las etiquetas.
                    .addOption("--write-info-json")
                    .addCommands(listOf(
                        "--parse-metadata", """title:(?P<artist>.+?)\s+[-–—|]\s+(?P<title>.+)""",
                        "--replace-in-metadata", "title", TITLE_JUNK, "",
                    ))
                qualityId == "best_video" -> req
                    .addOption("-f", "bv*+ba/b")
                    .addOption("-S", "res,vcodec:h264,acodec:aac")
                    .addOption("--merge-output-format", "mp4")
                else -> {
                    val h = qualityId.removeSuffix("p").toIntOrNull() ?: 1080
                    // Prioriza MP4/H.264 + M4A: se reproduce en cualquier móvil sin apps extra.
                    req.addOption("-f", "bv*[height<=$h]+ba/b[height<=$h]/b")
                        .addOption("-S", "res:$h,vcodec:h264,acodec:aac")
                        .addOption("--merge-output-format", "mp4")
                }
            }

            YoutubeDL.execute(req, id) { progress, eta, line ->
                when {
                    line.startsWith("[download]") && progress >= 0 -> {
                        val speed = speedRegex.find(line)?.groupValues?.get(1)?.replace(" ", "") ?: "--"
                        update(id) {
                            put("status", "downloading")
                            put("percent", Math.round(progress * 10) / 10.0)
                            put("speed", speed)
                            put("eta", fmtEta(eta))
                        }
                    }
                    line.startsWith("[ExtractAudio]") -> update(id) { put("status", "processing"); put("percent", 100.0); put("eta", "Convirtiendo a MP3...") }
                    line.startsWith("[Merger]") -> update(id) { put("status", "processing"); put("percent", 100.0); put("eta", "Fusionando video y audio...") }
                    line.startsWith("[Metadata]") || line.startsWith("[FixupM") || line.startsWith("[VideoConvertor]") ->
                        update(id) { put("status", "processing"); put("percent", 100.0); put("eta", "Procesando...") }
                }
            }

            update(id) { put("status", "processing"); put("percent", 100.0); put("speed", "--"); put("eta", "Guardando en el móvil...") }

            val result = workDir.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in MEDIA_EXTENSIONS }
                ?.maxByOrNull { it.length() }
                ?: throw IllegalStateException("yt-dlp terminó pero no se encontró el archivo descargado")

            if (result.extension.equals("mp3", ignoreCase = true)) {
                update(id) { put("eta", "Buscando la letra...") }
                val infoJson = workDir.listFiles()?.firstOrNull { it.name.endsWith(".info.json") }
                try {
                    Lyrics.addLyricsToMp3(result, infoJson)
                } catch (e: Exception) {
                    Log.w(TAG, "lyrics failed", e) // sin letra no es un error: el MP3 se guarda igual
                }
            }

            val (uri, displayPath) = saveToDownloads(result)
            savedUris[id] = uri
            lastSaved = uri
            update(id) {
                put("status", "completed"); put("percent", 100.0); put("eta", "Completado")
                put("filename", result.name); put("filepath", displayPath)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "download $id failed", e)
            val clean = cleanError(e.message ?: e.toString())
            val msg = when {
                "HTTP Error 403" in clean -> "Error 403: acceso denegado por la web. Ve a Ajustes y pulsa \"Actualizar motor\", luego vuelve a intentarlo."
                "This video is unavailable" in clean || "Video unavailable" in clean -> "El vídeo no está disponible, es privado o ha sido eliminado."
                else -> clean
            }
            update(id) { put("status", "failed"); put("error", msg) }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun fmtEta(eta: Long): String = when {
        eta <= 0 -> "--:--"
        eta > 60 -> "${eta / 60}m ${eta % 60}s"
        else -> "${eta}s"
    }

    fun cleanError(msg: String?): String {
        if (msg.isNullOrBlank()) return "Error inesperado"
        val noAnsi = msg.replace(Regex("""\u001B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])"""), "")
        // yt-dlp escribe muchas líneas; nos quedamos con las de ERROR si las hay.
        val errorLines = noAnsi.lines().filter { it.contains("ERROR") }
        return (if (errorLines.isNotEmpty()) errorLines.joinToString("\n") else noAnsi).trim().take(600)
    }

    // ─── Guardar en Descargas/Universal F32 ──────────────────────────────────
    private fun mimeFor(file: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: when (file.extension.lowercase()) { "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; else -> "video/mp4" }

    private fun saveToDownloads(file: File): Pair<Uri, String> {
        val mime = mimeFor(file)
        val relative = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER_NAME"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("No se pudo crear el archivo en Descargas")
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("No se pudo escribir en Descargas")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri to "$relative/${file.name}"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER_NAME)
            dir.mkdirs()
            var dest = File(dir, file.name)
            var n = 1
            while (dest.exists()) dest = File(dir, "${file.nameWithoutExtension} ($n).${file.extension}").also { n++ }
            file.copyTo(dest)
            MediaScannerConnection.scanFile(appContext, arrayOf(dest.absolutePath), arrayOf(mime), null)
            val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", dest)
            return uri to dest.absolutePath
        }
    }

    fun mimeForUri(uri: Uri): String = appContext.contentResolver.getType(uri) ?: "*/*"
}
