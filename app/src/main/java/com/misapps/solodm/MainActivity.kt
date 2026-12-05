package com.misapps.solodm

import android.content.Context
import android.os.Build
import android.util.Base64
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.File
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
    private val prefs by lazy { getSharedPreferences("solodm", MODE_PRIVATE) }
    private val myUser: String? get() = prefs.getString("me", null)
    private var cachedCount = 0
    private val startedAt = SystemClock.elapsedRealtime()
    private var lastStoryLoad = 0L
    private var fileCb: ValueCallback<Array<Uri>>? = null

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
              if (!window.__solodmMe && window.SoloDM) {
                window.__solodmMe = true;
                fetch('/api/v1/accounts/current_user/?edit=true', {credentials: 'include', headers: {'X-IG-App-ID': '936619743392459'}})
                  .then(function(r){ return r.json(); })
                  .then(function(j){ if (j && j.user && j.user.username) window.SoloDM.me(j.user.username); })
                  .catch(function(){});
              }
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
    
    private fun isOwnProfile(path: String): Boolean {
        val u = myUser ?: return false
        return path.equals("/$u", true) || path.startsWith("/$u/", true)
    }
    
    private fun isAllowed(path: String): Boolean {
        if (!loggedIn()) return true
        return isOwnProfile(path) || ALLOWED.any { path.startsWith(it) }
    }
    
    private fun openProfile() {
        val u = myUser
        web.loadUrl(if (u != null) "https://www.instagram.com/$u/" else "https://www.instagram.com/accounts/edit/")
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
        val now = SystemClock.elapsedRealtime()
        if (show && !stripShown && now - lastStoryLoad > 300_000) {
            lastStoryLoad = now
            storyWeb.postDelayed({ storyWeb.loadUrl(HOME) }, 1500) // deja que la bandeja cargue primero
        }
        if (show != stripShown) {
            strip.visibility = if (show) View.VISIBLE else View.GONE
            stripShown = show
        }
    }

    // ---------- Franja de historias dibujada por la app ----------

    inner class Bridge {
        @JavascriptInterface
        fun me(u: String) {
            if (NAME_OK.matches(u)) prefs.edit().putString("me", u).apply()
        }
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
            // con caché mostrado, ignora lecturas parciales mientras el escaneo avanza
            if (arr.length() < cachedCount && SystemClock.elapsedRealtime() - startedAt < 15000) return
            
            val names = StringBuilder()
            for (i in 0 until arr.length()) names.append(arr.getJSONObject(i).optString("n")).append(',')
            if (names.toString() == shownNames) return
            shownNames = names.toString()
            prefs.edit().putString("stories", arr.toString()).apply()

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
        loadImage(name, src, img)
        return col
    }

    private fun loadImage(name: String, src: String, view: ImageView) {
        bitmaps[name]?.let { view.setImageBitmap(it); return }
        val f = File(File(filesDir, "stories").apply { mkdirs() }, "$name.jpg")
        if (f.exists()) {
            BitmapFactory.decodeFile(f.path)?.let { bitmaps[name] = it; view.setImageBitmap(it) }
            if (System.currentTimeMillis() - f.lastModified() < 6 * 3600_000L) return
        }
        Thread {
            try {
                val bytes = URL(src).openStream().use { it.readBytes() }
                f.writeBytes(bytes)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) runOnUiThread { bitmaps[name] = bmp; view.setImageBitmap(bmp) }
            } catch (_: Exception) {
            }
        }.start()
    }

    // ---------- Clientes web ----------

    private inner class MainChrome : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams
        ): Boolean {
            fileCb?.onReceiveValue(null)
            fileCb = cb
            return try {
                startActivityForResult(params.createIntent(), 1001)
                true
            } catch (e: Exception) {
                fileCb = null
                cb.onReceiveValue(null)
                false
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 1001) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCb = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    // GIF/sticker del teclado: se inyecta como archivo en el input de la página
    private fun injectContent(uri: Uri) {
        Thread {
            try {
                val mime = contentResolver.getType(uri) ?: "image/gif"
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@Thread
                if (bytes.size > 3_000_000) return@Thread
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val js = "(function(){var s=atob('" + b64 + "'),a=new Uint8Array(s.length);" +
                    "for(var i=0;i<s.length;i++)a[i]=s.charCodeAt(i);" +
                    "var f=new File([a],'sticker." + mime.substringAfter('/') + "',{type:'" + mime + "'});" +
                    "var dt=new DataTransfer();dt.items.add(f);" +
                    "var inp=document.querySelector('input[type=file]');" +
                    "if(inp){inp.files=dt.files;inp.dispatchEvent(new Event('change',{bubbles:true}));}})();"
                runOnUiThread { web.evaluateJavascript(js, null) }
            } catch (_: Exception) {
            }
        }.start()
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
            val host = request.url.host ?: return true
            if (!isInstagram(host)) return true
            return (request.url.path ?: "/") != "/" // en la página oculta solo se permite el inicio
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val p = request.url.path ?: ""
            if (p.endsWith(".mp4") || p.endsWith(".m4s") || p.endsWith(".webm") ||
                p.endsWith(".mpd") || p.endsWith(".m4a") || p.endsWith(".mp3")) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            return null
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

        web = ChatWebView(this) { injectContent(it) }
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
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(64) })
            addView(storyMsg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                TextView(context).apply {
                    text = "Perfil"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(Color.DKGRAY)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xFFEFEFEF.toInt()) }
                    setOnClickListener { openProfile() }
                },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL)
                    .apply { rightMargin = dp(8) }
            )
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
        prefs.getString("stories", null)?.let {
            showStories("{\"items\":" + it + "}")
            cachedCount = JSONArray(it).length()
        }

        WebView.setWebContentsDebuggingEnabled(true) // para inspeccionar desde chrome://inspect; quitar al final
        setup(web)
        setup(storyWeb)
        storyWeb.addJavascriptInterface(Bridge(), "SoloDM")
        web.addJavascriptInterface(Bridge(), "SoloDM")
        web.webChromeClient = MainChrome()
        storyWeb.settings.mediaPlaybackRequiresUserGesture = true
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

class ChatWebView(ctx: Context, private val onContent: (Uri) -> Unit) : WebView(ctx) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs) ?: return null
        EditorInfoCompat.setContentMimeTypes(outAttrs, arrayOf("image/gif", "image/png", "image/jpeg", "image/webp"))
        return InputConnectionCompat.createWrapper(ic, outAttrs) { info, flags, _ ->
            if (Build.VERSION.SDK_INT >= 25 &&
                (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) {
                try { info.requestPermission() } catch (_: Exception) { return@createWrapper false }
            }
            onContent(info.contentUri)
            true
        }
    }
}
