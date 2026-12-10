package com.fer32.descargador

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import kotlin.math.abs

/**
 * Busca la letra de la canción en LRCLIB (base de datos de letras gratuita y abierta, sin cuenta)
 * y la incrusta en el MP3 como etiqueta ID3 "USLT", que es la que leen los reproductores de música.
 */
object Lyrics {
    private const val TAG = "F32Lyrics"
    private const val API = "https://lrclib.net/api"

    fun addLyricsToMp3(mp3: File, infoJson: File?) {
        val info = infoJson?.takeIf { it.exists() }?.let { JSONObject(it.readText()) } ?: return
        val track = info.optString("track").ifBlank { info.optString("title") }.trim()
        val artist = info.optString("artist")
            .ifBlank { info.optString("creator") }
            .ifBlank { info.optString("uploader").removeSuffix(" - Topic") }
            .split(",").first().trim()
        val duration = info.optDouble("duration", 0.0)
        if (track.isBlank()) return

        val lyrics = find(artist, track, duration)
        if (lyrics.isNullOrBlank()) {
            Log.i(TAG, "sin letra para: $artist - $track")
            return
        }
        writeUslt(mp3, lyrics.trim())
        Log.i(TAG, "letra añadida: $artist - $track")
    }

    private fun find(artist: String, track: String, duration: Double): String? {
        // 1) Coincidencia exacta (artista + canción + duración)
        if (artist.isNotBlank() && duration > 0) {
            val exact = getJson("$API/get?artist_name=${enc(artist)}&track_name=${enc(track)}&duration=${duration.toInt()}")
            if (exact is JSONObject) pick(exact, track, duration)?.let { return it }
        }
        // 2) Búsqueda por artista + canción, 3) búsqueda libre
        val searches = buildList {
            if (artist.isNotBlank()) add("$API/search?track_name=${enc(track)}&artist_name=${enc(artist)}")
            add("$API/search?q=${enc("$artist $track".trim())}")
        }
        for (url in searches) {
            val results = getJson(url) as? JSONArray ?: continue
            for (i in 0 until results.length()) {
                pick(results.optJSONObject(i) ?: continue, track, duration)?.let { return it }
            }
        }
        return null
    }

    /** Acepta el resultado solo si el título se parece y la duración cuadra (para no poner una letra equivocada). */
    private fun pick(r: JSONObject, track: String, duration: Double): String? {
        if (r.optBoolean("instrumental")) return null
        val plain = r.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" } ?: return null
        val a = norm(r.optString("trackName")); val b = norm(track)
        if (a.isEmpty() || !(a.contains(b) || b.contains(a))) return null
        val d = r.optDouble("duration", 0.0)
        if (duration > 0 && d > 0 && abs(d - duration) > 15) return null
        return plain
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("""\p{M}"""), "")
        .replace(Regex("""[\(\[].*?[\)\]]"""), "")
        .replace(Regex("""[^a-z0-9]+"""), "")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun getJson(url: String): Any? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "UniversalF32-Android/1.0 (personal app)")
        try {
            if (c.responseCode != 200) null
            else c.inputStream.bufferedReader().readText().trim().let {
                if (it.startsWith("[")) JSONArray(it) else JSONObject(it)
            }
        } finally { c.disconnect() }
    } catch (e: Exception) {
        Log.w(TAG, "lrclib: ${e.message}")
        null
    }

    // ─── Escritura de la etiqueta ID3 USLT ───────────────────────────────────
    private fun writeUslt(file: File, lyrics: String) {
        val data = file.readBytes()
        val hasTag = data.size >= 10 && data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()
        if (!hasTag) {
            // MP3 sin etiqueta: se crea una ID3v2.4 solo con la letra.
            val frame = usltFrame(4, lyrics)
            val header = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0) + syncsafe(frame.size)
            file.writeBytes(header + frame + data)
            return
        }
        val version = data[3].toInt()
        val flags = data[5].toInt() and 0xFF
        if (version !in 3..4 || flags and 0x80 != 0) return // versión rara o "unsynchronisation": no tocar
        val tagSize = readSyncsafe(data, 6)
        val tagEnd = 10 + tagSize
        if (tagEnd > data.size) return

        // Recorre los frames existentes para insertar el nuevo justo después del último (antes del relleno).
        var pos = 10
        if (flags and 0x40 != 0) { // cabecera extendida
            pos += if (version == 4) readSyncsafe(data, 10) else readInt(data, 10) + 4
        }
        while (pos + 10 <= tagEnd && data[pos] != 0.toByte()) {
            val size = if (version == 4) readSyncsafe(data, pos + 4) else readInt(data, pos + 4)
            if (size <= 0 || pos + 10 + size > tagEnd) break
            pos += 10 + size
        }

        val frame = usltFrame(version, lyrics)
        val out = ByteArrayOutputStream(data.size + frame.size)
        out.write(data, 0, 6)
        out.write(syncsafe(tagSize + frame.size))
        out.write(data, 10, pos - 10)
        out.write(frame)
        out.write(data, pos, data.size - pos)
        file.writeBytes(out.toByteArray())
    }

    private fun usltFrame(version: Int, lyrics: String): ByteArray {
        val body = ByteArrayOutputStream()
        if (version == 4) {
            body.write(3) // UTF-8
            body.write("XXX".toByteArray())
            body.write(0) // descripción vacía
            body.write(lyrics.toByteArray(Charsets.UTF_8))
        } else {
            body.write(1) // UTF-16 con BOM (v2.3 no admite UTF-8)
            body.write("XXX".toByteArray())
            body.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0)) // descripción vacía
            body.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
            body.write(lyrics.toByteArray(Charsets.UTF_16LE))
        }
        val b = body.toByteArray()
        val size = if (version == 4) syncsafe(b.size) else intBytes(b.size)
        return "USLT".toByteArray() + size + byteArrayOf(0, 0) + b
    }

    private fun syncsafe(n: Int) = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte())

    private fun intBytes(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    private fun readSyncsafe(d: ByteArray, o: Int) =
        ((d[o].toInt() and 0x7F) shl 21) or ((d[o + 1].toInt() and 0x7F) shl 14) or
            ((d[o + 2].toInt() and 0x7F) shl 7) or (d[o + 3].toInt() and 0x7F)

    private fun readInt(d: ByteArray, o: Int) =
        ((d[o].toInt() and 0xFF) shl 24) or ((d[o + 1].toInt() and 0xFF) shl 16) or
            ((d[o + 2].toInt() and 0xFF) shl 8) or (d[o + 3].toInt() and 0xFF)
}
