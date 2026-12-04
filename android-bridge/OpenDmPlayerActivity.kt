package org.opendm.app

import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * Lecteur vidéo & audio intégré (Media3 / ExoPlayer) pour lire les fichiers
 * téléchargés (.mp4, .mkv, .mp3, .m4a) directement sans quitter Open Android DM.
 */
class OpenDmPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val playerView = PlayerView(this)
        setContentView(playerView)
        OpenDmInsets.apply(this, 0xFF000000.toInt(), playerView)

        val filePath = intent.getStringExtra("path") ?: run {
            finish()
            return
        }

        val uri = if (filePath.startsWith("http")) {
            Uri.parse(filePath)
        } else {
            Uri.fromFile(File(filePath))
        }

        player = ExoPlayer.Builder(this).build().also { exo ->
            playerView.player = exo
            exo.setMediaItem(MediaItem.fromUri(uri))
            exo.prepare()
            exo.playWhenReady = true
        }
    }

    override fun onStop() {
        super.onStop()
        player?.release()
        player = null
    }
}
