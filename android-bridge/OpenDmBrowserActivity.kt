package org.opendm.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Navigateur intégré natif Android, avec détection des vidéos « façon gestionnaire
 * de téléchargement » :
 *  1. interception réseau (shouldInterceptRequest) des flux .m3u8 / .mpd / .mp4 / .webm…
 *     et des flux YouTube / TikTok ;
 *  2. détection des pages vidéo connues (YouTube, TikTok, Instagram, X, Vimeo…),
 *     y compris lors des navigations internes des sites « SPA » (doUpdateVisitedHistory + hooks pushState) ;
 *  3. scan JavaScript des balises <video>/<source>.
 *
 * Le bouton ↓ reste visible en permanence : gris tant que rien n'est détecté, puis devient ROUGE
 * avec le compteur dès qu'une vidéo est capturée. Un appui permet de télécharger directement
 * ou de choisir la qualité dans OpenDM.
 */
class OpenDmBrowserActivity : AppCompatActivity() {

    private data class CaptureChoice(
        val label: String,
        val targetUrl: String,
        val directStart: Boolean,
        val formatId: String? = null,
        val container: String? = null
    )

    private lateinit var webView: WebView
    private lateinit var urlBar: EditText
    private lateinit var fabDownload: Button
    private lateinit var progress: ProgressBar
    private val detectedStreams = CopyOnWriteArrayList<String>()
    private val detectedKeys = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var pageIsVideo = false
    @Volatile private var pageKey: String = ""
    @Volatile private var currentPageUrl: String = ""
    @Volatile private var currentPageTitle: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    private val adHosts = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "adnxs.com", "popads.net", "popcash.net",
        "propellerads.com", "exoclick.com", "juicyads.com", "taboola.com",
        "outbrain.com", "mgid.com", "adsterra.com", "hilltopads.net"
    )

    private val videoPageRegex = Regex(
        "(youtube\\.com/(watch|shorts/|live/|embed/)|youtu\\.be/|tiktok\\.com/.*/video/|vm\\.tiktok\\.com/|" +
            "vimeo\\.com/\\d+|player\\.vimeo\\.com/video/|dailymotion\\.com/video/|dai\\.ly/|" +
            "instagram\\.com/(reel|reels|p|tv)/|(twitter|x)\\.com/[^/]+/status/|" +
            "facebook\\.com/.*(videos|watch|reel)|fb\\.watch/|twitch\\.tv/videos/|clips\\.twitch\\.tv/|" +
            "reddit\\.com/r/[^/]+/comments/|soundcloud\\.com/[^/]+/[^/?]+|bilibili\\.com/video/)",
        RegexOption.IGNORE_CASE
    )

    private val embeddedHttpRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun isAdHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return adHosts.any { h == it || h.endsWith(".$it") }
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "https://www.google.com"
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        embeddedHttpRegex.find(trimmed)?.value?.let { return it }
        if (!trimmed.contains(" ") && trimmed.contains(".")) {
            return "https://$trimmed"
        }
        return "https://www.google.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
    }

    /** Clé identifiant « la page vidéo courante » (le paramètre v= compte pour YouTube). */
    private fun keyForPage(url: String): String {
        return try {
            val u = Uri.parse(url)
            val v = u.getQueryParameter("v") ?: ""
            "${u.host}${u.path}?v=$v"
        } catch (_: Throwable) {
            url.substringBefore("#")
        }
    }

    /** Retourne un libellé si l'URL est un flux média téléchargeable, sinon null. */
    private fun classifyMedia(url: String): String? {
        val lower = url.lowercase()
        val path = lower.substringBefore("?").substringBefore("#")
        if (lower.startsWith("blob:") || lower.startsWith("data:")) return null
        if (
            path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
            path.endsWith(".css") || path.endsWith(".js") || path.endsWith(".json") ||
            path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ico")
        ) {
            return null
        }
        return when {
            path.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.contains("mpegurl") -> "Flux HLS (.m3u8)"
            path.endsWith(".mpd") -> "Flux DASH (.mpd)"
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "Vidéo MP4"
            path.endsWith(".webm") -> "Vidéo WebM"
            path.endsWith(".mov") -> "Vidéo MOV"
            path.endsWith(".mkv") -> "Vidéo MKV"
            path.endsWith(".flv") -> "Vidéo FLV"
            path.endsWith(".3gp") -> "Vidéo 3GP"
            path.endsWith(".mp3") -> "Audio MP3"
            path.endsWith(".m4a") -> "Audio M4A"
            lower.contains("mime=video%2f") || lower.contains("mime=video/") ||
                lower.contains("mime_type=video") || lower.contains("content_type=video") ||
                lower.contains("video.twimg.com/") ||
                (lower.contains(".mp4") && (lower.contains("fbcdn.net") || lower.contains("cdninstagram.com"))) -> "Flux vidéo"
            else -> null
        }
    }

    private fun isSegment(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore("?")
        if (lower.contains("bytestart=") || lower.contains("range=")) return true
        return path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac") ||
            Regex("(seg|chunk|frag)[-_]?\\d+", RegexOption.IGNORE_CASE).containsMatchIn(path.substringAfterLast("/"))
    }

    /** Appelé depuis n'importe quel thread quand une ressource réseau est vue. */
    private fun onResourceSeen(url: String) {
        val lower = url.lowercase()
        // Flux YouTube (MSE) ou TikTok en morceaux : on marque la page comme vidéo,
        // yt-dlp récupérera la meilleure qualité depuis l'URL de la page.
        if (
            lower.contains("googlevideo.com/videoplayback") ||
            lower.contains("youtube.com/videoplayback") ||
            ((lower.contains("tiktokcdn") || lower.contains("tiktokv.com")) &&
                (lower.contains("mime_type=video") || lower.contains("playback") || lower.contains("video/mp4")))
        ) {
            if (!pageIsVideo) {
                pageIsVideo = true
                mainHandler.post {
                    updateFab()
                    pulseFab()
                }
            }
            return
        }
        if (isSegment(url) && !lower.contains(".m3u8") && !lower.contains(".mpd")) return
        if (classifyMedia(url) == null) return
        addStream(url)
    }

    private fun addStream(url: String) {
        val key = url.substringBefore("?").substringBefore("#")
        if (!detectedKeys.add(key)) return
        detectedStreams.add(0, url)
        mainHandler.post {
            updateFab()
            pulseFab()
        }
    }

    private fun resetDetections() {
        detectedStreams.clear()
        detectedKeys.clear()
        pageIsVideo = false
    }

    /** Met à jour l'URL courante (navigation classique ou interne SPA). */
    private fun onPageUrlChanged(url: String?) {
        if (url.isNullOrEmpty() || url.startsWith("about:")) return
        val changed = url != currentPageUrl
        currentPageUrl = url
        if (changed && !urlBar.hasFocus()) {
            urlBar.setText(url)
        }
        val key = keyForPage(url)
        if (key != pageKey) {
            pageKey = key
            resetDetections()
        }
        if (videoPageRegex.containsMatchIn(url)) pageIsVideo = true
        updateFab()
    }

    private fun detectionCount(): Int {
        val n = detectedStreams.size
        return if (pageIsVideo) n + 1 else n
    }

    private fun fabBackground(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private fun updateFab() {
        if (!::fabDownload.isInitialized) return
        val n = detectionCount()
        if (n > 0) {
            fabDownload.background = fabBackground(Color.parseColor("#EF4444"))
            fabDownload.text = if (n > 1) "↓$n" else "↓"
            fabDownload.contentDescription = "$n vidéo(s) détectée(s) — télécharger"
        } else {
            fabDownload.background = fabBackground(Color.parseColor("#64748B"))
            fabDownload.text = "↓"
            fabDownload.contentDescription = "Aucune vidéo détectée"
        }
    }

    private fun pulseFab() {
        fabDownload.animate().cancel()
        fabDownload.scaleX = 1f
        fabDownload.scaleY = 1f
        fabDownload.animate().scaleX(1.25f).scaleY(1.25f).setDuration(140).withEndAction {
            fabDownload.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }.start()
    }

    /** Pont JavaScript : la page signale ses changements d'URL (SPA) et les <video>/<source>. */
    inner class JsBridge {
        @JavascriptInterface
        fun onPageState(url: String?, title: String?, hasVideo: Boolean) {
            if (!title.isNullOrBlank()) {
                currentPageTitle = title.trim()
            }
            mainHandler.post {
                onPageUrlChanged(url)
                if (hasVideo && !pageIsVideo) {
                    pageIsVideo = true
                    updateFab()
                    pulseFab()
                }
            }
        }

        @JavascriptInterface
        fun onVideoFound(url: String?) {
            if (url.isNullOrBlank()) return
            if (url.startsWith("blob:")) {
                // Vidéo en MSE (blob) : la page est une page vidéo, yt-dlp prendra l'URL de la page.
                if (!pageIsVideo) {
                    pageIsVideo = true
                    mainHandler.post {
                        updateFab()
                        pulseFab()
                    }
                }
                return
            }
            if (url.startsWith("http")) {
                if (classifyMedia(url) != null) addStream(url) else {
                    val key = url.substringBefore("?")
                    if (detectedKeys.add(key)) {
                        detectedStreams.add(0, url)
                        mainHandler.post {
                            updateFab()
                            pulseFab()
                        }
                    }
                }
            }
        }
    }

    private val scanJs = """
        (function(){
          if (!window.__opendmHooked) {
            window.__opendmHooked = true;
            var notifyState = function() {
              try {
                var v = document.querySelector('video');
                var hasV = !!v;
                OpenDMNative.onPageState(location.href, document.title || '', hasV);
              } catch(e) {}
            };
            var origPush = history.pushState;
            history.pushState = function() {
              var r = origPush.apply(this, arguments);
              setTimeout(notifyState, 60);
              return r;
            };
            var origReplace = history.replaceState;
            history.replaceState = function() {
              var r = origReplace.apply(this, arguments);
              setTimeout(notifyState, 60);
              return r;
            };
            window.addEventListener('popstate', notifyState, true);
            window.addEventListener('hashchange', notifyState, true);
            window.addEventListener('yt-navigate-finish', function() {
              notifyState();
              if (window.__opendmScan) window.__opendmScan();
            }, true);
          }
          if (window.__opendmScan) { window.__opendmScan(); return; }
          var seen = {};
          var lastHref = '';
          var lastHasVideo = false;
          function report(u){
            if (!u || seen[u]) return; seen[u] = 1;
            try { OpenDMNative.onVideoFound(String(u)); } catch(e) {}
          }
          window.__opendmScan = function(){
            try {
              var v = document.querySelector('video');
              var hasVid = !!(v && (v.readyState >= 1 || v.currentSrc || v.src || v.querySelector('source'))) || !!v;
              if (location.href !== lastHref || hasVid !== lastHasVideo) {
                lastHref = location.href;
                lastHasVideo = hasVid;
                try { OpenDMNative.onPageState(location.href, document.title || '', hasVid); } catch(e) {}
              }
              var els = document.querySelectorAll('video, video source, audio, audio source');
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                report(el.currentSrc || el.src || el.getAttribute('src'));
              }
              var metas = document.querySelectorAll('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]');
              for (var j = 0; j < metas.length; j++) report(metas[j].content);
            } catch(e) {}
          };
          document.addEventListener('play', function(){ window.__opendmScan(); }, true);
          document.addEventListener('loadedmetadata', function(){ window.__opendmScan(); }, true);
          setInterval(window.__opendmScan, 1200);
          window.__opendmScan();
        })();
    """.trimIndent()

    private fun loadTarget(raw: String) {
        val target = normalizeUrl(raw)
        urlBar.setText(target)
        urlBar.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(urlBar.windowToken, 0)
        onPageUrlChanged(target)
        webView.loadUrl(target)
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val btnBack = Button(this).apply {
            text = "←"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        }

        urlBar = EditText(this).apply {
            hint = "Rechercher ou inscrire l'URL..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#0F172A"))
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isSingleLine = true
            setSelectAllOnFocus(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setOnEditorActionListener { _, actionId, _ ->
                if (
                    actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    actionId == EditorInfo.IME_ACTION_SEND ||
                    actionId == EditorInfo.IME_NULL
                ) {
                    loadTarget(text.toString())
                    true
                } else false
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP) {
                    loadTarget(text.toString())
                    true
                } else false
            }
        }

        val btnGo = Button(this).apply {
            text = "→"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#3B82F6"))
            }
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener { loadTarget(urlBar.text.toString()) }
        }

        val btnClose = Button(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener { finish() }
        }

        topBar.addView(btnBack, LinearLayout.LayoutParams(dp(42), dp(42)))
        topBar.addView(urlBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(btnGo, LinearLayout.LayoutParams(dp(44), dp(38)).apply {
            setMargins(dp(6), 0, dp(2), 0)
        })
        topBar.addView(btnClose, LinearLayout.LayoutParams(dp(40), dp(42)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            visibility = View.GONE
        }

        val root = FrameLayout(this)
        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            // Confidentialité stricte & anti-popups
            setGeolocationEnabled(false)
            @Suppress("DEPRECATION")
            saveFormData = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(JsBridge(), "OpenDMNative")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: android.webkit.GeolocationPermissions.Callback?
            ) {
                // Refus systématique de la géolocalisation
                callback?.invoke(origin, false, false)
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") return false
                if (scheme == "intent") {
                    try {
                        val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        val fallback = parsed.getStringExtra("browser_fallback_url")
                        if (
                            !fallback.isNullOrEmpty() &&
                            fallback.startsWith("http", ignoreCase = true) &&
                            !fallback.contains("play.google.com", ignoreCase = true) &&
                            Uri.parse(fallback).path?.let { it.length > 1 } == true
                        ) {
                            view?.loadUrl(fallback)
                        }
                    } catch (_: Throwable) {
                    }
                    return true
                }
                // vnd.youtube:, market:, etc. : on reste dans le navigateur intégré
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (isAdHost(request?.url?.host)) {
                    // Bloqueur de publicités & trackers intégré
                    return WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                }
                val reqUrl = request?.url?.toString() ?: return null
                if (request.isForMainFrame) return null
                try {
                    onResourceSeen(reqUrl)
                } catch (_: Throwable) {
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                onPageUrlChanged(url)
                // Un lien direct vers un fichier vidéo est lui-même une vidéo
                if (url != null && classifyMedia(url) != null) addStream(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                // Appelé aussi lors des navigations internes (YouTube, TikTok… = sites SPA)
                onPageUrlChanged(url)
                view?.evaluateJavascript(scanJs, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onPageUrlChanged(url)
                view?.evaluateJavascript(scanJs, null)
            }
        }

        fabDownload = Button(this).apply {
            text = "↓"
            textSize = 20f
            setTextColor(Color.WHITE)
            background = fabBackground(Color.parseColor("#64748B"))
            elevation = dp(6).toFloat()
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener { showCaptureMenu() }
        }

        val fabParams = FrameLayout.LayoutParams(dp(58), dp(58)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            setMargins(0, 0, dp(16), dp(68))
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(fabDownload, fabParams)

        container.addView(topBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        container.addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(3)
        ))
        container.addView(root, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        setContentView(container)
        OpenDmInsets.apply(this, Color.parseColor("#1E293B"), container)
        updateFab()

        loadTarget(intent.getStringExtra("url") ?: "https://www.youtube.com")
    }

    /** Nouvelle URL demandée alors que le navigateur est déjà ouvert (singleTop). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra("url") ?: return
        loadTarget(url)
    }

    private fun cleanPageTitle(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var cleaned = raw.trim()
            .replace(Regex("""^\(\d+\)\s*"""), "")
            .replace(Regex("""\s*(?:-|—|\||/|•)\s*(YouTube|TikTok|Dailymotion|Vimeo|Instagram|X|Facebook)\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+on\s+Vimeo\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        val genericTitles = setOf("", "youtube", "tiktok", "home", "accueil", "watch", "dailymotion", "vimeo", "instagram", "x", "facebook")
        if (genericTitles.contains(cleaned.lowercase())) return null
        return cleaned
    }

    private fun showCaptureMenu() {
        val pageUrl = webView.url ?: currentPageUrl
        if (pageUrl.isEmpty()) return
        val choices = mutableListOf<CaptureChoice>()
        val targetForPresets = if (videoPageRegex.containsMatchIn(pageUrl) || detectedStreams.isEmpty()) {
            pageUrl
        } else {
            detectedStreams.first()
        }

        if (pageIsVideo || videoPageRegex.containsMatchIn(pageUrl) || detectedStreams.isNotEmpty()) {
            choices.add(
                CaptureChoice(
                    label = "🎬 Télécharger la vidéo — Meilleure qualité (MP4)",
                    targetUrl = targetForPresets,
                    directStart = true,
                    formatId = "bv*+ba/b",
                    container = "mp4"
                )
            )
            choices.add(
                CaptureChoice(
                    label = "📺 Vidéo 1080p Full HD (MP4)",
                    targetUrl = targetForPresets,
                    directStart = true,
                    formatId = "bv*[height<=1080]+ba/b[height<=1080]/b",
                    container = "mp4"
                )
            )
            choices.add(
                CaptureChoice(
                    label = "📱 Vidéo 720p HD (MP4)",
                    targetUrl = targetForPresets,
                    directStart = true,
                    formatId = "bv*[height<=720]+ba/b[height<=720]/b",
                    container = "mp4"
                )
            )
            choices.add(
                CaptureChoice(
                    label = "🔉 Vidéo 480p (MP4)",
                    targetUrl = targetForPresets,
                    directStart = true,
                    formatId = "bv*[height<=480]+ba/b[height<=480]/b",
                    container = "mp4"
                )
            )
            choices.add(
                CaptureChoice(
                    label = "🎵 Audio uniquement (MP3)",
                    targetUrl = targetForPresets,
                    directStart = true,
                    formatId = "ba/b",
                    container = "mp3"
                )
            )
        }

        detectedStreams.take(6).forEach { stream ->
            val tag = classifyMedia(stream) ?: "Flux vidéo"
            val name = stream.substringBefore("?").substringAfterLast("/").take(40)
            choices.add(
                CaptureChoice(
                    label = "📥 $tag : $name",
                    targetUrl = stream,
                    directStart = true
                )
            )
        }

        choices.add(
            CaptureChoice(
                label = "⚙️ Choisir le format détaillé dans OpenDM…",
                targetUrl = pageUrl,
                directStart = false
            )
        )

        val n = detectionCount()
        val title = if (n > 0) "$n vidéo(s) détectée(s) — OpenDM"
        else "Aucune vidéo détectée — lancez la lecture puis réessayez"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(choices.map { it.label }.toTypedArray()) { _, which ->
                sendToOpenDm(choices[which], pageUrl)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun sendToOpenDm(choice: CaptureChoice, pageUrl: String) {
        Toast.makeText(this, "Préparation du téléchargement…", Toast.LENGTH_SHORT).show()
        val cookies = CookieManager.getInstance().getCookie(choice.targetUrl)
            ?.takeIf { it.isNotEmpty() }
            ?: CookieManager.getInstance().getCookie(pageUrl)
        val ua = webView.settings.userAgentString
        val titleHint = cleanPageTitle(webView.title ?: currentPageTitle)
        val endpoint = if (choice.directStart) {
            "http://127.0.0.1:45678/api/downloads"
        } else {
            "http://127.0.0.1:45678/api/intercept/prompt"
        }
        thread(isDaemon = true) {
            try {
                val conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.connectTimeout = 5000
                conn.readTimeout = 45000
                conn.doOutput = true

                val payload = JSONObject()
                    .put("url", choice.targetUrl)
                    .put("referrer", pageUrl)
                    .put("user_agent", ua)
                    .apply {
                        if (!cookies.isNullOrEmpty()) put("cookies", cookies)
                        if (!choice.formatId.isNullOrEmpty()) put("format_id", choice.formatId)
                        if (!choice.container.isNullOrEmpty()) put("target_container", choice.container)
                        if (!titleHint.isNullOrEmpty()) put("title_hint", titleHint)
                    }
                    .toString()

                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                runOnUiThread {
                    if (code in 200..299) {
                        val msg = if (choice.directStart) {
                            "Téléchargement lancé dans OpenDM !"
                        } else {
                            "Vidéo envoyée vers OpenDM !"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        finish()
                    } else {
                        Toast.makeText(this, "Erreur OpenDM ($code)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Erreur : ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
