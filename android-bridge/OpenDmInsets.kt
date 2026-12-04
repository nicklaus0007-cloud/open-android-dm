package org.opendm.app

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Adapte automatiquement le contenu à l'écran du téléphone :
 * - évite le chevauchement avec la barre d'état (heure, réseau, batterie),
 *   l'encoche (notch / caméra) et la barre de navigation ;
 * - remonte le contenu au-dessus du clavier.
 *
 * Nécessaire car Android 15 (targetSdk 35) impose l'affichage bord-à-bord et
 * la WebView ne renvoie pas toujours env(safe-area-inset-*) correctement.
 */
object OpenDmInsets {
    fun apply(activity: Activity, bgColor: Int = 0xFF12151C.toInt(), targetView: View? = null) {
        try {
            val window = activity.window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.decorView.setBackgroundColor(bgColor)
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = bgColor
                window.navigationBarColor = bgColor
            }
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }

            val view: View = targetView ?: activity.findViewById(android.R.id.content) ?: return
            ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                WindowInsetsCompat.CONSUMED
            }
            if (view.isAttachedToWindow) {
                ViewCompat.requestApplyInsets(view)
            } else {
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        ViewCompat.requestApplyInsets(v)
                    }

                    override fun onViewDetachedFromWindow(v: View) {}
                })
            }
            view.post { ViewCompat.requestApplyInsets(view) }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }

    fun requestNotificationsIfNeeded(activity: Activity) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val perm = android.Manifest.permission.POST_NOTIFICATIONS
                if (activity.checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(arrayOf(perm), 4567)
                }
            }
        } catch (_: Throwable) {
        }
    }
}
