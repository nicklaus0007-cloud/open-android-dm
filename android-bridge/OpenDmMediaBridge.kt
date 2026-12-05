package org.opendm.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Pont HTTP local (127.0.0.1:45679) pour exposer youtubedl-android + FFmpeg
 * au moteur Rust `opendm-core` sur Android.
 *
 * Dépendances Gradle (app/build.gradle.kts) :
 *   implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
 *   implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
 */
object OpenDmMediaBridge {
    private const val PORT = 45679
    private const val YTDLP_BUNDLE_STAMP = "0.18.1-2026-v3"

    @Volatile
    private var started = false
    @Volatile
    private var mediaInitialized = false
    @Volatile
    private var mediaInitError: String? = null
    private val initLock = Any()
    private val initLatch = CountDownLatch(1)
    private lateinit var appCtx: Context
    @Volatile
    private var activityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    class DownloadJobState(
        @Volatile var status: String = "running",
        @Volatile var statusText: String? = "Préparation du moteur vidéo…",
        @Volatile var progressPct: Float = 0f,
        @Volatile var downloadedBytes: Long = 0L,
        @Volatile var totalBytes: Long? = null,
        @Volatile var speedBps: Long = 0L,
        @Volatile var etaSeconds: Long? = null,
        @Volatile var title: String? = null,
        @Volatile var finalPath: String? = null,
        @Volatile var error: String? = null
    )

