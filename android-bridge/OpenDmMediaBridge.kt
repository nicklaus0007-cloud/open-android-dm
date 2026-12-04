package org.opendm.app

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
    private lateinit var appCtx: Context

    fun start(context: Context) {
        if (started) return
        started = true
        appCtx = context.applicationContext

        try {
            val fgIntent = android.content.Intent(appCtx, OpenDmForegroundService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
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
            } catch (e: Throwable) {
                e.printStackTrace()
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

    /** Traite un lien partagé depuis YouTube, TikTok, Instagram ou Chrome (ACTION_SEND) */
    fun handleShareIntent(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: return
        val urlRegex = Regex("https?://\\S+")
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

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method.equals("OPTIONS", ignoreCase = true)) {
                val out = s.getOutputStream()
                val headers = "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Content-Type\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            val bodyChars = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(bodyChars, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            val bodyJson = if (contentLength > 0) JSONObject(String(bodyChars)) else JSONObject()

            val (status, respBody) = try {
                when (path) {
                    "/probe" -> 200 to handleProbe(bodyJson)
                    "/download" -> 200 to handleDownload(bodyJson)
                    "/open-browser" -> {
                        val target = bodyJson.optString("url", "https://www.youtube.com")
                        val intent = android.content.Intent(appCtx, OpenDmBrowserActivity::class.java).apply {
                            putExtra("url", target)
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appCtx.startActivity(intent)
                        200 to """{"ok":true}"""
                    }
                    "/play" -> {
                        val mediaPath = bodyJson.getString("path")
                        val intent = android.content.Intent(appCtx, OpenDmPlayerActivity::class.java).apply {
                            putExtra("path", mediaPath)
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appCtx.startActivity(intent)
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
                        val destDir = java.io.File(appCtx.filesDir, "Unlocked")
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
            val headers = "HTTP/1.1 $status OK\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun handleProbe(req: JSONObject): String {
        val url = req.getString("url")
        val info = YoutubeDL.getInstance().getInfo(url)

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
        val url = req.getString("url")
        val outputPath = req.getString("output_path")
        val formatId = req.optString("format_id", "bestvideo+bestaudio/best")
        val container = req.optString("target_container", "")
        val referrer = req.optString("referrer", "")
        val userAgent = req.optString("user_agent", "")
        val cookies = req.optString("cookies", "")
        val subtitles = req.optBoolean("download_subtitles", false)

        val dlReq = YoutubeDLRequest(url)
        dlReq.addOption("-f", formatId.ifEmpty { "bestvideo+bestaudio/best" })
        dlReq.addOption("-o", outputPath)
        dlReq.addOption("--no-playlist")

        if (referrer.isNotEmpty()) dlReq.addOption("--referer", referrer)
        if (userAgent.isNotEmpty()) dlReq.addOption("--user-agent", userAgent)
        if (cookies.isNotEmpty()) dlReq.addOption("--add-header", "Cookie:$cookies")
        if (subtitles) {
            dlReq.addOption("--write-subs")
            dlReq.addOption("--sub-langs", "all")
            dlReq.addOption("--embed-subs")
        }

        when (container.lowercase()) {
            "mp3", "m4a", "opus", "flac" -> {
                dlReq.addOption("-x")
                dlReq.addOption("--audio-format", container)
            }
            "mp4", "mkv", "webm" -> {
                dlReq.addOption("--merge-output-format", container)
            }
        }

        YoutubeDL.getInstance().execute(dlReq, null, null)
        return """{"ok":true}"""
    }
}
