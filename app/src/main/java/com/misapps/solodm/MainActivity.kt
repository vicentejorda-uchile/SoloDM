package com.misapps.solodm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout

class MainActivity : Activity() {

    private lateinit var web: WebView       // pantalla principal: mensajes, reels recibidos, historias abiertas
    private lateinit var storyWeb: WebView  // franja de arriba: solo la barra de historias
    private lateinit var strip: FrameLayout

    private var stripShown = false
    private var reelCode: String? = null
    private var lastRedirect = 0L
    private var redirectCount = 0

    companion object {
        const val INBOX = "https://www.instagram.com/direct/inbox/"
        const val HOME = "https://www.instagram.com/"

        // Ajustes de la franja de historias (en dp). Si se corta o sobra algo, cambia estos números:
        const val STRIP_HEIGHT_DP = 116   // alto visible de la franja
        const val STRIP_OFFSET_DP = 76    // cuánto se sube la página para esconder el logo de Instagram
        const val STRIP_PAGE_DP = 420     // alto total de la página dentro de la franja

        // Rutas permitidas en la pantalla principal (con sesión iniciada).
        // El inicio "/" y /explore, /reels quedan bloqueados y te devuelven a los mensajes.
        val ALLOWED = listOf(
            "/direct", "/accounts", "/challenge", "/reel/", "/p/", "/stories/",
            "/web", "/api", "/ajax", "/graphql", "/static",
            "/auth_platform", "/privacy", "/consent"
        )

        // Detecta el código de un Reel o post: /reel/CODIGO/ o /p/CODIGO/
        val MEDIA = Regex("^/(?:reel|p)/([^/?#]+)")

        // Para la pantalla principal
        const val MAIN_JS = """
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
                css('solodm-nav', true, 'a[href="/"], a[href^="/explore"], a[href^="/reels"] { display: none !important; }');
                css('solodm-lock', /^\/reel\//.test(p), 'html, body, body * { touch-action: none !important; overscroll-behavior: none !important; }');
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

        // Para la franja de historias: esconde las publicaciones, las ventanas emergentes
        // de Instagram y permite solo deslizar de lado
        const val STRIP_JS = """
            (function(){
              if (window.__solodmStrip) return;
              window.__solodmStrip = true;
              var el = document.createElement('style'); el.id = 'solodm-strip';
              el.textContent = 'article { display: none !important; } ' +
                '[role="dialog"] { display: none !important; } ' +
                'body * { touch-action: pan-x !important; } ' +
                'html, body { overflow-y: hidden !important; }';
              document.documentElement.appendChild(el);

              // Esconde cualquier capa fija que tape casi toda la franja (ventanas y fondos oscuros)
              function sweep(){
                var list = document.querySelectorAll('div');
                for (var i = 0; i < list.length; i++) {
                  var n = list[i];
                  if (n.style.display === 'none') continue;
                  if (getComputedStyle(n).position !== 'fixed') continue;
                  var r = n.getBoundingClientRect();
                  if (r.width >= window.innerWidth * 0.8 && r.height >= window.innerHeight * 0.4) {
                    n.style.setProperty('display', 'none', 'important');
                  }
                }
              }
              var t = null;
              new MutationObserver(function(){
                if (t) return;
                t = setTimeout(function(){ t = null; sweep(); }, 250);
              }).observe(document.documentElement, { childList: true, subtree: true });
              sweep();
            })();
        """

        const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }

    private fun isInstagram(host: String) = host == "instagram.com" || host.endsWith(".instagram.com")

    // Mientras no hayas iniciado sesión no se bloquea nada (así funcionan los pasos de verificación)
    private fun loggedIn(): Boolean =
        CookieManager.getInstance().getCookie("https://www.instagram.com")?.contains("sessionid=") == true

    private fun isAllowed(path: String): Boolean {
        if (!loggedIn()) return true
        return ALLOWED.any { path.startsWith(it) }
    }

    private fun goInbox(view: WebView) {
        // Freno por si Instagram te manda a una página bloqueada una y otra vez
        val now = SystemClock.elapsedRealtime()
        redirectCount = if (now - lastRedirect < 3000) redirectCount + 1 else 0
        lastRedirect = now
        if (redirectCount < 4) view.post { view.loadUrl(INBOX) }
    }

    // La franja de historias solo se ve en la bandeja de mensajes
    private fun updateStrip(show: Boolean) {
        if (show && !stripShown) storyWeb.loadUrl(HOME)
        if (show != stripShown) {
            strip.visibility = if (show) View.VISIBLE else View.GONE
            stripShown = show
        }
    }

    private inner class MainClient : WebViewClient() {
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

        // También se llama cuando Instagram cambia de pantalla sin recargar la página
        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val uri = Uri.parse(url ?: return)
            val host = uri.host ?: return
            if (!isInstagram(host)) return
            val path = uri.path ?: "/"

            if (!isAllowed(path)) { goInbox(view); return }

            updateStrip(loggedIn() && path.startsWith("/direct/inbox"))

            // Anti doom-scroll: solo puedes ver el Reel que abriste. Si cambia a otro, te saca.
            val code = MEDIA.find(path)?.groupValues?.get(1)
            if (code == null) {
                reelCode = null
            } else if (reelCode == null) {
                reelCode = code
            } else if (code != reelCode) {
                reelCode = null
                goInbox(view)
                return
            }
            view.evaluateJavascript(MAIN_JS, null)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            view.evaluateJavascript(MAIN_JS, null)
        }
    }

    private inner class StripClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            val host = uri.host ?: return true
            if (!isInstagram(host)) return true
            val path = uri.path ?: "/"
            if (path.startsWith("/stories/")) {
                web.loadUrl(uri.toString()) // la historia se abre en la pantalla grande
                return true
            }
            return path != "/" // en la franja solo se permite el inicio
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val uri = Uri.parse(url ?: return)
            val host = uri.host ?: return
            if (!isInstagram(host)) return
            val path = uri.path ?: "/"
            if (path.startsWith("/stories/")) {
                web.loadUrl(uri.toString())
                view.post { view.loadUrl(HOME) }
            } else if (path != "/") {
                view.post { view.loadUrl(HOME) }
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            view.evaluateJavascript(STRIP_JS, null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setup(w: WebView, autoplay: Boolean) {
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = !autoplay
            userAgentString = UA
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        web = WebView(this)
        storyWeb = WebView(this)

        strip = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            addView(
                storyWeb,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(STRIP_PAGE_DP)).apply {
                    topMargin = -dp(STRIP_OFFSET_DP)
                }
            )
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(STRIP_HEIGHT_DP)))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)

        WebView.setWebContentsDebuggingEnabled(true) // para inspeccionar desde chrome://inspect; quitar al final
        setup(web, true)
        setup(storyWeb, false)
        web.webViewClient = MainClient()
        storyWeb.webViewClient = StripClient()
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