    private val jobs = ConcurrentHashMap<String, DownloadJobState>()
    private val sizeRegex = Regex("""of\s+~?\s*([\d.]+)\s*(GiB|MiB|KiB|GB|MB|KB|B)""")
    private val speedRegex = Regex("""at\s+([\d.]+)\s*(GiB|MiB|KiB|GB|MB|KB|B)/s""")
    private val pctRegex = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""")
    private val genericStems = setOf(
        "", "video", "watch", "playlist", "index", "master", "manifest",
        "stream", "playback", "download", "media", "file", "shorts", "reel"
    )

    fun setCurrentActivity(activity: android.app.Activity) {
        activityRef = java.lang.ref.WeakReference(activity)
    }

    /** Ouvre le navigateur intégré directement sur l'URL exacte demandée. */
    fun openBrowser(target: String) {
        val act = activityRef?.get()
        if (act != null && !act.isFinishing && !act.isDestroyed) {
            act.runOnUiThread {
                val intent = android.content.Intent(act, OpenDmBrowserActivity::class.java).apply {
                    putExtra("url", target)
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                act.startActivity(intent)
            }
        } else {
            val intent = android.content.Intent(appCtx, OpenDmBrowserActivity::class.java).apply {
                putExtra("url", target)
                addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            appCtx.startActivity(intent)
        }
    }

    fun start(context: Context) {
        if (context is android.app.Activity) {
            setCurrentActivity(context)
        }
        if (started) return
        started = true
        appCtx = context.applicationContext

        try {
            val fgIntent = android.content.Intent(appCtx, OpenDmForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(fgIntent)
            } else {
                appCtx.startService(fgIntent)
            }
        } catch (_: Throwable) {
        }

        thread(isDaemon = true, name = "OpenDmMediaInit") {
            try {
                initializeMediaEngineLocked()
            } finally {
                initLatch.countDown()
            }
        }

        thread(isDaemon = true, name = "OpenDmMediaBridge") {
            try {
                val server = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                while (true) {
                    val client = server.accept()
                    thread(isDaemon = true) { handleClient(client) }
                }
            } catch (e: Throwable) {
                e.printStackTrace()
            }
        }
    }

    private fun initializeMediaEngineLocked() {
        synchronized(initLock) {
            if (mediaInitialized) return
            try {
                // youtubedl-android place le binaire dans noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp
                val prefs = appCtx.getSharedPreferences("opendm_bridge", Context.MODE_PRIVATE)
                val ytdlpDir = File(File(appCtx.noBackupFilesDir, "youtubedl-android"), "yt-dlp")
                val ytdlpBin = File(ytdlpDir, "yt-dlp")
                if (prefs.getString("ytdlp_bundle_stamp", null) != YTDLP_BUNDLE_STAMP || !ytdlpBin.exists()) {
                    ytdlpDir.deleteRecursively()
                }
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                if (ytdlpBin.exists() && ytdlpBin.length() > 1_000_000L) {
                    prefs.edit().putString("ytdlp_bundle_stamp", YTDLP_BUNDLE_STAMP).apply()
                    mediaInitError = null
                    mediaInitialized = true
                } else {
                    mediaInitError = "Binaire yt-dlp introuvable après initialisation"
                }
            } catch (e: Throwable) {
                e.printStackTrace()
                mediaInitError = e.message ?: "Échec d'initialisation yt-dlp / FFmpeg"
            }
        }
    }

    private fun ensureMediaReady(job: DownloadJobState? = null) {
        if (!mediaInitialized) {
            job?.statusText = "Initialisation Python / FFmpeg…"
            try {
                initLatch.await(120, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
        }
        if (!mediaInitialized) {
            initializeMediaEngineLocked()
        }
        if (!mediaInitialized) {
            throw IllegalStateException(mediaInitError ?: "Impossible d'initialiser yt-dlp / FFmpeg")
        }
    }

    /** Traite un lien partagé depuis YouTube, TikTok, Instagram ou Chrome (ACTION_SEND) */
    fun handleShareIntent(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: return
        val urlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
        val url = urlRegex.find(sharedText)?.value ?: return

        thread(isDaemon = true) {
            try {
                val conn = java.net.URL("http://127.0.0.1:45678/api/intercept/prompt").openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val body = JSONObject().put("url", url).toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (_: Exception) {
            }
        }
    }

    private fun readHeaderLine(ins: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var b = ins.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) {
                baos.write(b)
            }
            b = ins.read()
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun parseQueryParam(query: String, name: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            if (key == name && idx >= 0) {
                return try {
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                } catch (_: Throwable) {
                    pair.substring(idx + 1)
                }
            }
        }
        return null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val ins = BufferedInputStream(s.getInputStream())
            val requestLine = readHeaderLine(ins) ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val rawTarget = parts.getOrNull(1) ?: "/"
            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")

            var contentLength = 0
            while (true) {
                val line = readHeaderLine(ins) ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method.equals("OPTIONS", ignoreCase = true)) {
                val out = s.getOutputStream()
                val headers = "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Private-Network: true\r\n" +
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Content-Type, Access-Control-Request-Private-Network\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            val bodyJson = if (contentLength > 0) {
                val bodyBytes = ByteArray(contentLength)
                var total = 0
                while (total < contentLength) {
                    val n = ins.read(bodyBytes, total, contentLength - total)
                    if (n <= 0) break
                    total += n
                }
                if (total > 0) {
                    JSONObject(String(bodyBytes, 0, total, Charsets.UTF_8))
                } else {
                    JSONObject()
                }
            } else {
                JSONObject()
            }

            val (status, respBody) = try {
                when (path) {
                    "/probe" -> 200 to handleProbe(bodyJson)
                    "/download/start" -> 200 to startAsyncDownload(bodyJson)
                    "/download/status" -> {
                        val id = parseQueryParam(query, "id") ?: bodyJson.optString("process_id", "")
                        val job = jobs[id]
                        if (job == null) {
                            404 to """{"error":"Unknown download job"}"""
                        } else {
                            200 to jobToJson(job)
                        }
                    }
                    "/download/cancel" -> {
                        val id = bodyJson.optString("process_id", "")
                        if (id.isNotEmpty()) {
                            try {
                                YoutubeDL.getInstance().destroyProcessById(id)
                            } catch (_: Throwable) {
                            }
                            jobs[id]?.status = "canceled"
                        }
                        200 to """{"ok":true}"""
                    }
                    "/download" -> {
                        val id = bodyJson.optString("process_id", UUID.randomUUID().toString())
                        val job = DownloadJobState()
                        jobs[id] = job
                        runDownloadJob(id, bodyJson, job)
                        if (job.status == "completed") {
                            200 to """{"ok":true}"""
                        } else {
                            500 to JSONObject().put("error", job.error ?: "Download failed").toString()
                        }
                    }
                    "/open-browser" -> {
                        val fromBody = bodyJson.optString("url", "")
                        val fromQuery = parseQueryParam(query, "url") ?: ""
                        val target = fromBody.ifEmpty { fromQuery }.ifEmpty { "https://www.youtube.com" }
                        openBrowser(target)
                        200 to """{"ok":true}"""
                    }
                    "/play" -> {
                        val mediaPath = bodyJson.getString("path")
                        val act = activityRef?.get()
                        if (act != null && !act.isFinishing && !act.isDestroyed) {
                            act.runOnUiThread {
                                val intent = android.content.Intent(act, OpenDmPlayerActivity::class.java).apply {
                                    putExtra("path", mediaPath)
                                }
                                act.startActivity(intent)
                            }
                        } else {
                            val intent = android.content.Intent(appCtx, OpenDmPlayerActivity::class.java).apply {
                                putExtra("path", mediaPath)
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            appCtx.startActivity(intent)
                        }
                        200 to """{"ok":true}"""
                    }
                    "/vault/lock" -> {
                        val src = bodyJson.getString("path")
                        val pin = bodyJson.getString("pin")
                        val lockedPath = OpenDmVaultCrypto.lockFile(appCtx, src, pin)
                        200 to JSONObject().put("vault_path", lockedPath).toString()
                    }
                    "/vault/unlock" -> {
                        val vaultPath = bodyJson.getString("vault_path")
                        val pin = bodyJson.getString("pin")
                        val destDir = File(appCtx.filesDir, "Unlocked")
                        val unlockedPath = OpenDmVaultCrypto.unlockFile(vaultPath, destDir, pin)
                        200 to JSONObject().put("path", unlockedPath).toString()
                    }
                    "/export" -> {
                        val src = File(bodyJson.getString("path"))
                        exportToDownloadsMediaStore(src)
                        200 to """{"ok":true}"""
                    }
                    else -> 404 to """{"error":"Not found"}"""
                }
            } catch (e: Exception) {
                500 to JSONObject().put("error", e.message ?: "Unknown error").toString()
            }

            val out = s.getOutputStream()
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            val statusMsg = when (status) {
                200 -> "OK"
                404 -> "Not Found"
                else -> "Internal Server Error"
            }
            val headers = "HTTP/1.1 $status $statusMsg\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Private-Network: true\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type, Access-Control-Request-Private-Network\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun jobToJson(job: DownloadJobState): String {
        val obj = JSONObject()
            .put("status", job.status)
            .put("progress_pct", job.progressPct.toDouble())
            .put("downloaded_bytes", job.downloadedBytes)
            .put("speed_bps", job.speedBps)
        job.statusText?.let { obj.put("status_text", it) }
        job.totalBytes?.let { obj.put("total_bytes", it) }
        job.etaSeconds?.let { obj.put("eta_seconds", it) }
        job.title?.let { obj.put("title", it) }
        job.finalPath?.let { obj.put("final_path", it) }
        job.error?.let { obj.put("error", it) }
        return obj.toString()
    }

    private fun normalizeFormatSelector(raw: String): String {
        return when (raw.trim()) {
            "", "bestvideo+bestaudio/best" -> "bv*+ba/b"
            "bestvideo[height<=1080]+bestaudio/best[height<=1080]" -> "bv*[height<=1080]+ba/b[height<=1080]/b"
            "bestvideo[height<=720]+bestaudio/best[height<=720]" -> "bv*[height<=720]+ba/b[height<=720]/b"
            "bestvideo[height<=480]+bestaudio/best[height<=480]" -> "bv*[height<=480]+ba/b[height<=480]/b"
            "bestaudio/best" -> "ba/b"
            else -> raw.trim()
        }
    }

    private fun parseSizeToBytes(numStr: String, unit: String): Long? {
        val value = numStr.toDoubleOrNull() ?: return null
        val mult = when (unit) {
            "GiB" -> 1024.0 * 1024.0 * 1024.0
            "MiB" -> 1024.0 * 1024.0
            "KiB" -> 1024.0
            "GB" -> 1_000_000_000.0
            "MB" -> 1_000_000.0
            "KB" -> 1_000.0
            "B" -> 1.0
            else -> return null
        }
        return (value * mult).toLong()
    }

    private fun sanitizeFileStem(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[/\\:*?"<>|\x00-\x1F]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.')
            .take(120)
            .trim()
        return cleaned
    }

    private fun isGenericStem(stem: String): Boolean =
        genericStems.contains(stem.trim().lowercase())

    private fun normalizeTargetUrl(raw: String): String {
        val trimmed = raw.trim()
        return trimmed.replace(Regex("""^(https?://)m\.youtube\.com(?=/|$)""", RegexOption.IGNORE_CASE), "$1www.youtube.com")
    }

