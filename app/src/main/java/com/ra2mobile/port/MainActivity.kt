package com.ra2mobile.port

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ra2mobile.port.update.AppUpdater

/**
 * Menú Principal nativo usando el fondo real (mainmenubg.png) y audio (button.wav)
 * extraídos de Mental Omega, con diseño adaptable en dp para cualquier pantalla Android.
 */
class MainActivity : Activity() {

    private var selectedFaction = "allies"
    private var soundPool: SoundPool? = null
    private var clickSoundId: Int = 0
    private var scrollContainerRef: ScrollView? = null

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fillColor: Int, strokeColor: Int = Color.TRANSPARENT, radiusDp: Int = 6): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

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
        } catch (_: Exception) {}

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

        // Panel lateral derecho adaptable en dp
        val menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(Color.argb(215, 12, 16, 26), Color.rgb(90, 105, 130), 8)
        }

        val titleView = TextView(this).apply {
            text = "RED ALERT 2\nMENTAL OMEGA"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(255, 212, 70))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        menuPanel.addView(titleView)

        val factionLabel = TextView(this).apply {
            text = "FACCIÓN: ALIADOS (AZUL)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(120, 190, 255))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        menuPanel.addView(factionLabel)

        val btnWidth = dp(215)

        fun makeBtn(label: String, bgColor: Int, txtColor: Int, bottomDp: Int = 8): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(txtColor)
                background = roundedBg(bgColor, Color.argb(120, 255, 255, 255), 5)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                minHeight = 0
                minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(btnWidth, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(bottomDp)
                }
            }
        }

        val factionBtn = makeBtn("Cambiar Facción", Color.rgb(35, 65, 115), Color.WHITE).apply {
            setOnClickListener {
                playClick()
                if (selectedFaction == "allies") {
                    selectedFaction = "soviet"
                    factionLabel.text = "FACCIÓN: SOVIÉTICOS (ROJO)"
                    factionLabel.setTextColor(Color.rgb(255, 115, 115))
                    background = roundedBg(Color.rgb(125, 32, 32), Color.argb(120, 255, 255, 255), 5)
                } else {
                    selectedFaction = "allies"
                    factionLabel.text = "FACCIÓN: ALIADOS (AZUL)"
                    factionLabel.setTextColor(Color.rgb(120, 190, 255))
                    background = roundedBg(Color.rgb(35, 65, 115), Color.argb(120, 255, 255, 255), 5)
                }
            }
        }
        menuPanel.addView(factionBtn)

        val skirmishBtn = makeBtn("▶ Iniciar Escaramuza", Color.rgb(205, 150, 25), Color.BLACK).apply {
            setOnClickListener {
                playClick()
                val intent = Intent(this@MainActivity, GameActivity::class.java)
                intent.putExtra("faction", selectedFaction)
                startActivity(intent)
            }
        }
        menuPanel.addView(skirmishBtn)

        val updateStatusView = TextView(this).apply {
            text = "Versión v${AppUpdater.getCurrentVersion(this@MainActivity)}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(190, 205, 225))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }

        val updateBtn = makeBtn("↻ Buscar Actualización", Color.rgb(28, 95, 70), Color.WHITE, bottomDp = 4).apply {
            setOnClickListener {
                playClick()
                AppUpdater.checkForUpdate(this@MainActivity) { status ->
                    updateStatusView.text = status
                }
            }
        }
        menuPanel.addView(updateBtn)
        menuPanel.addView(updateStatusView)

        val exitBtn = makeBtn("Salir", Color.rgb(52, 54, 66), Color.LTGRAY, bottomDp = 0).apply {
            setOnClickListener {
                playClick()
                finish()
            }
        }
        menuPanel.addView(exitBtn)

        val scrollContainer = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(menuPanel)
        }
        scrollContainerRef = scrollContainer

        root.addView(scrollContainer, buildMenuLayoutParams(resources.configuration.orientation))

        setContentView(root)
        hideSystemUi()

        // Comprobar automáticamente al abrir si hay una versión más reciente en GitHub
        AppUpdater.checkForUpdate(this, silent = true) { status ->
            updateStatusView.text = status
        }
    }

    private fun buildMenuLayoutParams(orientation: Int): FrameLayout.LayoutParams {
        return if (orientation == Configuration.ORIENTATION_PORTRAIT) {
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            ).apply {
                bottomMargin = dp(36)
                topMargin = dp(16)
            }
        } else {
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                rightMargin = dp(18)
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scrollContainerRef?.layoutParams = buildMenuLayoutParams(newConfig.orientation)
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
