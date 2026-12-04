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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Pont HTTP local (127.0.0.1:45679) pour exposer youtubedl-android + FFmpeg
 * au moteur Rust `opendm-core` sur Android.
 *
 * Dépendances Gradle (app/build.gradle.kts) :
 *   implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
 *   implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
 */
object OpenDmMediaBridge {
    private const val PORT = 45679
    @Volatile
    private var started = false
    @Volatile
    private var mediaInitialized = false
    private val initLatch = CountDownLatch(1)
    private lateinit var appCtx: Context
    @Volatile
    private var activityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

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
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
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
                    "/download" -> 200 to handleDownload(bodyJson)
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

    private fun handleDownload(req: JSONObject): String {
        ensureMediaReady()
        val url = req.getString("url")
        val outputPath = req.getString("output_path")
        val formatId = req.optString("format_id", "bestvideo+bestaudio/best")
        val container = req.optString("target_container", "")
        val referrer = req.optString("referrer", "")
        val userAgent = req.optString("user_agent", "")
        val cookies = req.optString("cookies", "")
        val subtitles = req.optBoolean("download_subtitles", false)

        val outFile = File(outputPath)
        outFile.parentFile?.mkdirs()

        val extFromPath = outFile.extension.lowercase()
        val baseNoExt = if (extFromPath.isNotEmpty()) {
            outputPath.dropLast(extFromPath.length + 1)
        } else {
            outputPath
        }
        val effContainer = container.lowercase().ifEmpty { extFromPath.ifEmpty { "mp4" } }

        val dlReq = YoutubeDLRequest(url)
        dlReq.addOption("-f", formatId.ifEmpty { "bestvideo+bestaudio/best" })
        dlReq.addOption("-o", "$baseNoExt.%(ext)s")
        dlReq.addOption("--no-playlist")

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

        YoutubeDL.getInstance().execute(dlReq, null, null)

        if (!outFile.exists()) {
            val prefix = outFile.nameWithoutExtension + "."
            val candidate = outFile.parentFile?.listFiles()?.firstOrNull { f ->
                f.isFile &&
                    f.name.startsWith(prefix) &&
                    !f.name.endsWith(".part") &&
                    !f.name.endsWith(".ytdl")
            }
            candidate?.renameTo(outFile)
        }

        exportToDownloadsMediaStore(outFile)
        return """{"ok":true}"""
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
