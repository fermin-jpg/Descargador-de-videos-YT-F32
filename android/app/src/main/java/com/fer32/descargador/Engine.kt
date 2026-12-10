package com.fer32.descargador

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Motor de descarga: Python + yt-dlp + FFmpeg empaquetados dentro de la app.
 * Equivale a check_requirements() y actualizar_ytdlp_en_segundo_plano() de la versión de PC.
 */
object Engine {
    private const val TAG = "F32Engine"
    private const val PREFS = "f32_engine"
    private const val KEY_LAST_UPDATE = "last_update_check"
    private const val UPDATE_EVERY_MS = 24L * 60 * 60 * 1000

    private val readyLatch = CountDownLatch(1)

    @Volatile var initError: String? = null
        private set

    @Volatile var updating = false
        private set

    fun start(context: Context) {
        val app = context.applicationContext
        Thread({
            try {
                YoutubeDL.init(app)
                FFmpeg.init(app)
                fixFfmpegFor16kPages(app)
            } catch (e: Throwable) {
                Log.e(TAG, "init failed", e)
                initError = e.message ?: e.toString()
            } finally {
                readyLatch.countDown()
            }
            if (initError == null) maybeAutoUpdate(app)
        }, "f32-engine-init").start()
    }

    val isReady: Boolean get() = readyLatch.count == 0L && initError == null

    /** Espera a que el motor esté listo (la primera vez descomprime Python, tarda unos segundos). */
    fun awaitReady() {
        readyLatch.await(3, TimeUnit.MINUTES)
        initError?.let { throw IllegalStateException("No se pudo iniciar el motor de descarga: $it") }
        if (readyLatch.count != 0L) throw IllegalStateException("El motor de descarga está tardando demasiado en iniciarse")
    }

    fun version(context: Context): String =
        YoutubeDL.versionName(context.applicationContext) ?: YoutubeDL.version(context.applicationContext) ?: "incluida en la app"

    /** Actualiza yt-dlp (evita los bloqueos tipo "HTTP Error 403" de YouTube). */
    fun update(context: Context): String {
        awaitReady()
        updating = true
        try {
            val status = YoutubeDL.updateYoutubeDL(context.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
            return if (status == YoutubeDL.UpdateStatus.DONE) "updated" else "up_to_date"
        } finally {
            updating = false
        }
    }

    /**
     * Las libwebp que trae youtubedl-android están alineadas a 4 KB y FFmpeg no arranca en móviles
     * con páginas de memoria de 16 KB ("ffmpeg not found"). En esos móviles se sustituyen por
     * versiones de 16 KB incluidas en assets/webp16k.
     */
    private fun fixFfmpegFor16kPages(context: Context) {
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        if (pageSize <= 4096) return
        val abi = when {
            context.applicationInfo.nativeLibraryDir.endsWith("arm64") -> "arm64-v8a"
            context.applicationInfo.nativeLibraryDir.endsWith("x86_64") -> "x86_64"
            else -> return
        }
        val libDir = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/packages/ffmpeg/usr/lib")
        if (!libDir.isDirectory) return
        val names = context.assets.list("webp16k/$abi") ?: return
        for (name in names) {
            val target = File(libDir, name)
            val bytes = context.assets.open("webp16k/$abi/$name").use { it.readBytes() }
            if (target.exists() && target.length() == bytes.size.toLong()) continue
            target.delete() // puede ser un enlace simbólico
            target.writeBytes(bytes)
            Log.i(TAG, "libwebp 16 KB instalada: $name")
        }
    }

    private fun maybeAutoUpdate(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0)
        if (System.currentTimeMillis() - last < UPDATE_EVERY_MS) return
        try {
            update(context)
            Log.i(TAG, "yt-dlp: ${version(context)}")
        } catch (e: Throwable) {
            Log.w(TAG, "auto update failed", e)
        }
    }
}
