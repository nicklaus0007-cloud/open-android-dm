package org.opendm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Service de premier plan (Foreground Service) :
 * 1. Empêche Android de tuer les téléchargements en arrière-plan.
 * 2. Affiche la notification de progression en temps réel.
 * 3. Applique le mode Wi-Fi uniquement et la pause automatique si batterie < 15 %.
 */
class OpenDmForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "opendm_downloads"
        private const val NOTIF_ID = 45678
    }

    @Volatile
    private var running = true

    override fun onCreate() {
        super.onCreate()
        try {
            createNotificationChannel()
            val notif = buildNotification("Open Android DM actif", "En attente de téléchargements", 0, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            running = false
            stopSelf()
            return
        }

        thread(isDaemon = true, name = "OpenDmFgMonitor") {
            while (running) {
                try {
                    checkPoliciesAndNotify()
                } catch (_: Throwable) {
                }
                Thread.sleep(2000)
            }
        }
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun checkPoliciesAndNotify() {
        val cfgJson = httpGet("http://127.0.0.1:45678/api/config") ?: return
        val cfg = JSONObject(cfgJson)
        val wifiOnly = cfg.optBoolean("wifi_only", false)
        val batteryPause = cfg.optBoolean("battery_saver_pause", true)

        if (wifiOnly && !isOnWifi()) {
            httpPost("http://127.0.0.1:45678/api/downloads/pause-all")
            updateNotif("En pause (Wi-Fi requis)", "Connexion Wi-Fi perdue", 0, false)
            return
        }

        if (batteryPause && getBatteryLevel() in 1..14) {
            httpPost("http://127.0.0.1:45678/api/downloads/pause-all")
            updateNotif("En pause (Économie batterie)", "Batterie inférieure à 15 %", 0, false)
            return
        }

        val listJson = httpGet("http://127.0.0.1:45678/api/downloads") ?: return
        val arr = JSONArray(listJson)
        val activeStages = setOf(
            "initializing",
            "queued",
            "detecting_content",
            "downloading_file",
            "processing_stream",
            "assembling_and_muxing",
            "post_processing"
        )
        var activeCount = 0
        var firstTitle = ""
        var firstStage = ""
        var firstPct = 0

        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val stage = item.optString("stage", "")
            if (activeStages.contains(stage)) {
                activeCount++
                if (firstTitle.isEmpty()) {
                    firstTitle = item.optString("filename", "Téléchargement")
                    firstStage = stage
                    val pctFromField = item.optDouble("progress_pct", -1.0)
                    val total = item.optLong("total_bytes", 0L)
                    val dl = item.optLong("downloaded_bytes", 0L)
                    firstPct = if (!pctFromField.isNaN() && pctFromField >= 0.0) {
                        pctFromField.toInt().coerceIn(0, 100)
                    } else if (total > 0) {
                        ((dl * 100) / total).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                }
            }
        }

        if (activeCount > 0) {
            val indeterminate =
                (firstPct == 0 && (firstStage == "detecting_content" || firstStage == "queued" || firstStage == "initializing")) ||
                    firstStage == "assembling_and_muxing"
            val subtitle = when {
                firstStage == "detecting_content" -> "Analyse — $firstTitle"
                firstStage == "assembling_and_muxing" -> "Assemblage — $firstTitle"
                firstPct > 0 -> "$firstPct% — $firstTitle"
                else -> "Démarrage — $firstTitle"
            }
            updateNotif("$activeCount téléchargement(s) en cours", subtitle, firstPct, true, indeterminate)
        } else {
            updateNotif("Open Android DM prêt", "Aucun transfert actif", 0, false, false)
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun getBatteryLevel(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun httpGet(urlStr: String): String? {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 1000
        conn.readTimeout = 1000
        if (conn.responseCode !in 200..299) return null
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun httpPost(urlStr: String) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 1000
        conn.readTimeout = 1000
        conn.responseCode
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Téléchargements OpenDM", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        showBar: Boolean,
        indeterminate: Boolean = false
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (showBar) {
            builder.setProgress(100, progress, indeterminate)
        }
        return builder.build()
    }

    private fun updateNotif(
        title: String,
        text: String,
        progress: Int,
        showBar: Boolean,
        indeterminate: Boolean = false
    ) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(title, text, progress, showBar, indeterminate))
    }
}
