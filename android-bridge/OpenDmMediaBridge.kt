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
    private const val YTDLP_BUNDLE_STAMP = "0.18.1-2026-v2"

    @Volatile
    private var started = false
    @Volatile
    private var mediaInitialized = false
    private val initLatch = CountDownLatch(1)
    private lateinit var appCtx: Context
    @Volatile
    private var activityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    class DownloadJobState(
        @Volatile var status: String = "running",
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
                // Force le remplacement d'un ancien yt-dlp mis en cache lors d'une mise à jour d'APK
                val prefs = appCtx.getSharedPreferences("opendm_bridge", Context.MODE_PRIVATE)
                if (prefs.getString("ytdlp_bundle_stamp", null) != YTDLP_BUNDLE_STAMP) {
                    val staleBin = File(File(appCtx.noBackupFilesDir, "youtubedl-android"), "yt-dlp")
                    if (staleBin.exists()) {
                        staleBin.delete()
                    }
                }
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                prefs.edit().putString("ytdlp_bundle_stamp", YTDLP_BUNDLE_STAMP).apply()
                mediaInitialized = true
            } catch (e: Throwable) {
                e.printStackTrace()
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

    private fun ensureMediaReady() {
        try {
            initLatch.await(30, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        if (!mediaInitialized) {
            synchronized(this) {
                if (!mediaInitialized) {
                    try {
                        YoutubeDL.getInstance().init(appCtx)
                        FFmpeg.getInstance().init(appCtx)
                        mediaInitialized = true
                    } catch (e: Throwable) {
                        e.printStackTrace()
                    }
                }
            }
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

    private fun handleProbe(req: JSONObject): String {
        ensureMediaReady()
        val url = req.getString("url")
        val referrer = req.optString("referrer", "")
        val userAgent = req.optString("user_agent", "")
        val cookies = req.optString("cookies", "")

        val probeReq = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--socket-timeout", "20")
            if (referrer.isNotEmpty()) addOption("--referer", referrer)
            if (userAgent.isNotEmpty()) addOption("--user-agent", userAgent)
            if (cookies.isNotEmpty()) addOption("--add-header", "Cookie:$cookies")
        }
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
        try {
            ensureMediaReady()
            val url = req.getString("url")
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

            val dlReq = YoutubeDLRequest(url)
            dlReq.addOption("-f", normalizeFormatSelector(formatId))
            dlReq.addOption("-o", "$baseNoExt.%(ext)s")
            dlReq.addOption("--newline")
            dlReq.addOption("--no-playlist")
            dlReq.addOption("--no-simulate")
            dlReq.addOption("--print", "before_dl:OPENDM_TITLE:%(title)s")

            if (referrer.isNotEmpty()) dlReq.addOption("--referer", referrer)
            if (userAgent.isNotEmpty()) dlReq.addOption("--user-agent", userAgent)
            if (cookies.isNotEmpty()) dlReq.addOption("--add-header", "Cookie:$cookies")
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

            YoutubeDL.getInstance().execute(dlReq, processId) { progress, eta, line ->
                val txt = line ?: ""
                for (sub in txt.split('\r', '\n')) {
                    val s = sub.trim()
                    if (s.isEmpty()) continue
                    if (s.startsWith("OPENDM_TITLE:")) {
                        val t = s.removePrefix("OPENDM_TITLE:").trim()
                        if (t.isNotEmpty() && t != "NA") {
                            job.title = t
                        }
                    }
                    if (s.contains("[Merger]") || s.contains("[ExtractAudio]") || s.contains("[Fixup")) {
                        job.status = "muxing"
                        if (job.progressPct < 99f) job.progressPct = 99f
                        job.speedBps = 0L
                    }
                    sizeRegex.find(s)?.let { m ->
                        parseSizeToBytes(m.groupValues[1], m.groupValues[2])?.let { tot ->
                            job.totalBytes = tot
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
                if (progress >= 0f) {
                    job.progressPct = progress.coerceIn(0f, 100f)
                }
                if (eta >= 0L) {
                    job.etaSeconds = eta
                }
                val tot = job.totalBytes
                job.downloadedBytes = if (tot != null && tot > 0L && job.progressPct > 0f) {
                    (tot.toDouble() * (job.progressPct / 100.0)).toLong()
                } else {
                    val prefix = outFile.nameWithoutExtension + "."
                    outFile.parentFile?.listFiles()?.filter {
                        it.isFile && it.name.startsWith(prefix)
                    }?.sumOf { it.length() } ?: 0L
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

            exportToDownloadsMediaStore(finalFile)
            val len = if (finalFile.exists()) finalFile.length() else 0L
            job.finalPath = finalFile.absolutePath
            job.downloadedBytes = len
            job.totalBytes = len
            job.progressPct = 100f
            job.speedBps = 0L
            job.etaSeconds = 0L
            job.status = "completed"
        } catch (_: YoutubeDL.CanceledException) {
            job.status = "canceled"
        } catch (_: InterruptedException) {
            job.status = "canceled"
        } catch (e: Throwable) {
            val rawMsg = e.message ?: "Erreur yt-dlp"
            val concise = rawMsg.lines()
                .lastOrNull { it.trim().startsWith("ERROR:") }
                ?.trim()
                ?: rawMsg.trim().take(240)
            job.error = concise.ifEmpty { "Erreur yt-dlp" }
            job.status = "failed"
        }
    }

    private fun exportToDownloadsMediaStore(outFile: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && outFile.exists() && outFile.length() > 0) {
                val resolver = appCtx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, outFile.name)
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
