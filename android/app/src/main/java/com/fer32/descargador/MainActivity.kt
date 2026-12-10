package com.fer32.descargador

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.webkit.JavascriptInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pageLoaded = false
    private var safeTop = 0f
    private var safeBottom = 0f
    private var pendingSharedUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF160C28.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AndroidBridge(), "F32Android")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    // Cualquier enlace externo se abre fuera de la app.
                    if (url.host != "127.0.0.1") {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                        return true
                    }
                    return false
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageLoaded = true
                    injectInsets()
                    pendingSharedUrl?.let { injectUrl(it) }
                    pendingSharedUrl = null
                }
            }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF160C28.toInt())
            addView(webView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        setContentView(root)

        // La app ocupa toda la pantalla. La interfaz recibe la altura de las barras de Android para
        // dejar ese hueco ella misma; así el panel inferior llega hasta el borde.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(bars.left, 0, bars.right, keyboard)
            val d = resources.displayMetrics.density
            safeTop = bars.top / d
            safeBottom = if (keyboard > 0) 0f else bars.bottom / d
            if (pageLoaded) injectInsets()
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Primero deja que la interfaz cierre Ajustes si está abierto.
                webView.evaluateJavascript("window.f32Back ? window.f32Back() : false") { handled ->
                    if (handled != "true") finish()
                }
            }
        })

        // Al recrearse la pantalla no se repite el enlace compartido. La página se carga siempre de nuevo:
        // la dirección interna cambia en cada arranque y las descargas se recuperan de la app.
        if (savedInstanceState == null) handleShareIntent(intent)
        webView.loadUrl((application as F32App).server.baseUrl)

        askPermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    /** Recoge el enlace cuando compartes un vídeo desde YouTube, TikTok, el navegador, etc. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = Regex("""https?://\S+""").find(text)?.value ?: return
        if (pageLoaded) injectUrl(url) else pendingSharedUrl = url
    }

    private fun injectInsets() {
        webView.evaluateJavascript(
            "document.documentElement.style.setProperty('--top','${safeTop}px');" +
                "document.documentElement.style.setProperty('--bottom','${safeBottom}px');", null)
    }

    private fun injectUrl(url: String) {
        webView.evaluateJavascript("window.f32SetUrl && window.f32SetUrl(${JSONObject.quote(url)});", null)
    }

    /** Funciones nativas que la interfaz web puede usar. */
    inner class AndroidBridge {
        private val prefs = getSharedPreferences("f32_ui", MODE_PRIVATE)

        // La dirección interna cambia en cada arranque, así que localStorage no serviría para recordar nada.
        @JavascriptInterface
        fun getPref(key: String): String = prefs.getString(key, "") ?: ""

        @JavascriptInterface
        fun setPref(key: String, value: String) = prefs.edit().putString(key, value).apply()

        /** Vibración corta al tocar (respeta el ajuste de vibración del móvil). */
        @JavascriptInterface
        fun tick() {
            runOnUiThread { webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
        }

        @JavascriptInterface
        fun readClipboard(): String {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return ""
            if (clip.itemCount == 0) return ""
            return clip.getItemAt(0).coerceToText(this@MainActivity)?.toString() ?: ""
        }
    }

    private fun askPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }
}