    private fun hostOf(urlStr: String): String {
        return try {
            val uri = URI(urlStr)
            (uri.host ?: URL(urlStr).host ?: "").lowercase()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isYoutubeHost(host: String): Boolean {
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host.endsWith(".youtu.be") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
    }

    private fun extractorCookieDomain(host: String): String? {
        return when {
            isYoutubeHost(host) -> ".youtube.com"
            host == "tiktok.com" || host.endsWith(".tiktok.com") -> ".tiktok.com"
            host == "instagram.com" || host.endsWith(".instagram.com") -> ".instagram.com"
            host == "facebook.com" || host.endsWith(".facebook.com") || host == "fb.watch" -> ".facebook.com"
            host == "x.com" || host.endsWith(".x.com") -> ".x.com"
            host == "twitter.com" || host.endsWith(".twitter.com") -> ".twitter.com"
            host == "vimeo.com" || host.endsWith(".vimeo.com") -> ".vimeo.com"
            host == "dailymotion.com" || host.endsWith(".dailymotion.com") || host == "dai.ly" -> ".dailymotion.com"
            host == "twitch.tv" || host.endsWith(".twitch.tv") -> ".twitch.tv"
            host == "reddit.com" || host.endsWith(".reddit.com") -> ".reddit.com"
            host == "soundcloud.com" || host.endsWith(".soundcloud.com") -> ".soundcloud.com"
            host == "bilibili.com" || host.endsWith(".bilibili.com") -> ".bilibili.com"
            else -> null
        }
    }

    private fun hasYoutubeAuthCookies(cookies: String): Boolean {
        return cookies.contains("LOGIN_INFO=") &&
            (cookies.contains("SAPISID=") ||
                cookies.contains("__Secure-1PSAPISID=") ||
                cookies.contains("__Secure-3PSAPISID="))
    }

    private fun resolveCookies(url: String, passedCookies: String): String {
        if (passedCookies.isNotBlank()) return passedCookies.trim()
        return try {
            val cm = android.webkit.CookieManager.getInstance()
            val host = hostOf(url)
            val direct = cm.getCookie(url)
            if (!direct.isNullOrBlank()) {
                direct.trim()
            } else if (isYoutubeHost(host)) {
                cm.getCookie("https://www.youtube.com")?.trim() ?: ""
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun writeNetscapeCookieFile(
        cookiesHeader: String,
        domain: String,
        tag: String,
        includeSubdomains: Boolean = domain.startsWith(".")
    ): File? {
        if (cookiesHeader.isBlank() || domain.isBlank()) return null
        val subFlag = if (includeSubdomains) "TRUE" else "FALSE"
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        var count = 0
        for (part in cookiesHeader.split(";")) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (name.isEmpty() ||
                name.contains('\t') || name.contains('\n') || name.contains('\r') ||
                value.contains('\t') || value.contains('\n') || value.contains('\r')
            ) {
                continue
            }
            sb.append(domain).append('\t')
                .append(subFlag).append('\t')
                .append("/\tTRUE\t0\t")
                .append(name).append('\t')
                .append(value).append('\n')
            count++
        }
        if (count == 0) return null
        val safeTag = tag.replace(Regex("""[^a-zA-Z0-9_-]"""), "_")
        val file = File(appCtx.cacheDir, "opendm_cookies_$safeTag.txt")
        file.writeText(sb.toString(), Charsets.UTF_8)
        return file
    }

    private fun applyRequestContext(
        req: YoutubeDLRequest,
        url: String,
        referrer: String,
        userAgent: String,
        rawCookies: String,
        tag: String
    ): File? {
        val host = hostOf(url)
        val cookies = resolveCookies(url, rawCookies)
        val extDomain = extractorCookieDomain(host)

        return when {
            isYoutubeHost(host) -> {
                // Ne pas injecter --user-agent ni --referer sur YouTube (yt-dlp utilise ses clients dédiés)
                if (cookies.isNotEmpty() && hasYoutubeAuthCookies(cookies)) {
                    writeNetscapeCookieFile(cookies, ".youtube.com", tag, true)?.also {
                        req.addOption("--cookies", it.absolutePath)
                    }
                } else {
                    null
                }
            }
            extDomain != null -> {
                if (referrer.isNotEmpty()) req.addOption("--referer", referrer)
                if (cookies.isNotEmpty()) {
                    writeNetscapeCookieFile(cookies, extDomain, tag, true)?.also {
                        req.addOption("--cookies", it.absolutePath)
                    }
                } else {
                    null
                }
            }
            else -> {
                if (referrer.isNotEmpty()) req.addOption("--referer", referrer)
                if (userAgent.isNotEmpty()) req.addOption("--user-agent", userAgent)
                if (cookies.isNotEmpty() && host.isNotEmpty()) {
                    writeNetscapeCookieFile(cookies, host, tag, false)?.also {
                        req.addOption("--cookies", it.absolutePath)
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun parseMetricNumber(raw: String?): Double? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s == "NA" || s == "None" || s == "Unknown") return null
        return s.toDoubleOrNull()
    }

    private fun handleProbe(req: JSONObject): String {
        ensureMediaReady()
        val url = normalizeTargetUrl(req.getString("url"))
        val referrer = req.optString("referrer", "")
        val userAgent = req.optString("user_agent", "")
        val cookies = req.optString("cookies", "")

        var cookieFile: File? = null
        try {
            val probeReq = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--socket-timeout", "15")
            }
            cookieFile = applyRequestContext(
                probeReq,
                url,
                referrer,
                userAgent,
                cookies,
                "probe_${UUID.randomUUID()}"
            )
            val info = YoutubeDL.getInstance().getInfo(probeReq)

            val formatsArr = JSONArray()
            info.formats?.forEach { f ->
                formatsArr.put(
                    JSONObject()
                        .put("format_id", f.formatId ?: "")
                        .put("ext", f.ext ?: "mp4")
                        .put("width", f.width)
                        .put("height", f.height)
                        .put("fps", f.fps)
                        .put("vcodec", f.vcodec ?: "none")
                        .put("acodec", f.acodec ?: "none")
                        .put("filesize", f.fileSize)
                )
            }

            return JSONObject()
                .put("title", info.title ?: "video")
                .put("ext", info.ext ?: "mp4")
                .put("thumbnail", info.thumbnail)
                .put("duration", info.duration)
                .put("formats", formatsArr)
                .toString()
        } finally {
            cookieFile?.delete()
        }
    }

    private fun startAsyncDownload(req: JSONObject): String {
        val processId = req.optString("process_id", "").ifEmpty { UUID.randomUUID().toString() }
        val job = DownloadJobState()
        jobs[processId] = job
        thread(isDaemon = true, name = "OpenDmDl-$processId") {
            runDownloadJob(processId, req, job)
        }
        return JSONObject()
            .put("ok", true)
            .put("process_id", processId)
            .toString()
    }

    private fun runDownloadJob(processId: String, req: JSONObject, job: DownloadJobState) {
        var cookieFile: File? = null
        val errorLines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val recentLines = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            ensureMediaReady(job)
            job.statusText = "Connexion à la source vidéo…"
            val normalizedUrl = normalizeTargetUrl(req.getString("url"))
            val outputPath = req.getString("output_path")
            val formatId = req.optString("format_id", "bestvideo+bestaudio/best")
            val container = req.optString("target_container", "")
            val referrer = req.optString("referrer", "")
            val userAgent = req.optString("user_agent", "")
            val cookies = req.optString("cookies", "")
            val subtitles = req.optBoolean("download_subtitles", false)

            var outFile = File(outputPath)
            outFile.parentFile?.mkdirs()

            val extFromPath = outFile.extension.lowercase()
            val baseNoExt = if (extFromPath.isNotEmpty()) {
                outputPath.dropLast(extFromPath.length + 1)
            } else {
                outputPath
            }
            val effContainer = container.lowercase().ifEmpty { extFromPath.ifEmpty { "mp4" } }

            val dlReq = YoutubeDLRequest(normalizedUrl)
            dlReq.addOption("-f", normalizeFormatSelector(formatId))
            dlReq.addOption("-o", "$baseNoExt.%(ext)s")
            dlReq.addOption("--progress")
            dlReq.addOption("--newline")
            dlReq.addOption("--progress-delta", "0.4")
            dlReq.addOption(
                "--progress-template",
                "download:OPENDM_PROG:%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress._percent)s|%(progress.fragment_index)s|%(progress.fragment_count)s"
            )
            dlReq.addOption("--no-playlist")
            dlReq.addOption("--no-simulate")
            dlReq.addOption("--socket-timeout", "15")
            dlReq.addOption("--retries", "3")
            dlReq.addOption("--fragment-retries", "3")
            dlReq.addOption("--concurrent-fragments", "4")
            dlReq.addOption("--print", "before_dl:OPENDM_TITLE:%(title)s")

            cookieFile = applyRequestContext(dlReq, normalizedUrl, referrer, userAgent, cookies, processId)

            if (subtitles) {
                dlReq.addOption("--write-subs")
                dlReq.addOption("--sub-langs", "all")
                dlReq.addOption("--embed-subs")
            }

            if (effContainer in listOf("mp3", "m4a", "opus", "flac")) {
                dlReq.addOption("-x")
                dlReq.addOption("--audio-format", effContainer)
            } else {
                val mergeFmt = if (effContainer in listOf("mp4", "mkv", "webm")) effContainer else "mp4"
                dlReq.addOption("--merge-output-format", mergeFmt)
            }

            var streamCount = 0
            var completedStreamsBytes = 0L
            var currentStreamMaxBytes = 0L

            YoutubeDL.getInstance().execute(dlReq, processId, true) { progress, eta, line ->
                val txt = line ?: ""
                for (sub in txt.split('\r', '\n')) {
                    val s = sub.trim()
                    if (s.isEmpty()) continue

                    if (s.startsWith("ERROR:")) {
                        errorLines.add(s)
                        continue
                    }

                    if (!s.startsWith("OPENDM_PROG:") && !s.startsWith("OPENDM_TITLE:")) {
                        if (recentLines.size >= 12) recentLines.removeAt(0)
                        recentLines.add(s)
                    }

                    if (s.startsWith("WARNING:") && s.contains("Retrying", ignoreCase = true)) {
                        job.statusText = "Nouvelle tentative réseau…"
                    } else if (job.downloadedBytes == 0L) {
                        when {
                            s.contains("Downloading webpage") ->
                                job.statusText = "Ouverture de la page vidéo…"
                            s.contains("Downloading player") || s.contains("Solving JS") || s.contains("[jsc]") ->
                                job.statusText = "Déchiffrement du lecteur vidéo…"
                            s.contains("API JSON") ->
                                job.statusText = "Récupération des flux vidéo…"
                            s.contains("m3u8", ignoreCase = true) || s.contains("MPD") ->
                                job.statusText = "Lecture du flux streaming…"
                        }
                    }

                    if (s.startsWith("OPENDM_TITLE:")) {
                        val t = s.removePrefix("OPENDM_TITLE:").trim()
                        if (t.isNotEmpty() && t != "NA") {
                            job.title = t
                        }
                        if (job.downloadedBytes == 0L) {
                            job.statusText = "Démarrage du flux média…"
                        }
                        continue
                    }

                    if (s.startsWith("[download] Destination:")) {
                        streamCount++
                        if (streamCount > 1) {
                            completedStreamsBytes += currentStreamMaxBytes
                            currentStreamMaxBytes = 0L
                            job.statusText = "Téléchargement de la piste audio…"
                        }
                        continue
                    }

                    if (s.startsWith("OPENDM_PROG:")) {
                        val cols = s.removePrefix("OPENDM_PROG:").split("|")
                        val dlBytes = parseMetricNumber(cols.getOrNull(0))?.toLong()
                        val totalBytes = parseMetricNumber(cols.getOrNull(1))?.toLong()
                        val totalEst = parseMetricNumber(cols.getOrNull(2))?.toLong()
                        val speed = parseMetricNumber(cols.getOrNull(3))?.toLong()
                        val etaVal = parseMetricNumber(cols.getOrNull(4))?.toLong()
                        val pctVal = parseMetricNumber(cols.getOrNull(5))?.toFloat()
                        val fragIdx = parseMetricNumber(cols.getOrNull(6))?.toLong()
                        val fragCnt = parseMetricNumber(cols.getOrNull(7))?.toLong()

                        if (dlBytes != null && dlBytes > currentStreamMaxBytes) {
                            currentStreamMaxBytes = dlBytes
                        }
                        val totalDl = completedStreamsBytes + (dlBytes ?: currentStreamMaxBytes)
                        if (totalDl > 0L) {
                            job.downloadedBytes = totalDl
                        }

                        val curTotal = totalBytes ?: totalEst
                        if (curTotal != null && curTotal > 0L) {
                            job.totalBytes = completedStreamsBytes + curTotal
                        }
                        if (speed != null && speed >= 0L) {
                            job.speedBps = speed
                        }
                        if (etaVal != null && etaVal >= 0L) {
                            job.etaSeconds = etaVal
                        }

                        val computedPct = when {
                            pctVal != null -> pctVal
                            dlBytes != null && curTotal != null && curTotal > 0L ->
                                ((dlBytes.toDouble() / curTotal.toDouble()) * 100.0).toFloat()
                            fragIdx != null && fragCnt != null && fragCnt > 0L ->
                                ((fragIdx.toDouble() / fragCnt.toDouble()) * 100.0).toFloat()
                            else -> null
                        }
                        if (computedPct != null) {
                            job.progressPct = computedPct.coerceIn(0f, 100f)
                        }
                        if (streamCount <= 1 && job.downloadedBytes > 0L) {
                            job.statusText = null
                        }
                        continue
                    }

                    if (s.contains("[Merger]") || s.contains("[ExtractAudio]") || s.contains("[Fixup")) {
                        job.status = "muxing"
                        job.statusText = "Assemblage audio/vidéo FFmpeg…"
                        if (job.progressPct < 99f) job.progressPct = 99f
                        job.speedBps = 0L
                    }

                    sizeRegex.find(s)?.let { m ->
                        parseSizeToBytes(m.groupValues[1], m.groupValues[2])?.let { tot ->
                            job.totalBytes = completedStreamsBytes + tot
                        }
                    }
                    speedRegex.find(s)?.let { m ->
                        parseSizeToBytes(m.groupValues[1], m.groupValues[2])?.let { spd ->
                            job.speedBps = spd
                        }
                    }
                    if (progress < 0f) {
                        pctRegex.find(s)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { p ->
                            job.progressPct = p.coerceIn(0f, 100f)
                        }
                    }
                }
                if (progress >= 0f && job.progressPct == 0f) {
                    job.progressPct = progress.coerceIn(0f, 100f)
                }
                if (eta >= 0L && job.etaSeconds == null) {
                    job.etaSeconds = eta
                }
            }

            if (!outFile.exists()) {
                val prefix = outFile.nameWithoutExtension + "."
                val candidate = outFile.parentFile?.listFiles()?.firstOrNull { f ->
                    f.isFile &&
                        f.name.startsWith(prefix) &&
                        !f.name.endsWith(".part") &&
                        !f.name.endsWith(".ytdl")
                }
                if (candidate != null && candidate.renameTo(outFile)) {
                    // renamed to expected outFile
                } else if (candidate != null) {
                    outFile = candidate
                }
            }

            var finalFile = outFile
            val resolvedTitle = job.title?.trim()
            if (outFile.exists() && !resolvedTitle.isNullOrBlank() && isGenericStem(outFile.nameWithoutExtension)) {
                val stem = sanitizeFileStem(resolvedTitle)
                if (stem.isNotEmpty()) {
                    val ext = outFile.extension.ifEmpty { effContainer }
                    var dest = File(outFile.parentFile, "$stem.$ext")
                    var counter = 1
                    while (dest.exists() && dest.absolutePath != outFile.absolutePath) {
                        dest = File(outFile.parentFile, "${stem}_$counter.$ext")
                        counter++
                    }
                    if (outFile.renameTo(dest)) {
                        finalFile = dest
                    }
                }
            }

            if (!finalFile.exists() || finalFile.length() == 0L) {
                throw IllegalStateException(errorLines.lastOrNull() ?: "Aucun fichier média généré")
            }

            exportToDownloadsMediaStore(finalFile)
            val len = finalFile.length()
            job.finalPath = finalFile.absolutePath
            job.downloadedBytes = len
            job.totalBytes = len
            job.progressPct = 100f
            job.speedBps = 0L
            job.etaSeconds = 0L
            job.statusText = null
            job.status = "completed"
        } catch (_: YoutubeDL.CanceledException) {
            job.status = "canceled"
        } catch (_: InterruptedException) {
            job.status = "canceled"
        } catch (e: Throwable) {
            val captured = errorLines.lastOrNull()?.trim()
            val tail = recentLines.takeLast(3).joinToString(" | ").trim()
            val rawMsg = when {
                !captured.isNullOrEmpty() -> captured
                !e.message.isNullOrBlank() -> e.message!!
                tail.isNotEmpty() -> tail
                else -> ""
            }
            val concise = rawMsg.lines()
                .lastOrNull { it.trim().startsWith("ERROR:") }
                ?.trim()
                ?: rawMsg.trim().take(240)
            val friendly = if (
                concise.contains("Sign in to confirm", ignoreCase = true) ||
                concise.contains("not a bot", ignoreCase = true) ||
                concise.contains("LOGIN_REQUIRED", ignoreCase = true)
            ) {
                "YouTube demande une session connectée : ouvrez YouTube dans le navigateur intégré OpenDM, connectez-vous puis réessayez."
            } else {
                concise.ifEmpty { "Erreur yt-dlp" }
            }
            job.error = friendly
            job.statusText = null
            job.status = "failed"
        } finally {
            try {
                cookieFile?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun inferMimeType(file: File): String {
        return when (file.extension.lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "apk" -> "application/vnd.android.package-archive"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun exportToDownloadsMediaStore(outFile: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && outFile.exists() && outFile.length() > 0) {
                val resolver = appCtx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, outFile.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, inferMimeType(outFile))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OpenDM")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(outFile).use { input ->
                        input.copyTo(out)
                    }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
        } catch (_: Throwable) {
        }
    }
}
