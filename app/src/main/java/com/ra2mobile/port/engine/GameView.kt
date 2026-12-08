package com.ra2mobile.port.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.ra2mobile.port.data.BuildingDef
import com.ra2mobile.port.data.GameCatalog
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Marcador animado en el suelo al dar una orden (anillo verde de movimiento o mira roja de ataque).
 */
private class OrderMarker(
    val gx: Float,
    val gy: Float,
    val isAttack: Boolean,
    var life: Float = 0.55f,
    val maxLife: Float = 0.55f
)

/**
 * Motor gráfico isométrico en tiempo real (SurfaceView a 60 FPS) adaptable a
 * orientación Horizontal (panel lateral derecho) y Vertical (panel inferior ergonómico),
 * con gestos táctiles completos:
 * - Arrastre normal: mover cámara
 * - Mantener presionado (~260ms) + arrastrar: recuadro verde de selección automático
 * - Doble toque en unidad: selecciona todas las unidades del mismo tipo en pantalla
 * - Pellizco (2 dedos) o botones +/-: zoom centrado hasta 3.2x
 * - Confirmación segura (✓ Construir / ✕ Cancelar) al colocar edificios
 * - Feedback visual de órdenes (anillos verdes / mira roja) y barra contextual
 */
class GameView(
    context: Context,
    private val catalog: GameCatalog,
    private val playerFaction: String,
    private val onExitToMenu: () -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var world = GameWorld(catalog, playerFaction)
    private val inputQueue = ConcurrentLinkedQueue<() -> Unit>()
    private val orderMarkers = mutableListOf<OrderMarker>()

    @Volatile private var running = false
    @Volatile private var isPaused = false
    private var renderThread: Thread? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // Audio de combate real (SoundPool)
    private val soundPool: SoundPool
    private val soundIds = HashMap<String, Int>()
    private val lastSoundMs = HashMap<String, Long>()

    // Cámara isométrica + inercia suave
    @Volatile private var camX = 0f
    @Volatile private var camY = 120f
    @Volatile private var camVelX = 0f
    @Volatile private var camVelY = 0f
    @Volatile private var zoom = 1.45f

    private val tileW = 92f
    private val tileH = 46f

    // Terreno pre-renderizado
    private var terrainBitmap: Bitmap? = null
    private val terrainScale = 0.65f
    private val terrainWorldW = 32f * tileW
    private val terrainWorldH = 32f * tileH

    // Layout adaptable (Horizontal vs Vertical)
    @Volatile private var isPortrait = false
    private var sidebarWidth = dp(220f)
    private var bottomBarHeight = dp(148f)
    private var hudHeight = dp(42f)
    private var mapViewportW = 800f
    private var mapViewportH = 600f

    // Estado de construcción y barra + scroll de cameos
    @Volatile private var activeTab = 0 // 0=EDIF, 1=DEF, 2=INF, 3=VEH
    @Volatile private var pendingBuilding: BuildingDef? = null
    @Volatile private var previewGx: Int = -1
    @Volatile private var previewGy: Int = -1
    @Volatile private var hasSelectedUnits = false
    @Volatile private var cameoScroll = 0f
    private var maxCameoScroll = 0f
    private var isScrollingCameos = false

    // Doble toque para construir edificio
    private var lastBuildTapMs = 0L
    private var lastBuildGx = -1
    private var lastBuildGy = -1

    // Barra táctica estilo RA2 (esquina inferior izquierda)
    private val tacInfRect = RectF()
    private val tacVehRect = RectF()
    private val tacAllRect = RectF()
    private val tacHomeRect = RectF()
    private val tacGrp1Rect = RectF()
    private val tacGrp2Rect = RectF()
    private val tacGrp3Rect = RectF()
    private val tacScatterRect = RectF()
    private val tacStopRect = RectF()
    private val tacClearRect = RectF()
    private var pressedGroupNum = 0
    private var lastGroupTapNum = 0
    private var lastGroupTapMs = 0L
    private val groupSaveRunnable = Runnable {
        val grp = pressedGroupNum
        if (grp in 1..3 && !isDragging && !isPaused) {
            pressedGroupNum = -grp // Marca que ya se guardó por long-press
            inputQueue.add {
                var cnt = 0
                for (u in world.units) {
                    if (u.owner == "player" && u.isAlive) {
                        if (u.selected) {
                            u.controlGroup = grp
                            cnt++
                        } else if (u.controlGroup == grp) {
                            u.controlGroup = 0
                        }
                    }
                }
                world.statusMessage = "Grupo ($grp) guardado: $cnt unidad(es)."
            }
        }
    }

    // Gestos táctiles (long-press para recuadro + doble toque)
    @Volatile private var boxSelectMode = false
    @Volatile private var isBoxSelecting = false
    private val selectionBox = RectF()
    private var isDraggingRadar = false

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var isScaling = false
    private val dragThresholdPx = dp(12f)

    // Detección de mantener presionado (~260ms) para abrir recuadro de selección automático
    private val uiHandler = Handler(Looper.getMainLooper())
    private var longPressActive = false
    private val longPressRunnable = Runnable {
        if (!isDragging && !isScaling && !isDraggingRadar && pendingBuilding == null && !isPaused) {
            if (downX < mapViewportW && downY > hudHeight && downY < mapViewportH) {
                longPressActive = true
                isBoxSelecting = true
                selectionBox.set(downX, downY, downX, downY)
            }
        }
    }

    // Detección de doble toque en unidad
    private var lastTapTimeMs = 0L
    private var lastTapUnitId = -1

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                uiHandler.removeCallbacks(longPressRunnable)
                isBoxSelecting = false
                longPressActive = false
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newZoom = (zoom * detector.scaleFactor).coerceIn(0.60f, 3.20f)
                applyCenteredZoom(newZoom, detector.focusX, detector.focusY)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    // Pinceles pre-asignados
    private val shadowPaint = Paint().apply { color = Color.argb(95, 10, 14, 10); style = Paint.Style.FILL }
    private val oreBasePaint = Paint().apply { color = Color.rgb(175, 130, 24); style = Paint.Style.FILL }
    private val oreMidPaint = Paint().apply { color = Color.rgb(232, 188, 44); style = Paint.Style.FILL }
    private val oreSparkPaint = Paint().apply { color = Color.rgb(255, 242, 150); style = Paint.Style.FILL }
    private val treeTrunkPaint = Paint().apply { color = Color.rgb(78, 52, 30); style = Paint.Style.FILL }
    private val treeLeafPaint = Paint().apply { color = Color.rgb(34, 72, 34); style = Paint.Style.FILL }
    private val treeHighlightPaint = Paint().apply { color = Color.rgb(54, 102, 46); style = Paint.Style.FILL }
    private val rockPaint = Paint().apply { color = Color.rgb(112, 114, 118); style = Paint.Style.FILL }
    private val rockLightPaint = Paint().apply { color = Color.rgb(148, 150, 154); style = Paint.Style.FILL }

    private val selectPaint = Paint().apply { color = Color.rgb(80, 255, 110); style = Paint.Style.STROKE; strokeWidth = dp(2f); isAntiAlias = true }
    private val selectFillPaint = Paint().apply { color = Color.argb(45, 80, 255, 110); style = Paint.Style.FILL }
    private val attackMarkerPaint = Paint().apply { color = Color.rgb(255, 70, 70); style = Paint.Style.STROKE; strokeWidth = dp(2.2f); isAntiAlias = true }
    private val previewValidFill = Paint().apply { color = Color.argb(95, 60, 235, 95); style = Paint.Style.FILL }
    private val previewInvalidFill = Paint().apply { color = Color.argb(105, 245, 55, 55); style = Paint.Style.FILL }
    private val previewStroke = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(1.5f) }
    private val ghostBmpPaint = Paint().apply { isFilterBitmap = true; alpha = 175 }

    private val hpBgPaint = Paint().apply { color = Color.argb(200, 15, 15, 15); style = Paint.Style.FILL }
    private val hpFillPaint = Paint().apply { style = Paint.Style.FILL }
    private val projPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5f); isAntiAlias = true }
    private val explPaint = Paint().apply { style = Paint.Style.FILL; isAntiAlias = true }
    private val bmpPaint = Paint().apply { isFilterBitmap = true }

    private val uiBgPaint = Paint().apply { color = Color.rgb(20, 24, 32); style = Paint.Style.FILL }
    private val uiOverlayPaint = Paint().apply { color = Color.argb(185, 8, 10, 16); style = Paint.Style.FILL }
    private val uiPanelPaint = Paint().apply { color = Color.rgb(28, 34, 46); style = Paint.Style.FILL }
    private val uiBorderPaint = Paint().apply { color = Color.rgb(95, 108, 130); style = Paint.Style.STROKE; strokeWidth = dp(1.2f) }
    private val uiTabPaint = Paint().apply { color = Color.rgb(42, 48, 62); style = Paint.Style.FILL }
    private val uiTabActivePaint = Paint().apply { color = Color.rgb(195, 145, 25); style = Paint.Style.FILL }
    private val uiModeSelectPaint = Paint().apply { color = Color.rgb(42, 160, 82); style = Paint.Style.FILL }
    private val uiPauseBtnPaint = Paint().apply { color = Color.rgb(65, 72, 92); style = Paint.Style.FILL }
    private val uiDangerBtnPaint = Paint().apply { color = Color.rgb(165, 42, 42); style = Paint.Style.FILL }

    private val hudMsgPaint = Paint().apply { color = Color.rgb(255, 225, 100); textSize = dp(11.5f); typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
    private val btnWhiteCenterPaint = Paint().apply { color = Color.WHITE; textSize = dp(11f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val btnBlackCenterPaint = Paint().apply { color = Color.BLACK; textSize = dp(11f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val creditTextPaint = Paint().apply { color = Color.rgb(255, 220, 60); textSize = dp(14.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val powerTextPaint = Paint().apply { textSize = dp(10.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val costTextPaint = Paint().apply { textSize = dp(10.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val pauseTitlePaint = Paint().apply { color = Color.rgb(255, 215, 70); textSize = dp(19f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val pauseBtnTextPaint = Paint().apply { color = Color.WHITE; textSize = dp(13.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val resultBigPaint = Paint().apply { textSize = dp(26f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }

    private val diamondPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()

    // Regiones clicables
    @Volatile private var cameoRectsSnapshot: List<Pair<RectF, Any>> = emptyList()
    @Volatile private var tabRectsSnapshot: List<RectF> = emptyList()
    private val radarRect = RectF()
    private val pauseBtnRect = RectF()
    private val homeBtnRect = RectF()
    private val modeToggleBtnRect = RectF()
    private val selectAllBtnRect = RectF()
    private val zoomInBtnRect = RectF()
    private val zoomOutBtnRect = RectF()
    private val confirmBuildRect = RectF()
    private val cancelBuildRect = RectF()
    private val stopUnitsRect = RectF()
    private val deselectUnitsRect = RectF()
    private val pauseResumeRect = RectF()
    private val pauseRestartRect = RectF()
    private val pauseExitRect = RectF()

    init {
        holder.addCallback(this)
        isFocusable = true

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder().setMaxStreams(8).setAudioAttributes(attrs).build()
        loadSfx(context, "gun", "ra2/audio/sfx_gun.wav")
        loadSfx(context, "cannon", "ra2/audio/sfx_cannon.wav")
        loadSfx(context, "laser", "ra2/audio/sfx_laser.wav")
        loadSfx(context, "explode", "ra2/audio/sfx_explode.wav")
        loadSfx(context, "place", "ra2/audio/sfx_place.wav")
    }

    private fun loadSfx(context: Context, key: String, assetPath: String) {
        try {
            context.assets.openFd(assetPath).use { afd ->
                soundIds[key] = soundPool.load(afd, 1)
            }
        } catch (_: Exception) {}
    }

    private fun flushSounds() {
        if (world.pendingSounds.isEmpty()) return
        val now = System.currentTimeMillis()
        for (key in world.pendingSounds) {
            val sid = soundIds[key] ?: continue
            val last = lastSoundMs[key] ?: 0L
            val minGap = if (key == "gun") 110L else 140L
            if (now - last >= minGap) {
                lastSoundMs[key] = now
                val vol = if (key == "explode" || key == "place") 0.85f else 0.55f
                soundPool.play(sid, vol, vol, 1, 0, 1.0f)
            }
        }
        world.pendingSounds.clear()
    }

    fun releaseAudio() {
        uiHandler.removeCallbacksAndMessages(null)
        soundPool.release()
    }

    private fun recalcLayout(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        isPortrait = h > w
        hudHeight = dp(44f)
        if (isPortrait) {
            sidebarWidth = 0f
            bottomBarHeight = dp(148f).coerceAtMost(h * 0.25f)
            mapViewportW = w.toFloat()
            mapViewportH = h - bottomBarHeight
        } else {
            bottomBarHeight = 0f
            sidebarWidth = (w * 0.27f).coerceIn(dp(195f), dp(270f))
            mapViewportW = w - sidebarWidth
            mapViewportH = h.toFloat()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        recalcLayout(width, height)
        if (terrainBitmap == null) {
            terrainBitmap = buildTexturedTerrainBitmap()
        }
        centerCameraOn(5.5f, 5.5f)
        resumeLoop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Mantener el punto central del mapa al girar el celular
        val prevCenter = screenToWorld(mapViewportW * 0.5f, (hudHeight + mapViewportH) * 0.5f)
        recalcLayout(width, height)
        centerCameraOn(prevCenter.first, prevCenter.second)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pauseLoop()
    }

    fun resumeLoop() {
        if (running) return
        running = true
        renderThread = Thread(this, "RA2-GameLoop").also { it.start() }
    }

    fun pauseLoop() {
        running = false
        try {
            renderThread?.join(500)
        } catch (_: InterruptedException) {}
        renderThread = null
    }

    override fun run() {
        var lastNs = System.nanoTime()
        while (running) {
            val frameStartNs = System.nanoTime()
            val dt = ((frameStartNs - lastNs) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
            lastNs = frameStartNs

            while (true) {
                val action = inputQueue.poll() ?: break
                action()
            }

            if (!isPaused) {
                world.update(dt)
                flushSounds()
                val it = orderMarkers.iterator()
                while (it.hasNext()) {
                    val m = it.next()
                    m.life -= dt
                    if (m.life <= 0f) it.remove()
                }
            }
            // Inercia suave al soltar el arrastre del mapa
            if (!isDragging && (abs(camVelX) > 0.4f || abs(camVelY) > 0.4f)) {
                camX += camVelX
                camY += camVelY
                camVelX *= 0.86f
                camVelY *= 0.86f
            } else if (!isDragging) {
                camVelX = 0f
                camVelY = 0f
            }
            hasSelectedUnits = world.units.any { it.owner == "player" && it.selected && it.isAlive }

            val canvas = try {
                holder.lockHardwareCanvas()
            } catch (_: Exception) {
                holder.lockCanvas()
            }
            if (canvas != null) {
                try {
                    drawFrame(canvas)
                } finally {
                    holder.unlockCanvasAndPost(canvas)
                }
            }

            val elapsedMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            if (elapsedMs < 14L) {
                try {
                    Thread.sleep(14L - elapsedMs)
                } catch (_: InterruptedException) {}
            }
        }
    }

    private fun centerCameraOn(gx: Float, gy: Float) {
        val (sx, sy) = worldToScreen(gx, gy)
        camX += mapViewportW * 0.5f - sx
        camY += (hudHeight + mapViewportH) * 0.5f - sy
    }

    private fun applyCenteredZoom(newZoom: Float, fx: Float, fy: Float) {
        val oldZoom = zoom
        if (newZoom == oldZoom) return
        val ratio = newZoom / oldZoom
        camX = fx - (fx - camX) * ratio
        camY = fy - (fy - camY) * ratio
        zoom = newZoom
    }

    private fun worldToScreen(gx: Float, gy: Float): Pair<Float, Float> {
        val sx = (gx - gy) * (tileW * 0.5f) * zoom + camX
        val sy = (gx + gy) * (tileH * 0.5f) * zoom + camY
        return sx to sy
    }

    private fun screenToWorld(sx: Float, sy: Float): Pair<Float, Float> {
        val nx = (sx - camX) / ((tileW * 0.5f) * zoom)
        val ny = (sy - camY) / ((tileH * 0.5f) * zoom)
        val gx = (nx + ny) * 0.5f
        val gy = (ny - nx) * 0.5f
        return gx to gy
    }

    private fun drawFrame(canvas: Canvas) {
        canvas.drawColor(Color.rgb(16, 20, 16))

        // 1. Área del mapa isométrico
        canvas.save()
        canvas.clipRect(0f, hudHeight, mapViewportW, mapViewportH)

        drawIsometricTerrain(canvas)
        drawBuildingPlacementPreview(canvas)
        drawOrderMarkers(canvas)
        drawEntitiesDepthSorted(canvas)
        drawProjectilesAndExplosions(canvas)

        if (isBoxSelecting) {
            canvas.drawRect(selectionBox, selectFillPaint)
            canvas.drawRect(selectionBox, selectPaint)
        }

        drawMapFloatingControls(canvas)

        // Mini-radar flotante arriba a la derecha cuando estamos en modo Vertical
        if (isPortrait) {
            val rSize = dp(92f)
            val rLeft = mapViewportW - rSize - dp(8f)
            val rTop = hudHeight + dp(8f)
            drawRadarAt(canvas, rLeft, rTop, rSize)
        }

        canvas.restore()

        // 2. Barra superior (HUD)
        drawHudBanner(canvas)

        // 3. Panel de construcción: Inferior en Vertical / Lateral Derecho en Horizontal
        if (isPortrait) {
            drawBottomCommandBar(canvas)
        } else {
            drawRightSidebar(canvas)
        }

        // 4. Overlay de Pausa o Victoria/Derrota
        if (isPaused) {
            drawPauseOverlay(canvas)
        } else {
            world.matchResult?.let { res ->
                canvas.drawRect(0f, hudHeight, mapViewportW, mapViewportH, uiOverlayPaint)
                resultBigPaint.color = if (res == "VICTORY") Color.rgb(90, 255, 110) else Color.rgb(255, 80, 80)
                canvas.drawText(
                    if (res == "VICTORY") "¡MISIÓN CUMPLIDA!" else "MISIÓN FALLIDA",
                    mapViewportW / 2f,
                    (hudHeight + mapViewportH) / 2f,
                    resultBigPaint
                )
            }
        }
    }

    private fun drawOrderMarkers(canvas: Canvas) {
        for (m in orderMarkers) {
            val (mx, my) = worldToScreen(m.gx, m.gy)
            val t = (m.life / m.maxLife).coerceIn(0f, 1f)
            val r = (10f + 22f * t) * zoom
            if (m.isAttack) {
                attackMarkerPaint.alpha = (t * 255).toInt()
                canvas.drawCircle(mx, my, r, attackMarkerPaint)
                canvas.drawLine(mx - r, my, mx + r, my, attackMarkerPaint)
                canvas.drawLine(mx, my - r, mx, my + r, attackMarkerPaint)
            } else {
                selectPaint.alpha = (t * 255).toInt()
                canvas.drawOval(mx - r, my - r * 0.55f, mx + r, my + r * 0.55f, selectPaint)
                selectPaint.alpha = 255
            }
        }
    }

    private fun drawMapFloatingControls(canvas: Canvas) {
        val pad = dp(6f)
        val btnW = dp(38f)
        val btnH = dp(28f)
        val gap = dp(3f)
        val row2Top = mapViewportH - pad - btnH
        val row1Top = row2Top - gap - btnH

        // Barra de Comandos Tácticos estilo Red Alert 2 (2 filas metálicas abajo a la izquierda)
        val tacBg = RectF(pad - dp(2f), row1Top - dp(2f), pad + (btnW + gap) * 6f, mapViewportH - pad + dp(2f))
        canvas.drawRect(tacBg, uiBgPaint)
        canvas.drawRect(tacBg, uiBorderPaint)

        fun drawTacBtn(r: RectF, label: String, fill: Paint = uiTabPaint, textP: Paint = btnWhiteCenterPaint) {
            canvas.drawRect(r, fill)
            canvas.drawRect(r, uiBorderPaint)
            canvas.drawText(label, r.centerX(), r.centerY() + dp(4f), textP)
        }

        // Fila 1: INF | VEH | TODO | 🏠 | − | +
        var cx = pad
        tacInfRect.set(cx, row1Top, cx + btnW, row1Top + btnH); cx += btnW + gap
        tacVehRect.set(cx, row1Top, cx + btnW, row1Top + btnH); cx += btnW + gap
        tacAllRect.set(cx, row1Top, cx + btnW, row1Top + btnH); cx += btnW + gap
        tacHomeRect.set(cx, row1Top, cx + btnW, row1Top + btnH); cx += btnW + gap
        zoomOutBtnRect.set(cx, row1Top, cx + btnW, row1Top + btnH); cx += btnW + gap
        zoomInBtnRect.set(cx, row1Top, cx + btnW, row1Top + btnH)

        drawTacBtn(tacInfRect, "INF")
        drawTacBtn(tacVehRect, "VEH")
        drawTacBtn(tacAllRect, "TODO", uiTabActivePaint, btnBlackCenterPaint)
        drawTacBtn(tacHomeRect, "🏠")
        drawTacBtn(zoomOutBtnRect, "−")
        drawTacBtn(zoomInBtnRect, "+")

        // Fila 2: (1) | (2) | (3) | DISP | PAR | ✕
        cx = pad
        tacGrp1Rect.set(cx, row2Top, cx + btnW, row2Top + btnH); cx += btnW + gap
        tacGrp2Rect.set(cx, row2Top, cx + btnW, row2Top + btnH); cx += btnW + gap
        tacGrp3Rect.set(cx, row2Top, cx + btnW, row2Top + btnH); cx += btnW + gap
        tacScatterRect.set(cx, row2Top, cx + btnW, row2Top + btnH); cx += btnW + gap
        tacStopRect.set(cx, row2Top, cx + btnW, row2Top + btnH); cx += btnW + gap
        tacClearRect.set(cx, row2Top, cx + btnW, row2Top + btnH)

        drawTacBtn(tacGrp1Rect, "1", uiPauseBtnPaint)
        drawTacBtn(tacGrp2Rect, "2", uiPauseBtnPaint)
        drawTacBtn(tacGrp3Rect, "3", uiPauseBtnPaint)
        drawTacBtn(tacScatterRect, "DISP")
        drawTacBtn(tacStopRect, "PAR")
        drawTacBtn(tacClearRect, "✕", uiDangerBtnPaint)

        // Si estamos colocando un edificio -> botón discreto ✕ CANCELAR a la derecha
        if (pendingBuilding != null) {
            val cancelW = dp(96f)
            val cancelH = dp(34f)
            cancelBuildRect.set(mapViewportW - pad - cancelW, mapViewportH - pad - cancelH, mapViewportW - pad, mapViewportH - pad)
            canvas.drawRect(cancelBuildRect, uiDangerBtnPaint)
            canvas.drawRect(cancelBuildRect, uiBorderPaint)
            canvas.drawText("✕ CANCELAR", cancelBuildRect.centerX(), cancelBuildRect.centerY() + dp(4f), btnWhiteCenterPaint)
        } else {
            cancelBuildRect.setEmpty()
        }
        confirmBuildRect.setEmpty()
        stopUnitsRect.setEmpty()
        deselectUnitsRect.setEmpty()
    }

    private fun drawPauseOverlay(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), uiOverlayPaint)

        val panelW = dp(255f)
        val panelH = dp(225f)
        val left = (width - panelW) / 2f
        val top = (height - panelH) / 2f
        canvas.drawRect(left, top, left + panelW, top + panelH, uiPanelPaint)
        canvas.drawRect(left, top, left + panelW, top + panelH, uiBorderPaint)

        canvas.drawText("PARTIDA EN PAUSA", width / 2f, top + dp(36f), pauseTitlePaint)

        val btnW = panelW - dp(36f)
        val btnH = dp(42f)
        val bx = left + dp(18f)

        pauseResumeRect.set(bx, top + dp(56f), bx + btnW, top + dp(56f) + btnH)
        canvas.drawRect(pauseResumeRect, uiModeSelectPaint)
        canvas.drawText("▶  REANUDAR", pauseResumeRect.centerX(), pauseResumeRect.centerY() + dp(5f), pauseBtnTextPaint)

        pauseRestartRect.set(bx, top + dp(110f), bx + btnW, top + dp(110f) + btnH)
        canvas.drawRect(pauseRestartRect, uiTabActivePaint)
        btnBlackCenterPaint.textSize = dp(13.5f)
        canvas.drawText("↻  REINICIAR", pauseRestartRect.centerX(), pauseRestartRect.centerY() + dp(5f), btnBlackCenterPaint)
        btnBlackCenterPaint.textSize = dp(11f)

        pauseExitRect.set(bx, top + dp(164f), bx + btnW, top + dp(164f) + btnH)
        canvas.drawRect(pauseExitRect, uiDangerBtnPaint)
        canvas.drawText("✕  SALIR AL MENÚ", pauseExitRect.centerX(), pauseExitRect.centerY() + dp(5f), pauseBtnTextPaint)
    }

    private fun buildTexturedTerrainBitmap(): Bitmap {
        val bw = (terrainWorldW * terrainScale).toInt()
        val bh = (terrainWorldH * terrainScale).toInt()
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.RGB_565)
        val pixels = IntArray(bw * bh)

        val originX = bw * 0.5f
        val halfTileW = tileW * 0.5f * terrainScale
        val halfTileH = tileH * 0.5f * terrainScale
        val ms = world.mapSize.toFloat()

        fun hash2(ix: Int, iy: Int): Float {
            var n = ix * 374761393 + iy * 668265263
            n = (n xor (n ushr 13)) * 1274126177
            return ((n xor (n ushr 16)) and 0xFFFF) / 65535f
        }

        fun smoothNoise(x: Float, y: Float): Float {
            val ix = kotlin.math.floor(x).toInt()
            val iy = kotlin.math.floor(y).toInt()
            val fx = x - ix
            val fy = y - iy
            val ux = fx * fx * (3f - 2f * fx)
            val uy = fy * fy * (3f - 2f * fy)
            val a = hash2(ix, iy)
            val b = hash2(ix + 1, iy)
            val c = hash2(ix, iy + 1)
            val d = hash2(ix + 1, iy + 1)
            return a + (b - a) * ux + (c - a) * uy + (a - b - c + d) * ux * uy
        }

        val bg = Color.rgb(16, 20, 16)
        for (py in 0 until bh) {
            val ny = py / halfTileH
            val rowOff = py * bw
            for (px in 0 until bw) {
                val nx = (px - originX) / halfTileW
                val gx = (nx + ny) * 0.5f
                val gy = (ny - nx) * 0.5f
                if (gx < 0f || gx >= ms || gy < 0f || gy >= ms) {
                    pixels[rowOff + px] = bg
                    continue
                }

                val macro = smoothNoise(gx * 0.35f, gy * 0.35f)
                val mid = smoothNoise(gx * 1.4f, gy * 1.4f)
                val grain = hash2(px shr 1, py shr 1)

                val diagDist = abs(gx - gy) + (mid - 0.5f) * 0.85f
                val onRoad = diagDist < 1.35f && gx in 3.5f..(ms - 3.5f) && gy in 3.5f..(ms - 3.5f)

                var r: Float
                var g: Float
                var b: Float
                if (onRoad) {
                    val edgeBlend = ((diagDist - 0.85f) / 0.5f).coerceIn(0f, 1f)
                    val roadR = 116f + (grain - 0.5f) * 26f
                    val roadG = 108f + (grain - 0.5f) * 24f
                    val roadB = 90f + (grain - 0.5f) * 20f
                    val grassR = 66f + macro * 26f + (grain - 0.5f) * 18f
                    val grassG = 94f + macro * 22f + (grain - 0.5f) * 22f
                    val grassB = 46f + macro * 14f + (grain - 0.5f) * 12f
                    r = roadR + (grassR - roadR) * edgeBlend
                    g = roadG + (grassG - roadG) * edgeBlend
                    b = roadB + (grassB - roadB) * edgeBlend
                } else {
                    val dirtFactor = ((macro - 0.58f) * 2.4f).coerceIn(0f, 1f)
                    val grassR = 54f + mid * 24f + (grain - 0.5f) * 20f
                    val grassG = 86f + mid * 26f + (grain - 0.5f) * 24f
                    val grassB = 42f + mid * 12f + (grain - 0.5f) * 14f

                    val dirtR = 102f + mid * 18f + (grain - 0.5f) * 22f
                    val dirtG = 92f + mid * 14f + (grain - 0.5f) * 18f
                    val dirtB = 58f + mid * 10f + (grain - 0.5f) * 14f

                    r = grassR + (dirtR - grassR) * dirtFactor
                    g = grassG + (dirtG - grassG) * dirtFactor
                    b = grassB + (dirtB - grassB) * dirtFactor
                }

                val edgeDist = min(min(gx, ms - gx), min(gy, ms - gy))
                if (edgeDist < 1.0f) {
                    val shade = 0.65f + 0.35f * edgeDist
                    r *= shade
                    g *= shade
                    b *= shade
                }

                pixels[rowOff + px] = Color.rgb(
                    r.toInt().coerceIn(0, 255),
                    g.toInt().coerceIn(0, 255),
                    b.toInt().coerceIn(0, 255)
                )
            }
        }

        bmp.setPixels(pixels, 0, bw, 0, 0, bw, bh)
        return bmp
    }

    private fun drawIsometricTerrain(canvas: Canvas) {
        val tbmp = terrainBitmap
        if (tbmp != null) {
            val left = camX - (terrainWorldW * 0.5f) * zoom
            val top = camY
            dstRect.set(left, top, left + terrainWorldW * zoom, top + terrainWorldH * zoom)
            canvas.drawBitmap(tbmp, null, dstRect, bmpPaint)
        }

        val hw = (tileW * 0.5f) * zoom
        val hh = (tileH * 0.5f) * zoom
        for (y in 0 until world.mapSize) {
            for (x in 0 until world.mapSize) {
                val ore = world.oreGrid[y][x]
                if (ore > 0) {
                    val (cx, cy) = worldToScreen(x + 0.5f, y + 0.5f)
                    if (cx + hw < 0 || cx - hw > mapViewportW || cy + hh < hudHeight || cy - hh > mapViewportH) continue
                    drawOreCluster(canvas, cx, cy, ore, x * 31 + y * 17)
                }
            }
        }
    }

    private fun drawOreCluster(canvas: Canvas, cx: Float, cy: Float, ore: Int, seed: Int) {
        val scale = (0.55f + (ore / 600f) * 0.45f) * zoom
        canvas.drawOval(cx - 19f * scale, cy - 6f * scale, cx + 19f * scale, cy + 9f * scale, shadowPaint)

        val count = if (ore > 350) 4 else 2
        for (i in 0 until count) {
            val ox = when ((i + seed) and 3) {
                0 -> -10f
                1 -> 9f
                2 -> 0f
                else -> -5f
            }
            val oy = when ((i + seed) and 3) {
                0 -> -2f
                1 -> -3f
                2 -> 4f
                else -> -7f
            }
            val px = cx + ox * scale
            val py = cy + oy * scale
            val rw = 7f * scale
            val rh = 5.5f * scale

            diamondPath.reset()
            diamondPath.moveTo(px, py - rh)
            diamondPath.lineTo(px + rw, py)
            diamondPath.lineTo(px, py + rh * 0.7f)
            diamondPath.lineTo(px - rw, py)
            diamondPath.close()
            canvas.drawPath(diamondPath, if (i % 2 == 0) oreMidPaint else oreBasePaint)
            canvas.drawRect(px - rw * 0.25f, py - rh * 0.5f, px + rw * 0.2f, py - rh * 0.1f, oreSparkPaint)
        }
    }

    private fun drawBuildingPlacementPreview(canvas: Canvas) {
        val bDef = pendingBuilding ?: return
        if (previewGx < 0 || previewGy < 0) return

        val valid = world.canPlaceBuilding(bDef, previewGx, previewGy) && world.playerCredits >= bDef.cost
        val fill = if (valid) previewValidFill else previewInvalidFill
        val hw = (tileW * 0.5f) * zoom
        val hh = (tileH * 0.5f) * zoom

        for (dy in 0 until bDef.footprint) {
            for (dx in 0 until bDef.footprint) {
                val (cx, cy) = worldToScreen(previewGx + dx + 0.5f, previewGy + dy + 0.5f)
                diamondPath.reset()
                diamondPath.moveTo(cx, cy - hh)
                diamondPath.lineTo(cx + hw, cy)
                diamondPath.lineTo(cx, cy + hh)
                diamondPath.lineTo(cx - hw, cy)
                diamondPath.close()
                canvas.drawPath(diamondPath, fill)
                canvas.drawPath(diamondPath, previewStroke)
            }
        }

        val bmp = catalog.getBitmap(bDef.spritePath)
        if (bmp != null) {
            val (cx, cy) = worldToScreen(previewGx + bDef.footprint / 2f, previewGy + bDef.footprint / 2f)
            val targetW = bDef.footprint * tileW * 0.72f * zoom
            val aspect = bmp.height.toFloat() / max(1, bmp.width)
            val targetH = targetW * aspect
            dstRect.set(cx - targetW / 2f, cy - targetH * 0.68f, cx + targetW / 2f, cy + targetH * 0.32f)
            canvas.drawBitmap(bmp, null, dstRect, ghostBmpPaint)
        }
    }

    private fun drawEntitiesDepthSorted(canvas: Canvas) {
        val drawables = mutableListOf<Pair<Float, () -> Unit>>()

        for (y in 0 until world.mapSize) {
            for (x in 0 until world.mapSize) {
                val d = world.decorGrid[y][x]
                if (d != 0) {
                    drawables.add((x + y + 0.5f) to { drawDecor(canvas, x + 0.5f, y + 0.5f, d) })
                }
            }
        }

        for (b in world.buildings) {
            if (!b.isAlive) continue
            drawables.add((b.centerX + b.centerY) to { drawBuilding(canvas, b) })
        }
        for (u in world.units) {
            if (!u.isAlive) continue
            drawables.add((u.x + u.y + 0.2f) to { drawUnit(canvas, u) })
        }

        drawables.sortBy { it.first }
        for ((_, fn) in drawables) fn()
    }

    private fun drawDecor(canvas: Canvas, gx: Float, gy: Float, kind: Int) {
        val (cx, cy) = worldToScreen(gx, gy)
        if (kind == 1) {
            canvas.drawOval(cx - 16f * zoom, cy - 6f * zoom, cx + 16f * zoom, cy + 8f * zoom, shadowPaint)
            canvas.drawRect(cx - 3f * zoom, cy - 16f * zoom, cx + 3f * zoom, cy + 2f * zoom, treeTrunkPaint)
            canvas.drawCircle(cx, cy - 22f * zoom, 15f * zoom, treeLeafPaint)
            canvas.drawCircle(cx - 4f * zoom, cy - 26f * zoom, 10f * zoom, treeHighlightPaint)
        } else {
            canvas.drawOval(cx - 15f * zoom, cy - 5f * zoom, cx + 15f * zoom, cy + 7f * zoom, shadowPaint)
            canvas.drawOval(cx - 13f * zoom, cy - 11f * zoom, cx + 12f * zoom, cy + 4f * zoom, rockPaint)
            canvas.drawOval(cx - 9f * zoom, cy - 10f * zoom, cx + 4f * zoom, cy - 2f * zoom, rockLightPaint)
        }
    }

    private fun drawBuilding(canvas: Canvas, b: BuildingInstance) {
        val (cx, cy) = worldToScreen(b.centerX, b.centerY)
        val bmp = catalog.getBitmap(b.def.spritePath)
        val targetW = b.def.footprint * tileW * 0.72f * zoom

        if (bmp != null) {
            val aspect = bmp.height.toFloat() / max(1, bmp.width)
            val targetH = targetW * aspect
            dstRect.set(cx - targetW / 2f, cy - targetH * 0.68f, cx + targetW / 2f, cy + targetH * 0.32f)
            canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
            drawHealthBar(canvas, cx, dstRect.top - dp(4f), targetW * 0.65f, b.hp, b.def.hp, b.owner == "player")
        }
    }

    private fun drawUnit(canvas: Canvas, u: UnitInstance) {
        val (cx, cy) = worldToScreen(u.x, u.y)

        if (u.selected) {
            val selR = (if (u.isVehicle) 38f else 22f) * zoom
            canvas.drawOval(cx - selR, cy - selR * 0.55f, cx + selR, cy + selR * 0.55f, selectPaint)
        }

        val bmp = catalog.getBitmap(u.spritePath)
        if (bmp != null) {
            if (u.isVehicle && u.frameSize > 0) {
                val fs = u.frameSize
                val maxDir = max(1, u.directions) - 1
                val dir = u.facingDir.coerceIn(0, maxDir)
                srcRect.set(dir * fs, 0, (dir + 1) * fs, fs)
                val drawS = 96f * zoom
                dstRect.set(cx - drawS / 2f, cy - drawS * 0.6f, cx + drawS / 2f, cy + drawS * 0.4f)
                canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
                drawHealthBar(canvas, cx, dstRect.top - dp(3f), 52f * zoom, u.hp, u.maxHp, u.owner == "player")
            } else {
                // Infantería animada: 8 columnas (direcciones) x 4 filas (0=idle, 1..3=caminar)
                val fs = u.frameSize
                val dir = u.facingDir.coerceIn(0, 7)
                val row = if (u.isMoving) (1 + (u.animTimer.toInt() % 3)) else 0
                srcRect.set(dir * fs, row * fs, (dir + 1) * fs, (row + 1) * fs)
                val drawS = 62f * zoom
                dstRect.set(cx - drawS / 2f, cy - drawS * 0.78f, cx + drawS / 2f, cy + drawS * 0.22f)
                canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
                drawHealthBar(canvas, cx, dstRect.top - dp(3f), 32f * zoom, u.hp, u.maxHp, u.owner == "player")
            }
        }
    }

    private fun drawHealthBar(canvas: Canvas, cx: Float, y: Float, w: Float, hp: Int, maxHp: Int, isPlayer: Boolean) {
        val ratio = (hp.toFloat() / max(1, maxHp)).coerceIn(0f, 1f)
        val h = dp(3f)
        canvas.drawRect(cx - w / 2f, y, cx + w / 2f, y + h, hpBgPaint)
        hpFillPaint.color = when {
            ratio > 0.55f -> if (isPlayer) Color.rgb(65, 235, 95) else Color.rgb(245, 80, 80)
            ratio > 0.25f -> Color.rgb(250, 210, 50)
            else -> Color.rgb(255, 50, 50)
        }
        canvas.drawRect(cx - w / 2f, y, cx - w / 2f + w * ratio, y + h, hpFillPaint)
    }

    private fun drawProjectilesAndExplosions(canvas: Canvas) {
        for (p in world.projectiles) {
            projPaint.color = p.color
            if (p.isBeam) {
                val (x0, y0) = worldToScreen(p.startX, p.startY)
                val (x1, y1) = worldToScreen(p.targetX, p.targetY)
                projPaint.strokeWidth = dp(2.5f) * zoom
                canvas.drawLine(x0, y0, x1, y1, projPaint)
            } else {
                val (x1, y1) = worldToScreen(p.x, p.y)
                explPaint.color = p.color
                canvas.drawCircle(x1, y1, 4.5f * zoom, explPaint)
            }
        }

        for (e in world.explosions) {
            val (ex, ey) = worldToScreen(e.x, e.y)
            val progress = (1f - (e.life / e.maxLife)).coerceIn(0f, 0.999f)
            val (sheetPath, frameSize, frames) = when (e.kind) {
                "large" -> Triple("sprites/fx/exp_large.png", 96, 12)
                "blue" -> Triple("sprites/fx/exp_blue.png", 64, 10)
                else -> Triple("sprites/fx/exp_small.png", 64, 10)
            }
            val bmp = catalog.getBitmap(sheetPath)
            if (bmp != null) {
                val fIdx = (progress * frames).toInt().coerceIn(0, frames - 1)
                srcRect.set(fIdx * frameSize, 0, (fIdx + 1) * frameSize, frameSize)
                val drawSize = e.maxRadius * 82f * zoom
                dstRect.set(ex - drawSize / 2f, ey - drawSize * 0.65f, ex + drawSize / 2f, ey + drawSize * 0.35f)
                canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            }
        }
    }

    private fun drawHudBanner(canvas: Canvas) {
        val barW = if (isPortrait) width.toFloat() else mapViewportW
        canvas.drawRect(0f, 0f, barW, hudHeight, uiBgPaint)
        canvas.drawLine(0f, hudHeight, barW, hudHeight, uiBorderPaint)

        val pad = dp(4f)
        val btnTop = pad
        val btnBot = hudHeight - pad

        if (isPortrait) {
            // Vertical: [⏸] [🏠] | $ Créditos / Energía | [EJÉRCITO]
            val sqW = dp(38f)
            pauseBtnRect.set(pad, btnTop, pad + sqW, btnBot)
            canvas.drawRect(pauseBtnRect, uiPauseBtnPaint)
            canvas.drawRect(pauseBtnRect, uiBorderPaint)
            canvas.drawText("⏸", pauseBtnRect.centerX(), pauseBtnRect.centerY() + dp(4f), btnWhiteCenterPaint)

            homeBtnRect.set(pauseBtnRect.right + pad, btnTop, pauseBtnRect.right + pad + sqW, btnBot)
            canvas.drawRect(homeBtnRect, uiTabPaint)
            canvas.drawRect(homeBtnRect, uiBorderPaint)
            canvas.drawText("🏠", homeBtnRect.centerX(), homeBtnRect.centerY() + dp(4f), btnWhiteCenterPaint)

            val selAllW = dp(78f)
            selectAllBtnRect.set(barW - pad - selAllW, btnTop, barW - pad, btnBot)
            canvas.drawRect(selectAllBtnRect, uiTabActivePaint)
            canvas.drawText("EJÉRCITO", selectAllBtnRect.centerX(), selectAllBtnRect.centerY() + dp(4f), btnBlackCenterPaint)
            modeToggleBtnRect.setEmpty()

            // Créditos y Energía centrados en la barra superior
            val centerX = (homeBtnRect.right + selectAllBtnRect.left) * 0.5f
            val (pProd, pCons) = world.getPlayerPower()
            canvas.drawText("$ ${world.playerCredits}", centerX, dp(19f), creditTextPaint)
            powerTextPaint.color = if (pProd >= pCons) Color.rgb(80, 240, 100) else Color.rgb(255, 80, 80)
            canvas.drawText("⚡ $pProd / $pCons", centerX, dp(34f), powerTextPaint)
        } else {
            // Horizontal: [⏸ PAUSA] [🏠]  Mensaje  [CÁMARA/SELEC] [EJÉRCITO]
            val pauseW = dp(76f)
            pauseBtnRect.set(pad, btnTop, pad + pauseW, btnBot)
            canvas.drawRect(pauseBtnRect, uiPauseBtnPaint)
            canvas.drawRect(pauseBtnRect, uiBorderPaint)
            canvas.drawText("⏸ PAUSA", pauseBtnRect.centerX(), pauseBtnRect.centerY() + dp(4f), btnWhiteCenterPaint)

            val homeW = dp(38f)
            homeBtnRect.set(pauseBtnRect.right + pad, btnTop, pauseBtnRect.right + pad + homeW, btnBot)
            canvas.drawRect(homeBtnRect, uiTabPaint)
            canvas.drawRect(homeBtnRect, uiBorderPaint)
            canvas.drawText("🏠", homeBtnRect.centerX(), homeBtnRect.centerY() + dp(4f), btnWhiteCenterPaint)

            val selAllW = dp(96f)
            selectAllBtnRect.set(barW - pad - selAllW, btnTop, barW - pad, btnBot)
            canvas.drawRect(selectAllBtnRect, uiTabActivePaint)
            canvas.drawText("EJÉRCITO", selectAllBtnRect.centerX(), selectAllBtnRect.centerY() + dp(4f), btnBlackCenterPaint)

            val modeW = dp(96f)
            modeToggleBtnRect.set(selectAllBtnRect.left - pad - modeW, btnTop, selectAllBtnRect.left - pad, btnBot)
            canvas.drawRect(modeToggleBtnRect, if (boxSelectMode) uiModeSelectPaint else uiTabPaint)
            canvas.drawRect(modeToggleBtnRect, uiBorderPaint)
            canvas.drawText(
                if (boxSelectMode) "SELECCIÓN" else "CÁMARA",
                modeToggleBtnRect.centerX(),
                modeToggleBtnRect.centerY() + dp(4f),
                btnWhiteCenterPaint
            )

            val msgLeft = homeBtnRect.right + dp(8f)
            if (modeToggleBtnRect.left - msgLeft > dp(50f)) {
                canvas.save()
                canvas.clipRect(msgLeft, 0f, modeToggleBtnRect.left - dp(6f), hudHeight)
                val msg = if (pendingBuilding != null) "COLOCAR: ${pendingBuilding!!.name}" else world.statusMessage
                canvas.drawText(msg, msgLeft, hudHeight * 0.64f, hudMsgPaint)
                canvas.restore()
            }
        }
    }

    private fun drawRadarAt(canvas: Canvas, radarLeft: Float, radarTop: Float, radarSize: Float) {
        radarRect.set(radarLeft, radarTop, radarLeft + radarSize, radarTop + radarSize)
        canvas.drawRect(radarRect, hpBgPaint)
        canvas.drawRect(radarRect, uiBorderPaint)

        val scaleR = radarSize / world.mapSize
        for (y in 0 until world.mapSize step 2) {
            for (x in 0 until world.mapSize step 2) {
                if (world.oreGrid[y][x] > 0) {
                    canvas.drawRect(
                        radarLeft + x * scaleR,
                        radarTop + y * scaleR,
                        radarLeft + (x + 1.5f) * scaleR,
                        radarTop + (y + 1.5f) * scaleR,
                        oreMidPaint
                    )
                }
            }
        }
        for (b in world.buildings) {
            if (!b.isAlive) continue
            hpFillPaint.color = if (b.owner == "player") Color.rgb(70, 150, 255) else Color.rgb(255, 65, 65)
            canvas.drawRect(
                radarLeft + b.gx * scaleR,
                radarTop + b.gy * scaleR,
                radarLeft + (b.gx + b.def.footprint) * scaleR,
                radarTop + (b.gy + b.def.footprint) * scaleR,
                hpFillPaint
            )
        }
        for (u in world.units) {
            if (!u.isAlive) continue
            hpFillPaint.color = if (u.owner == "player") Color.CYAN else Color.RED
            canvas.drawCircle(radarLeft + u.x * scaleR, radarTop + u.y * scaleR, dp(1.8f), hpFillPaint)
        }
        val (cgx, cgy) = screenToWorld(mapViewportW * 0.5f, (hudHeight + mapViewportH) * 0.5f)
        val camRx = (radarLeft + cgx * scaleR).coerceIn(radarRect.left + dp(6f), radarRect.right - dp(6f))
        val camRy = (radarTop + cgy * scaleR).coerceIn(radarRect.top + dp(5f), radarRect.bottom - dp(5f))
        canvas.drawRect(camRx - dp(8f), camRy - dp(5f), camRx + dp(8f), camRy + dp(5f), previewStroke)
    }

    private fun currentTabItems(): List<Any> = when (activeTab) {
        0 -> catalog.buildingsFor(world.playerFaction).filter { it.role != "defense" && it.role != "hq" }
        1 -> catalog.buildingsFor(world.playerFaction).filter { it.role == "defense" }
        2 -> catalog.infantryFor(world.playerFaction)
        else -> catalog.vehiclesFor(world.playerFaction)
    }

    private fun drawCameoCard(canvas: Canvas, r: RectF, item: Any) {
        val cameoPath = when (item) {
            is BuildingDef -> item.cameoPath
            is com.ra2mobile.port.data.InfantryDef -> item.cameoPath
            is com.ra2mobile.port.data.VehicleDef -> item.cameoPath
            else -> ""
        }
        val cost = when (item) {
            is BuildingDef -> item.cost
            is com.ra2mobile.port.data.InfantryDef -> item.cost
            is com.ra2mobile.port.data.VehicleDef -> item.cost
            else -> 0
        }

        val bmp = catalog.getBitmap(cameoPath)
        if (bmp != null) {
            canvas.drawBitmap(bmp, null, r, bmpPaint)
        } else {
            canvas.drawRect(r, uiTabPaint)
        }

        canvas.drawRect(r, if (pendingBuilding != null && item == pendingBuilding) selectPaint else uiBorderPaint)

        val badgeW = dp(40f)
        val badgeH = dp(16f)
        canvas.drawRect(r.right - badgeW, r.top, r.right, r.top + badgeH, hpBgPaint)
        costTextPaint.color = if (world.playerCredits >= cost) Color.rgb(255, 230, 90) else Color.rgb(255, 90, 90)
        canvas.drawText("$$cost", r.right - badgeW / 2f, r.top + dp(12f), costTextPaint)
    }

    /**
     * Panel inferior ergonómico para modo VERTICAL (Portrait):
     * 4 pestañas arriba + fila de cameos grandes abajo al alcance del pulgar.
     */
    private fun drawBottomCommandBar(canvas: Canvas) {
        val topY = mapViewportH
        val w = width.toFloat()
        canvas.drawRect(0f, topY, w, height.toFloat(), uiBgPaint)
        canvas.drawLine(0f, topY, w, topY, uiBorderPaint)

        val pad = dp(8f)
        val tabH = dp(34f)
        val labels = listOf("EDIF", "DEF", "INF", "VEH")
        val tabW = (w - pad * 2f) / labels.size
        val newTabRects = ArrayList<RectF>(labels.size)
        for (i in labels.indices) {
            val r = RectF(pad + i * tabW, topY + dp(6f), pad + (i + 1) * tabW - dp(4f), topY + dp(6f) + tabH)
            newTabRects.add(r)
            canvas.drawRect(r, if (activeTab == i) uiTabActivePaint else uiTabPaint)
            canvas.drawText(labels[i], r.centerX(), r.centerY() + dp(4f), if (activeTab == i) btnBlackCenterPaint else btnWhiteCenterPaint)
        }
        tabRectsSnapshot = newTabRects

        // Fila horizontal deslizable de cameos grandes
        val items = currentTabItems()
        val rowTop = topY + dp(6f) + tabH + dp(8f)
        val rowH = (height - rowTop - dp(8f)).coerceAtLeast(dp(60f))
        val cellW = (rowH * 1.25f).coerceIn(dp(76f), dp(104f))
        val gap = dp(6f)
        val contentW = items.size * cellW + max(0, items.size - 1) * gap
        val availW = w - pad * 2f
        maxCameoScroll = max(0f, contentW - availW)
        cameoScroll = cameoScroll.coerceIn(0f, maxCameoScroll)

        val startX = if (contentW < availW) (w - contentW) * 0.5f else pad - cameoScroll
        val newCameoRects = ArrayList<Pair<RectF, Any>>(items.size)
        canvas.save()
        canvas.clipRect(pad, rowTop, w - pad, rowTop + rowH)
        for ((idx, item) in items.withIndex()) {
            val x0 = startX + idx * (cellW + gap)
            val r = RectF(x0, rowTop, x0 + cellW, rowTop + rowH)
            if (r.right < pad || r.left > w - pad) continue
            newCameoRects.add(r to item)
            drawCameoCard(canvas, r, item)
        }
        canvas.restore()
        cameoRectsSnapshot = newCameoRects
    }

    /**
     * Panel lateral derecho clásico para modo HORIZONTAL (Landscape).
     */
    private fun drawRightSidebar(canvas: Canvas) {
        val leftX = mapViewportW
        val rightX = width.toFloat()
        canvas.drawRect(leftX, 0f, rightX, height.toFloat(), uiBgPaint)
        canvas.drawLine(leftX, 0f, leftX, height.toFloat(), uiBorderPaint)

        val (pProd, pCons) = world.getPlayerPower()
        canvas.drawText("$ ${world.playerCredits}", leftX + sidebarWidth / 2f, dp(22f), creditTextPaint)
        powerTextPaint.color = if (pProd >= pCons) Color.rgb(80, 240, 100) else Color.rgb(255, 80, 80)
        canvas.drawText("ENERGÍA: $pProd / $pCons", leftX + sidebarWidth / 2f, dp(38f), powerTextPaint)

        val radarSize = min(sidebarWidth - dp(20f), height * 0.28f)
        val radarLeft = leftX + (sidebarWidth - radarSize) / 2f
        val radarTop = dp(46f)
        drawRadarAt(canvas, radarLeft, radarTop, radarSize)

        val tabsTop = radarTop + radarSize + dp(8f)
        val tabH = dp(34f)
        val labels = listOf("EDIF", "DEF", "INF", "VEH")
        val sidePad = dp(8f)
        val tabW = (sidebarWidth - sidePad * 2f) / labels.size
        val newTabRects = ArrayList<RectF>(labels.size)
        for (i in labels.indices) {
            val r = RectF(leftX + sidePad + i * tabW, tabsTop, leftX + sidePad + (i + 1) * tabW - dp(2f), tabsTop + tabH)
            newTabRects.add(r)
            canvas.drawRect(r, if (activeTab == i) uiTabActivePaint else uiTabPaint)
            canvas.drawText(labels[i], r.centerX(), r.centerY() + dp(4f), if (activeTab == i) btnBlackCenterPaint else btnWhiteCenterPaint)
        }
        tabRectsSnapshot = newTabRects

        val items = currentTabItems()
        val gridTop = tabsTop + tabH + dp(8f)
        val cols = 2
        val gap = dp(6f)
        val cellW = (sidebarWidth - sidePad * 2f - gap) / cols
        val cellH = cellW * 0.78f
        val rows = (items.size + cols - 1) / cols
        val contentH = rows * cellH + max(0, rows - 1) * gap
        val availH = height - gridTop - dp(6f)
        maxCameoScroll = max(0f, contentH - availH)
        cameoScroll = cameoScroll.coerceIn(0f, maxCameoScroll)

        val newCameoRects = ArrayList<Pair<RectF, Any>>(items.size)
        canvas.save()
        canvas.clipRect(leftX, gridTop, rightX, height - dp(4f))
        for ((idx, item) in items.withIndex()) {
            val col = idx % cols
            val row = idx / cols
            val x0 = leftX + sidePad + col * (cellW + gap)
            val y0 = gridTop + row * (cellH + gap) - cameoScroll
            val r = RectF(x0, y0, x0 + cellW, y0 + cellH)
            if (r.bottom < gridTop || r.top > height) continue
            newCameoRects.add(r to item)
            drawCameoCard(canvas, r, item)
        }
        canvas.restore()
        cameoRectsSnapshot = newCameoRects
    }

    private fun jumpCameraFromRadar(x: Float, y: Float) {
        val normX = ((x - radarRect.left) / max(1f, radarRect.width())).coerceIn(0f, 1f)
        val normY = ((y - radarRect.top) / max(1f, radarRect.height())).coerceIn(0f, 1f)
        centerCameraOn(normX * world.mapSize, normY * world.mapSize)
    }

    private fun isInsideCommandPanel(x: Float, y: Float): Boolean =
        if (isPortrait) y >= mapViewportH else x >= mapViewportW

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        if (isPaused) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                when {
                    pauseResumeRect.contains(x, y) -> isPaused = false
                    pauseRestartRect.contains(x, y) -> {
                        inputQueue.add {
                            world = GameWorld(catalog, playerFaction)
                            orderMarkers.clear()
                            pendingBuilding = null
                            previewGx = -1
                            previewGy = -1
                            centerCameraOn(5.5f, 5.5f)
                            isPaused = false
                        }
                    }
                    pauseExitRect.contains(x, y) -> {
                        isPaused = false
                        onExitToMenu()
                    }
                }
            }
            return true
        }

        scaleDetector.onTouchEvent(event)
        if (isScaling) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                lastTouchX = x
                lastTouchY = y
                camVelX = 0f
                camVelY = 0f
                isDragging = false
                isBoxSelecting = false
                longPressActive = false
                isScrollingCameos = false
                isDraggingRadar = radarRect.contains(x, y)

                if (isDraggingRadar) {
                    jumpCameraFromRadar(x, y)
                    return true
                }

                // Long-press en botones de Grupo (1)(2)(3) para guardar escuadrón
                pressedGroupNum = when {
                    tacGrp1Rect.contains(x, y) -> 1
                    tacGrp2Rect.contains(x, y) -> 2
                    tacGrp3Rect.contains(x, y) -> 3
                    else -> 0
                }
                if (pressedGroupNum in 1..3) {
                    uiHandler.removeCallbacks(groupSaveRunnable)
                    uiHandler.postDelayed(groupSaveRunnable, 350L)
                    return true
                }

                // Programar long-press (~260ms) para abrir recuadro de selección en el mapa
                if (!isInsideCommandPanel(x, y) && y > hudHeight && pendingBuilding == null) {
                    uiHandler.removeCallbacks(longPressRunnable)
                    uiHandler.postDelayed(longPressRunnable, 260L)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDraggingRadar) {
                    jumpCameraFromRadar(x, y)
                    return true
                }
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                if (!isDragging && hypot((x - downX).toDouble(), (y - downY).toDouble()) > dragThresholdPx) {
                    isDragging = true
                    if (!longPressActive) {
                        uiHandler.removeCallbacks(longPressRunnable)
                    }
                    uiHandler.removeCallbacks(groupSaveRunnable)
                }
                if (isInsideCommandPanel(x, y)) {
                    if (isDragging && maxCameoScroll > 0f) {
                        isScrollingCameos = true
                        cameoScroll = (cameoScroll - if (isPortrait) dx else dy).coerceIn(0f, maxCameoScroll)
                    }
                } else {
                    if (longPressActive || (boxSelectMode && isDragging && downY > hudHeight)) {
                        isBoxSelecting = true
                        selectionBox.set(min(downX, x), min(downY, y), max(downX, x), max(downY, y))
                    } else if (isDragging) {
                        // Arrastrar siempre mueve la cámara libremente (incluso colocando edificios)
                        val moveX = dx * 1.35f
                        val moveY = dy * 1.35f
                        camX += moveX
                        camY += moveY
                        camVelX = moveX
                        camVelY = moveY
                    }
                }
                lastTouchX = x
                lastTouchY = y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                uiHandler.removeCallbacks(longPressRunnable)
                uiHandler.removeCallbacks(groupSaveRunnable)
                if (pressedGroupNum < 0) {
                    // Ya se guardó el grupo por long-press
                    pressedGroupNum = 0
                    return true
                }
                pressedGroupNum = 0
                if (isScrollingCameos) {
                    isScrollingCameos = false
                    return true
                }
                if (isDraggingRadar) {
                    isDraggingRadar = false
                    return true
                }
                if (isBoxSelecting) {
                    isBoxSelecting = false
                    longPressActive = false
                    val boxCopy = RectF(selectionBox)
                    inputQueue.add {
                        var selectedCount = 0
                        for (u in world.units) {
                            if (u.owner == "player" && u.isAlive && !u.isHarvester) {
                                val (ux, uy) = worldToScreen(u.x, u.y)
                                u.selected = boxCopy.contains(ux, uy)
                                if (u.selected) selectedCount++
                            } else {
                                u.selected = false
                            }
                        }
                        world.statusMessage = "Recuadro: $selectedCount unidad(es) seleccionada(s)."
                    }
                    return true
                }
                longPressActive = false
                if (!isDragging && event.actionMasked == MotionEvent.ACTION_UP) {
                    handleTapFast(x, y)
                }
            }
        }
        return true
    }

    private fun handleTapFast(x: Float, y: Float) {
        // 1. Barra superior: PAUSA, BASE, MODO, EJÉRCITO
        if (pauseBtnRect.contains(x, y)) {
            isPaused = true
            return
        }
        if (homeBtnRect.contains(x, y)) {
            inputQueue.add {
                val hq = world.buildings.firstOrNull { it.owner == "player" && it.isAlive }
                if (hq != null) centerCameraOn(hq.centerX, hq.centerY) else centerCameraOn(5.5f, 5.5f)
            }
            return
        }
        if (!modeToggleBtnRect.isEmpty && modeToggleBtnRect.contains(x, y)) {
            boxSelectMode = !boxSelectMode
            val msg = if (boxSelectMode) "Modo SELECCIÓN activo." else "Modo CÁMARA (mantén presionado para recuadro)."
            inputQueue.add { world.statusMessage = msg }
            return
        }
        if (selectAllBtnRect.contains(x, y)) {
            inputQueue.add {
                var count = 0
                for (u in world.units) {
                    val pick = u.owner == "player" && !u.isHarvester
                    u.selected = pick
                    if (pick) count++
                }
                world.statusMessage = "Seleccionadas $count unidades."
            }
            return
        }

        // 2. Barra de Comandos Tácticos (esquina inferior izquierda) + Cancelar construcción
        if (tacInfRect.contains(x, y)) {
            inputQueue.add {
                var cnt = 0
                for (u in world.units) {
                    val pick = u.owner == "player" && u.isAlive && !u.isVehicle
                    u.selected = pick
                    if (pick) cnt++
                }
                world.statusMessage = "Infantería seleccionada: $cnt"
            }
            return
        }
        if (tacVehRect.contains(x, y)) {
            inputQueue.add {
                var cnt = 0
                for (u in world.units) {
                    val pick = u.owner == "player" && u.isAlive && u.isVehicle && !u.isHarvester
                    u.selected = pick
                    if (pick) cnt++
                }
                world.statusMessage = "Vehículos seleccionados: $cnt"
            }
            return
        }
        if (tacAllRect.contains(x, y)) {
            inputQueue.add {
                var cnt = 0
                for (u in world.units) {
                    val pick = u.owner == "player" && u.isAlive && !u.isHarvester
                    u.selected = pick
                    if (pick) cnt++
                }
                world.statusMessage = "Todo el ejército: $cnt"
            }
            return
        }
        if (tacHomeRect.contains(x, y)) {
            inputQueue.add {
                val hq = world.buildings.firstOrNull { it.owner == "player" && it.isAlive }
                if (hq != null) centerCameraOn(hq.centerX, hq.centerY) else centerCameraOn(5.5f, 5.5f)
            }
            return
        }
        val tappedGrp = when {
            tacGrp1Rect.contains(x, y) -> 1
            tacGrp2Rect.contains(x, y) -> 2
            tacGrp3Rect.contains(x, y) -> 3
            else -> 0
        }
        if (tappedGrp in 1..3) {
            val nowMs = System.currentTimeMillis()
            val dbl = (tappedGrp == lastGroupTapNum && nowMs - lastGroupTapMs < 380L)
            lastGroupTapNum = tappedGrp
            lastGroupTapMs = nowMs
            inputQueue.add {
                var cnt = 0
                var sumX = 0f
                var sumY = 0f
                for (u in world.units) {
                    val pick = u.owner == "player" && u.isAlive && u.controlGroup == tappedGrp
                    u.selected = pick
                    if (pick) {
                        cnt++
                        sumX += u.x
                        sumY += u.y
                    }
                }
                if (cnt > 0 && dbl) centerCameraOn(sumX / cnt, sumY / cnt)
                world.statusMessage = if (cnt > 0) "Grupo ($tappedGrp): $cnt unidad(es)." else "Grupo ($tappedGrp) vacío (mantén pulsado para guardar)."
            }
            return
        }
        if (tacScatterRect.contains(x, y)) {
            inputQueue.add { world.scatterSelectedUnits() }
            return
        }
        if (tacStopRect.contains(x, y)) {
            inputQueue.add {
                for (u in world.units) {
                    if (u.owner == "player" && u.selected) {
                        u.hasMoveOrder = false
                        u.attackTargetUnitId = null
                        u.attackTargetBuildingId = null
                    }
                }
                world.statusMessage = "Unidades detenidas."
            }
            return
        }
        if (tacClearRect.contains(x, y)) {
            inputQueue.add {
                for (u in world.units) u.selected = false
                world.statusMessage = "Selección limpiada."
            }
            return
        }
        if (zoomInBtnRect.contains(x, y)) {
            applyCenteredZoom((zoom * 1.25f).coerceIn(0.60f, 3.20f), mapViewportW * 0.5f, (hudHeight + mapViewportH) * 0.5f)
            return
        }
        if (zoomOutBtnRect.contains(x, y)) {
            applyCenteredZoom((zoom / 1.25f).coerceIn(0.60f, 3.20f), mapViewportW * 0.5f, (hudHeight + mapViewportH) * 0.5f)
            return
        }
        if (pendingBuilding != null && cancelBuildRect.contains(x, y)) {
            pendingBuilding = null
            previewGx = -1
            previewGy = -1
            inputQueue.add { world.statusMessage = "Construcción cancelada." }
            return
        }

        // 3. Panel de comandos (Inferior en vertical / Lateral derecho en horizontal)
        if (isInsideCommandPanel(x, y)) {
            for ((idx, r) in tabRectsSnapshot.withIndex()) {
                if (r.contains(x, y)) {
                    activeTab = idx
                    cameoScroll = 0f
                    return
                }
            }
            for ((r, item) in cameoRectsSnapshot) {
                if (r.contains(x, y)) {
                    when (item) {
                        is BuildingDef -> {
                            pendingBuilding = item
                            val (cgx, cgy) = screenToWorld(mapViewportW * 0.5f, (hudHeight + mapViewportH) * 0.5f)
                            previewGx = cgx.toInt()
                            previewGy = cgy.toInt()
                            lastBuildTapMs = 0L
                            inputQueue.add { world.statusMessage = "1 toque = ubicar | Doble toque = construir ${item.name}" }
                        }
                        is com.ra2mobile.port.data.InfantryDef -> inputQueue.add { world.trainPlayerInfantry(item) }
                        is com.ra2mobile.port.data.VehicleDef -> inputQueue.add { world.trainPlayerVehicle(item) }
                    }
                    return
                }
            }
            return
        }

        // Construcción con 1 toque (ubicar) y doble toque (construir)
        if (pendingBuilding != null && y > hudHeight) {
            val bDef = pendingBuilding!!
            val (gxF, gyF) = screenToWorld(x, y)
            val gxInt = gxF.toInt()
            val gyInt = gyF.toInt()
            val nowMs = System.currentTimeMillis()
            val nearPrev = abs(gxInt - lastBuildGx) <= 2 && abs(gyInt - lastBuildGy) <= 2
            val isDoubleBuildTap = nearPrev && (nowMs - lastBuildTapMs < 480L)

            if (isDoubleBuildTap) {
                val placeX = previewGx.takeIf { it >= 0 } ?: gxInt
                val placeY = previewGy.takeIf { it >= 0 } ?: gyInt
                lastBuildTapMs = 0L
                inputQueue.add {
                    if (world.buildPlayerBuilding(bDef, placeX, placeY)) {
                        pendingBuilding = null
                        previewGx = -1
                        previewGy = -1
                    }
                }
            } else {
                previewGx = gxInt
                previewGy = gyInt
                lastBuildGx = gxInt
                lastBuildGy = gyInt
                lastBuildTapMs = nowMs
                inputQueue.add { world.statusMessage = "Doble toque aquí para construir ${bDef.name}" }
            }
            return
        }

        // 4. Toque normal o doble toque en el mapa isométrico
        val (gx, gy) = screenToWorld(x, y)
        val nowMs = System.currentTimeMillis()
        inputQueue.add {
            val tappedEnemyUnit = world.units.firstOrNull {
                it.owner != "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.5
            }
            val tappedEnemyBuilding = world.buildings.firstOrNull {
                it.owner != "player" && it.isAlive &&
                    abs(it.centerX - gx) <= it.def.footprint * 0.65f &&
                    abs(it.centerY - gy) <= it.def.footprint * 0.65f
            }

            val selectedUnits = world.units.filter { it.owner == "player" && it.selected && it.isAlive }
            if ((tappedEnemyUnit != null || tappedEnemyBuilding != null) && selectedUnits.isNotEmpty()) {
                for (u in selectedUnits) {
                    u.attackTargetUnitId = tappedEnemyUnit?.uid
                    u.attackTargetBuildingId = tappedEnemyBuilding?.uid
                    u.hasMoveOrder = false
                }
                val tx = tappedEnemyUnit?.x ?: tappedEnemyBuilding!!.centerX
                val ty = tappedEnemyUnit?.y ?: tappedEnemyBuilding!!.centerY
                orderMarkers.add(OrderMarker(tx, ty, isAttack = true))
                world.statusMessage = "¡Atacando objetivo!"
                return@add
            }

            val tappedOwn = world.units.firstOrNull {
                it.owner == "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.5
            }
            if (tappedOwn != null) {
                val isDoubleTap = (tappedOwn.uid == lastTapUnitId && nowMs - lastTapTimeMs < 380L)
                lastTapUnitId = tappedOwn.uid
                lastTapTimeMs = nowMs

                if (isDoubleTap) {
                    // Doble toque: seleccionar todas las unidades del mismo tipo visibles en pantalla
                    val targetTypeId = if (tappedOwn.isVehicle) tappedOwn.vehicleDef?.id else tappedOwn.infantryDef?.id
                    var cnt = 0
                    for (u in world.units) {
                        val sameType = u.owner == "player" && u.isAlive &&
                            (if (u.isVehicle) u.vehicleDef?.id else u.infantryDef?.id) == targetTypeId
                        if (sameType) {
                            val (ux, uy) = worldToScreen(u.x, u.y)
                            val visible = ux in 0f..mapViewportW && uy in hudHeight..mapViewportH
                            u.selected = visible
                            if (visible) cnt++
                        } else {
                            u.selected = false
                        }
                    }
                    world.statusMessage = "Doble toque: $cnt unidades del mismo tipo."
                } else {
                    for (u in world.units) u.selected = (u.uid == tappedOwn.uid)
                    world.statusMessage = "Unidad seleccionada (doble toque = todas iguales)."
                }
                return@add
            }

            if (selectedUnits.isNotEmpty()) {
                val cols = max(1, kotlin.math.ceil(kotlin.math.sqrt(selectedUnits.size.toDouble())).toInt())
                for ((idx, u) in selectedUnits.withIndex()) {
                    val ox = (idx % cols - cols / 2f) * 1.1f
                    val oy = (idx / cols - cols / 2f) * 1.1f
                    u.targetX = (gx + ox).coerceIn(1f, world.mapSize - 2f)
                    u.targetY = (gy + oy).coerceIn(1f, world.mapSize - 2f)
                    u.hasMoveOrder = true
                    u.attackTargetUnitId = null
                    u.attackTargetBuildingId = null
                }
                orderMarkers.add(OrderMarker(gx, gy, isAttack = false))
                world.statusMessage = "Moviendo ${selectedUnits.size} unidad(es)."
            }
        }
    }
}
