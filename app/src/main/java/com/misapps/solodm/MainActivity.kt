package com.misapps.solodm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var btnDm: Button
    private lateinit var btnStories: Button

    private var storiesMode = false   // false = Mensajes, true = Historias
    private var clearNext = false     // limpiar el historial al cambiar de pestaña
    private var reelCode: String? = null
    private var lastRedirect = 0L
    private var redirectCount = 0

    companion object {
        const val INBOX = "https://www.instagram.com/direct/inbox/"
        const val HOME = "https://www.instagram.com/"

        // Rutas permitidas (con sesión iniciada). Todo lo demás te devuelve a la pestaña actual.
        val ALLOWED = listOf(
            "/direct", "/accounts", "/challenge", "/reel/", "/p/", "/stories/",
            "/web", "/api", "/ajax", "/graphql", "/static",
            "/auth_platform", "/privacy", "/consent"
        )

        // Detecta el código de un Reel o post: /reel/CODIGO/ o /p/CODIGO/
        val MEDIA = Regex("^/(?:reel|p)/([^/?#]+)")

        // Se ejecuta dentro de la página de Instagram
        const val JS = """
            (function(){
              function css(id, on, text){
                var el = document.getElementById(id);
                if (on && !el) {
                  el = document.createElement('style'); el.id = id; el.textContent = text;
                  document.documentElement.appendChild(el);
                } else if (!on && el) { el.remove(); }
              }
              function apply(){
                var p = location.pathname;
                // 1) Oculta los botones de Inicio / Explorar / Reels
                css('solodm-nav', true, 'a[href="/"], a[href^="/explore"], a[href^="/reels"] { display: none !important; }');
                // 2) En un Reel: bloquea el deslizar para que no puedas pasar al siguiente
                css('solodm-lock', /^\/reel\//.test(p), 'html, body, body * { touch-action: none !important; overscroll-behavior: none !important; }');
                // 3) En Historias: esconde las publicaciones y deja solo las historias
                css('solodm-feed', !!window.__solodmStories && p === '/', 'article { display: none !important; }');
              }
              if (!window.__solodmHooked) {
                window.__solodmHooked = true;
                ['pushState', 'replaceState'].forEach(function(m){
                  var o = history[m];
                  history[m] = function(){ var r = o.apply(this, arguments); apply(); return r; };
                });
                window.addEventListener('popstate', apply);
              }
              apply();
            })();
        """

        const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }

    private fun script(): String = "window.__solodmStories=" + storiesMode + ";" + JS

    private fun baseUrl() = if (storiesMode) HOME else INBOX

    private fun isInstagram(host: String) = host == "instagram.com" || host.endsWith(".instagram.com")

    // Mientras no hayas iniciado sesión no se bloquea nada (así funcionan los pasos de verificación)
    private fun loggedIn(): Boolean =
        CookieManager.getInstance().getCookie("https://www.instagram.com")?.contains("sessionid=") == true

    private fun isAllowed(path: String): Boolean {
        if (!loggedIn()) return true
        if (path == "/" && storiesMode) return true
        return ALLOWED.any { path.startsWith(it) }
    }

    private fun goBase(view: WebView) {
        // Freno por si Instagram te manda a una página bloqueada una y otra vez
        val now = SystemClock.elapsedRealtime()
        redirectCount = if (now - lastRedirect < 3000) redirectCount + 1 else 0
        lastRedirect = now
        if (redirectCount < 4) view.post { view.loadUrl(baseUrl()) }
    }

    private fun switchTo(stories: Boolean) {
        storiesMode = stories
        reelCode = null
        clearNext = true
        updateButtons()
        web.loadUrl(baseUrl())
    }

    private fun updateButtons() {
        btnDm.alpha = if (storiesMode) 0.45f else 1f
        btnStories.alpha = if (storiesMode) 1f else 0.45f
    }

    private fun tab(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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
                goBase(view)
                return true
            }
            return false
        }

        // También se llama cuando Instagram cambia de pantalla sin recargar la página
        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val uri = Uri.parse(url ?: return)
            val host = uri.host ?: return
            if (!isInstagram(host)) return
            val path = uri.path ?: "/"

            if (!isAllowed(path)) { goBase(view); return }

            // Anti doom-scroll: solo puedes ver el Reel que abriste. Si cambia a otro, te saca.
            val code = MEDIA.find(path)?.groupValues?.get(1)
            if (code == null) {
                reelCode = null
            } else if (reelCode == null) {
                reelCode = code
            } else if (code != reelCode) {
                reelCode = null
                goBase(view)
                return
            }
            view.evaluateJavascript(script(), null)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            if (clearNext) { view.clearHistory(); clearNext = false }
            view.evaluateJavascript(script(), null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        btnDm = tab("Mensajes") { switchTo(false) }
        btnStories = tab("Historias") { switchTo(true) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            addView(btnDm)
            addView(btnStories)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(
                bar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        setContentView(root)
        updateButtons()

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
