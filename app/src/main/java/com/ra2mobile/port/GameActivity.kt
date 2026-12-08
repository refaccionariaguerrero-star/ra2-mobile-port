package com.ra2mobile.port

import android.app.Activity
import android.os.Bundle
import android.view.View
import com.ra2mobile.port.data.GameCatalog
import com.ra2mobile.port.engine.GameView

/**
 * Actividad de partida Skirmish: aloja el motor isométrico táctil (GameView).
 */
class GameActivity : Activity() {

    private lateinit var gameView: GameView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val playerFaction = intent.getStringExtra("faction") ?: "allies"
        val catalog = GameCatalog.load(this)
        gameView = GameView(this, catalog, playerFaction) {
            runOnUiThread { finish() }
        }
        setContentView(gameView)
        hideSystemUi()
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        gameView.resumeLoop()
    }

    override fun onPause() {
        super.onPause()
        gameView.pauseLoop()
    }

    override fun onDestroy() {
        super.onDestroy()
        gameView.releaseAudio()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }
}

