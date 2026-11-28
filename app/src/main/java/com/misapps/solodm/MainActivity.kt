package com.misapps.solodm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.URL

class MainActivity : Activity() {

    private lateinit var web: WebView       // pantalla principal: mensajes, reels recibidos, historias abiertas
    private lateinit var storyWeb: WebView  // oculta: solo sirve para leer qué historias hay
    private lateinit var strip: FrameLayout // franja de arriba (dibujada por la app, no por Instagram)
    private lateinit var storyRow: LinearLayout
    private lateinit var storyMsg: TextView

    private var stripShown = false
    private var shownNames = ""
    private val bitmaps = HashMap<String, Bitmap>()
    private var reelCode: String? = null
    private var lastRedirect = 0L
    private var redirectCount = 0

    companion object {
        const val INBOX = "https://www.instagram.com/direct/inbox/"
        const val HOME = "https://www.instagram.com/"

        const val STRIP_HEIGHT_DP = 112   // alto de la franja de historias

        val NAME_OK = Regex("^[A-Za-z0-9._]+$")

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

        // Para la página oculta: lee los círculos de historias (foto + nombre) y se los
        // pasa a la app. La app los dibuja ella misma, así que las ventanas emergentes
        // de Instagram ya no importan.
        const val STRIP_JS = """
            (function(){
              if (window.__solodmStrip) return;
              window.__solodmStrip = true;
              var st = document.createElement('style');
              st.textContent = 'article { display: none !important; } [role="dialog"] { display: none !important; }';
              document.documentElement.appendChild(st);

              var store = {};
              var scroller = null;

              function findScroller(im){
                var n = im.parentElement;
                while (n && n !== document.body) {
                  var ox = getComputedStyle(n).overflowX;
                  if ((ox === 'auto' || ox === 'scroll') && n.scrollWidth > n.clientWidth + 10) return n;
                  n = n.parentElement;
                }
                return null;
              }

              // Busca el texto (nombre de usuario) justo debajo de una foto
              function textBelow(img){
                var r = img.getBoundingClientRect(), best = null, bestD = 100000;
                var node = img;
                for (var up = 0; up < 6 && node; up++) {
                  node = node.parentElement;
                  if (!node) break;
                  var leaves = node.querySelectorAll('span,div');
                  for (var i = 0; i < leaves.length; i++) {
                    var l = leaves[i];
                    if (l.children.length) continue;
                    var t = (l.textContent || '').trim();
                    if (!t || t.length > 40) continue;
                    var b = l.getBoundingClientRect();
                    if (b.top < r.bottom - 6 || b.top > r.bottom + 40) continue;
                    if (b.right < r.left || b.left > r.right) continue;
                    var dd = b.top - r.bottom;
                    if (dd < bestD) { bestD = dd; best = t; }
                  }
                  if (best) return best;
                }
                return null;
              }

              function scan(){
                var imgs = document.querySelectorAll('img'), cand = 0;
                for (var i = 0; i < imgs.length; i++) {
                  var im = imgs[i], r = im.getBoundingClientRect();
                  if (r.width < 40 || r.width > 120 || Math.abs(r.width - r.height) > 8) continue;
                  if (r.top < 40 || r.top > 320) continue;
                  if (!/^https?:/.test(im.src)) continue;
                  cand++;
                  if (!scroller) scroller = findScroller(im);
                  var name = textBelow(im);
                  if (!name || !/^[A-Za-z0-9._]+$/.test(name)) continue;
                  var x = r.left + (scroller ? scroller.scrollLeft : 0);
                  if (!store[name]) store[name] = { n: name, s: im.src, x: x };
                }
                // desliza la barra de historias para ir descubriendo más círculos
                if (scroller && scroller.scrollLeft + scroller.clientWidth < scroller.scrollWidth - 2) {
                  scroller.scrollLeft += scroller.clientWidth * 0.8;
                }
                var items = Object.keys(store).map(function(k){ return store[k]; });
                items.sort(function(a, b){ return a.x - b.x; });
                if (window.SoloDM) {
                  window.SoloDM.stories(JSON.stringify({ items: items, dbg: 'img=' + imgs.length + ' cand=' + cand }));
                }
              }

              var n = 0;
              var iv = setInterval(function(){ scan(); if (++n > 40) clearInterval(iv); }, 800);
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

    // ---------- Franja de historias dibujada por la app ----------

    inner class Bridge {
        @JavascriptInterface
        fun stories(json: String) {
            runOnUiThread { showStories(json) }
        }
    }

    private fun showStories(json: String) {
        try {
            val o = JSONObject(json)
            val arr = o.getJSONArray("items")
            if (arr.length() == 0) {
                if (shownNames.isEmpty()) {
                    storyMsg.text = "Cargando historias… (" + o.optString("dbg") + ")"
                    storyMsg.visibility = View.VISIBLE
                }
                return
            }
            val names = StringBuilder()
            for (i in 0 until arr.length()) names.append(arr.getJSONObject(i).optString("n")).append(',')
            if (names.toString() == shownNames) return
            shownNames = names.toString()

            storyMsg.visibility = View.GONE
            storyRow.removeAllViews()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val name = item.optString("n")
                val src = item.optString("s")
                if (!NAME_OK.matches(name) || !src.startsWith("https://")) continue
                storyRow.addView(storyItem(name, src))
            }
        } catch (_: Exception) {
        }
    }

    private fun storyItem(name: String, src: String): View {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val ring = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BL_TR,
                intArrayOf(0xFFFEDA75.toInt(), 0xFFFA7E1E.toInt(), 0xFFD62976.toInt(), 0xFF962FBF.toInt())
            ).apply { shape = GradientDrawable.OVAL }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.LTGRAY)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        }
        ring.addView(img, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER))

        val label = TextView(this).apply {
            text = name
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            addView(ring, LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(label, LinearLayout.LayoutParams(dp(68), ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnClickListener { web.loadUrl("https://www.instagram.com/stories/" + name + "/") }
        }
        loadImage(src, img)
        return col
    }

    private fun loadImage(src: String, view: ImageView) {
        val cached = bitmaps[src]
        if (cached != null) { view.setImageBitmap(cached); return }
        Thread {
            try {
                val bmp = BitmapFactory.decodeStream(URL(src).openStream())
                if (bmp != null) runOnUiThread { bitmaps[src] = bmp; view.setImageBitmap(bmp) }
            } catch (_: Exception) {
            }
        }.start()
    }

    // ---------- Clientes web ----------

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
            val host = request.url.host ?: return true
            if (!isInstagram(host)) return true
            return (request.url.path ?: "/") != "/" // en la página oculta solo se permite el inicio
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val uri = Uri.parse(url ?: return)
            val host = uri.host ?: return
            if (!isInstagram(host)) return
            if ((uri.path ?: "/") != "/") view.post { view.loadUrl(HOME) }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            view.evaluateJavascript(STRIP_JS, null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setup(w: WebView) {
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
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

        storyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), 0)
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(
                storyRow,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
        storyMsg = TextView(this).apply {
            text = "Cargando historias…"
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
        }
        val cover = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(storyMsg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        strip = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            // La página de Instagram queda debajo, tapada por la franja de la app
            addView(storyWeb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(500)))
            addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(STRIP_HEIGHT_DP)))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)

        WebView.setWebContentsDebuggingEnabled(true) // para inspeccionar desde chrome://inspect; quitar al final
        setup(web)
        setup(storyWeb)
        storyWeb.addJavascriptInterface(Bridge(), "SoloDM")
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
