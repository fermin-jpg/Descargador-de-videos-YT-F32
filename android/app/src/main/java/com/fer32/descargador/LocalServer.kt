package com.fer32.descargador

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Servidor HTTP interno (solo escucha en 127.0.0.1) que implementa las mismas rutas /api/... que
 * el FastAPI de la versión de PC, para que la interfaz web funcione casi sin cambios.
 * Todas las rutas van detrás de un token aleatorio, así ninguna otra app del móvil puede usarlo.
 */
class LocalServer(private val context: Context) : NanoHTTPD("127.0.0.1", 0) {

    val token: String = UUID.randomUUID().toString().replace("-", "")
    val baseUrl: String get() = "http://127.0.0.1:$listeningPort/$token/"

    override fun serve(session: IHTTPSession): Response {
        // Leer SIEMPRE el cuerpo completo antes de nada: si se queda a medias en la conexión
        // (keep-alive), la siguiente petición llega corrupta y NanoHTTPD responde "BAD REQUEST".
        val body = readBody(session)
        val prefix = "/$token/"
        val uri = session.uri
        if (!uri.startsWith(prefix) && uri != "/$token") return text(Response.Status.FORBIDDEN, "Forbidden")
        val path = uri.removePrefix("/$token").removePrefix("/")

        return try {
            when {
                path.isEmpty() || path == "index.html" -> asset("web/index.html")
                path.startsWith("static/") -> asset("web/$path")
                path.startsWith("api/") -> api(path.removePrefix("api/"), session, body)
                else -> text(Response.Status.NOT_FOUND, "Not found")
            }
        } catch (e: Throwable) {
            Log.e("F32Server", "error in $path", e)
            json(Response.Status.BAD_REQUEST, JSONObject().put("detail", Downloader.cleanError(e.message)))
        }
    }

    private fun api(route: String, session: IHTTPSession, body: JSONObject): Response {
        val post = session.method == Method.POST
        return when {
            route == "info" && post -> {
                val url = body.optString("url")
                if (url.isBlank()) json(Response.Status.BAD_REQUEST, JSONObject().put("detail", "URL requerida"))
                else json(Response.Status.OK, Downloader.fetchInfo(url))
            }
            route == "download" && post -> {
                val id = Downloader.startDownload(body.getString("url"), body.getString("quality_id"),
                    body.optString("title"), body.optString("thumbnail"))
                json(Response.Status.OK, JSONObject().put("download_id", id))
            }
            route == "download/batch" && post -> {
                val items = body.optJSONArray("items") ?: JSONArray()
                val results = JSONArray()
                for (i in 0 until items.length()) {
                    val it = items.getJSONObject(i)
                    val title = it.optString("title")
                    val id = Downloader.startDownload(it.getString("url"), it.getString("quality_id"), title, it.optString("thumbnail"))
                    results.put(JSONObject().put("title", title).put("download_id", id))
                }
                json(Response.Status.OK, JSONObject().put("downloads", results))
            }
            route == "jobs" -> json(Response.Status.OK, JSONObject().put("jobs", Downloader.listJobs()))
            route == "jobs/cancel" && post -> {
                Downloader.cancelOrDismiss(body.optString("id"))
                json(Response.Status.OK, JSONObject().put("success", true))
            }
            route == "library" -> json(Response.Status.OK, JSONObject().put("files", Library.list(context)))
            route.startsWith("thumb/") -> {
                val bytes = Library.thumbnail(context, route.removePrefix("thumb/"))
                    ?: return text(Response.Status.NOT_FOUND, "Not found")
                newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong())
                    .apply { addHeader("Cache-Control", "private, max-age=86400") }
            }
            route == "file/delete" && post -> {
                val ok = Library.delete(context, body.optString("id"))
                json(Response.Status.OK, JSONObject().put("success", ok).put("error", "No se pudo eliminar el archivo"))
            }
            route == "file/share" && post -> {
                val uri = Library.uri(context, body.optString("id")) ?: return fileMissing()
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = Downloader.mimeForUri(uri)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = android.content.ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startSafely(Intent.createChooser(send, "Compartir").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            route == "file/open" && post -> {
                val uri = Library.uri(context, body.optString("id")) ?: return fileMissing()
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, Downloader.mimeForUri(uri))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startSafely(intent)
            }
            route == "open-folder" && post -> {
                // Intenta abrir directamente Descargas/Universal F32 en el gestor de archivos;
                // si el móvil no lo permite, abre la app de Descargas.
                val folderUri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:Download/${Downloader.FOLDER_NAME}")
                val folder = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    context.startActivity(folder)
                    json(Response.Status.OK, JSONObject().put("success", true))
                } catch (_: Exception) {
                    startSafely(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            route == "engine" -> {
                json(Response.Status.OK, JSONObject()
                    .put("ready", Engine.isReady)
                    .put("error", Engine.initError ?: JSONObject.NULL)
                    .put("updating", Engine.updating)
                    .put("version", if (Engine.isReady) Engine.version(context) else "iniciando..."))
            }
            route == "engine/update" && post -> {
                val result = Engine.update(context)
                json(Response.Status.OK, JSONObject().put("result", result).put("version", Engine.version(context)))
            }
            else -> json(Response.Status.NOT_FOUND, JSONObject().put("detail", "Ruta no encontrada"))
        }
    }

    private fun fileMissing() = json(Response.Status.OK,
        JSONObject().put("success", false).put("error", "Ese archivo ya no está en el móvil"))

    private fun startSafely(intent: Intent): Response = try {
        context.startActivity(intent)
        json(Response.Status.OK, JSONObject().put("success", true))
    } catch (e: Exception) {
        json(Response.Status.OK, JSONObject().put("success", false).put("error", e.message ?: "No hay ninguna app para abrirlo"))
    }

    /** Lee el cuerpo como UTF-8 (NanoHTTPD por defecto lo trata como ASCII y estropearía las tildes). */
    private fun readBody(session: IHTTPSession): JSONObject {
        val len = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return JSONObject()
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = session.inputStream.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        val text = String(buf, 0, read, Charsets.UTF_8)
        return try { if (text.isBlank()) JSONObject() else JSONObject(text) } catch (_: Exception) { JSONObject() }
    }

    private fun asset(path: String): Response {
        val mime = when (path.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
        val bytes = try { context.assets.open(path).use { it.readBytes() } }
        catch (_: Exception) { return text(Response.Status.NOT_FOUND, "Not found") }
        return newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun json(status: Response.Status, obj: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())

    private fun text(status: Response.Status, msg: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", msg)
}
