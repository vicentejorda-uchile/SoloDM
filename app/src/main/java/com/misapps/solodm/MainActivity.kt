package com.misapps.solodm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

class MainActivity : Activity() {

    private lateinit var web: WebView
    private var lastRedirect = 0L
    private var redirectCount = 0

    companion object {
        const val INBOX = "https://www.instagram.com/direct/inbox/"

        // Rutas de instagram.com permitidas. Todo lo demas (home, /explore, /reels/...)
        // te devuelve a la bandeja de mensajes.
        // "/reel/" (singular) = un Reel puntual abierto desde un chat; "/reels/" queda bloqueado.
        val ALLOWED = listOf(
            "/direct", "/accounts", "/challenge", "/reel/", "/p/",
            "/web", "/api", "/ajax", "/graphql", "/static", "/auth_platform", "/privacy", "/consent"
        )

        // Oculta los accesos a Inicio / Explorar / Reels. La proteccion real es el bloqueo
        // de rutas de arriba; esto es solo para que no se vean los botones.
        const val HIDE_JS = """
            (function(){
              if (document.getElementById('solodm-style')) return;
              var s = document.createElement('style');
              s.id = 'solodm-style';
              s.textContent = 'a[href="/"], a[href^="/explore"], a[href^="/reels"] { display: none !important; }';
              document.documentElement.appendChild(s);
            })();
        """

        const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }

    private fun loggedIn(): Boolean =
    CookieManager.getInstance().getCookie("https://www.instagram.com")?.contains("sessionid=") == true

    private fun isAllowed(path: String) = !loggedIn() || ALLOWED.any { path.startsWith(it) }

    private fun isInstagram(host: String) = host == "instagram.com" || host.endsWith(".instagram.com")

    private fun goInbox(view: WebView) {
        // Freno por si Instagram te manda a una pagina bloqueada una y otra vez
        val now = SystemClock.elapsedRealtime()
        redirectCount = if (now - lastRedirect < 3000) redirectCount + 1 else 0
        lastRedirect = now
        if (redirectCount < 4) view.post { view.loadUrl(INBOX) }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            val host = uri.host ?: return true // esquemas raros (intent://, instagram://) se ignoran
            val internal = isInstagram(host) && host != "l.instagram.com"
            val login = host.endsWith("facebook.com")
            if (!internal && !login) {
                try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                return true
            }
            if (internal && !isAllowed(uri.path ?: "/")) {
                goInbox(view)
                return true
            }
            return false
        }

        // Tambien se llama cuando Instagram cambia de pantalla sin recargar (SPA)
        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val uri = Uri.parse(url ?: return)
            val host = uri.host ?: return
            if (isInstagram(host) && !isAllowed(uri.path ?: "/")) goInbox(view)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            view.evaluateJavascript(HIDE_JS, null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        WebView.setWebContentsDebuggingEnabled(true) // para inspeccionar desde chrome://inspect; quitar al final
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = UA
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = Client()
        web.loadUrl(INBOX)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
