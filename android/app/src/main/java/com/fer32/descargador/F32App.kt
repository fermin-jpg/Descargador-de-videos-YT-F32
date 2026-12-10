package com.fer32.descargador

import android.app.Application
import android.util.Log

class F32App : Application() {

    lateinit var server: LocalServer
        private set

    override fun onCreate() {
        super.onCreate()
        Downloader.init(this)
        Engine.start(this)
        server = LocalServer(this).apply {
            // timeout 0 = sin límite: /api/info puede tardar en vídeos largos o listas grandes
            start(0, false)
        }
        Log.i("F32App", "Servidor interno en ${server.baseUrl}")
    }
}
