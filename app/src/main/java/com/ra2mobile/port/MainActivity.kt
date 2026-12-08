package com.ra2mobile.port

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ra2mobile.port.update.AppUpdater

/**
 * Menú Principal nativo usando el fondo (mainmenubg.png), botones y audio (button.wav)
 * reales extraídos de Mental Omega.
 */
class MainActivity : Activity() {

    private var selectedFaction = "allies"
    private var soundPool: SoundPool? = null
    private var clickSoundId: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Cargar sonido real de botón desde assets/ra2/audio/button.wav
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder().setMaxStreams(4).setAudioAttributes(attrs).build()
        try {
            assets.openFd("ra2/audio/button.wav").use { afd ->
                clickSoundId = soundPool?.load(afd, 1) ?: 0
            }
        } catch (_: Exception) {
            // Audio opcional si está comprimido en APK
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // Fondo real del menú principal de Mental Omega
        val bgView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            try {
                assets.open("ra2/ui/mainmenubg.png").use {
                    setImageBitmap(BitmapFactory.decodeStream(it))
                }
            } catch (_: Exception) {}
        }
        root.addView(
            bgView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Panel lateral derecho con controles estilo RA2
        val menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(36, 36, 36, 36)
            setBackgroundColor(Color.argb(185, 10, 14, 24))
        }

        val titleView = TextView(this).apply {
            text = "RED ALERT 2\nMENTAL OMEGA MOBILE"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(255, 210, 70))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }
        menuPanel.addView(titleView)

        val factionLabel = TextView(this).apply {
            text = "FACCIÓN: ALIADOS (AZUL)"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(120, 185, 255))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 14)
        }
        menuPanel.addView(factionLabel)

        val factionBtn = Button(this).apply {
            text = "CAMBIAR FACCIÓN"
            setBackgroundColor(Color.rgb(35, 55, 95))
            setTextColor(Color.WHITE)
            setOnClickListener {
                playClick()
                if (selectedFaction == "allies") {
                    selectedFaction = "soviet"
                    factionLabel.text = "FACCIÓN: SOVIÉTICOS (ROJO)"
                    factionLabel.setTextColor(Color.rgb(255, 110, 110))
                    setBackgroundColor(Color.rgb(110, 30, 30))
                } else {
                    selectedFaction = "allies"
                    factionLabel.text = "FACCIÓN: ALIADOS (AZUL)"
                    factionLabel.setTextColor(Color.rgb(120, 185, 255))
                    setBackgroundColor(Color.rgb(35, 55, 95))
                }
            }
        }
        menuPanel.addView(factionBtn, LinearLayout.LayoutParams(340, 110).apply {
            bottomMargin = 20
        })

        val skirmishBtn = Button(this).apply {
            text = "▶  INICIAR ESCARAMUZA"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.rgb(190, 140, 20))
            setTextColor(Color.BLACK)
            setOnClickListener {
                playClick()
                val intent = Intent(this@MainActivity, GameActivity::class.java)
                intent.putExtra("faction", selectedFaction)
                startActivity(intent)
            }
        }
        menuPanel.addView(skirmishBtn, LinearLayout.LayoutParams(340, 120).apply {
            bottomMargin = 16
        })

        val updateStatusView = TextView(this).apply {
            text = "Versión v${AppUpdater.getCurrentVersion(this@MainActivity)}"
            textSize = 12f
            setTextColor(Color.rgb(190, 205, 225))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 10)
        }

        val updateBtn = Button(this).apply {
            text = "↻  BUSCAR ACTUALIZACIÓN"
            textSize = 13f
            setBackgroundColor(Color.rgb(30, 85, 65))
            setTextColor(Color.WHITE)
            setOnClickListener {
                playClick()
                AppUpdater.checkForUpdate(this@MainActivity) { status ->
                    updateStatusView.text = status
                }
            }
        }
        menuPanel.addView(updateBtn, LinearLayout.LayoutParams(340, 96).apply {
            bottomMargin = 10
        })
        menuPanel.addView(updateStatusView)

        val exitBtn = Button(this).apply {
            text = "SALIR"
            setBackgroundColor(Color.rgb(45, 45, 55))
            setTextColor(Color.LTGRAY)
            setOnClickListener {
                playClick()
                finish()
            }
        }
        menuPanel.addView(exitBtn, LinearLayout.LayoutParams(340, 90))

        val panelLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply {
            rightMargin = 48
        }
        root.addView(menuPanel, panelLp)

        setContentView(root)
        hideSystemUi()
    }

    private fun playClick() {
        if (clickSoundId != 0) {
            soundPool?.play(clickSoundId, 0.8f, 0.8f, 1, 0, 1.0f)
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onDestroy() {
        super.onDestroy()
        soundPool?.release()
        soundPool = null
    }
}

