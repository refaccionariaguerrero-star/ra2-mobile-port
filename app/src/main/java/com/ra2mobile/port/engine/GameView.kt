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
 * Motor gráfico isométrico en tiempo real (SurfaceView a 60 FPS) + Barra Lateral (Sidebar)
 * adaptable en dp para celular, cola táctil sin bloqueos (respuesta instantánea),
 * menú de pausa, mini-radar interactivo, explosiones .SHP animadas y audio SoundPool.
 */
class GameView(
    context: Context,
    private val catalog: GameCatalog,
    private val playerFaction: String,
    private val onExitToMenu: () -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var world = GameWorld(catalog, playerFaction)

    // Cola lock-free: onTouchEvent nunca espera al hilo de render/VSync
    private val inputQueue = ConcurrentLinkedQueue<() -> Unit>()

    @Volatile
    private var running = false
    @Volatile
    private var isPaused = false
    private var renderThread: Thread? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // Audio de combate real (SoundPool)
    private val soundPool: SoundPool
    private val soundIds = HashMap<String, Int>()
    private val lastSoundMs = HashMap<String, Long>()

    // Cámara isométrica
    @Volatile private var camX = 0f
    @Volatile private var camY = 120f
    @Volatile private var zoom = 1.45f

    private val tileW = 92f
    private val tileH = 46f

    // Terreno isométrico texturizado pre-renderizado (elimina el efecto cuadrícula y acelera a 60 FPS)
    private var terrainBitmap: Bitmap? = null
    private val terrainScale = 0.65f
    private val terrainWorldW = 32f * tileW
    private val terrainWorldH = 32f * tileH
    private val zoomInBtnRect = RectF()
    private val zoomOutBtnRect = RectF()

    // Dimensiones adaptables en dp
    private var sidebarWidth = dp(220f)
    private var hudHeight = dp(42f)

    // Estado de la barra lateral derecha
    @Volatile private var activeTab = 0 // 0=EDIF, 1=DEF, 2=INF, 3=VEH
    @Volatile private var pendingBuilding: BuildingDef? = null
    @Volatile private var previewGx: Int = -1
    @Volatile private var previewGy: Int = -1

    // Modos táctiles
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

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                val newZoom = (zoom * detector.scaleFactor).coerceIn(0.60f, 3.20f)
                if (newZoom != oldZoom) {
                    val fx = detector.focusX
                    val fy = detector.focusY
                    val ratio = newZoom / oldZoom
                    camX = fx - (fx - camX) * ratio
                    camY = fy - (fy - camY) * ratio
                    zoom = newZoom
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    // Pinceles pre-asignados (cero asignaciones por frame)
    private val grassPaint0 = Paint().apply { color = Color.rgb(64, 96, 50); style = Paint.Style.FILL }
    private val grassPaint1 = Paint().apply { color = Color.rgb(86, 90, 56); style = Paint.Style.FILL }
    private val grassPaint2 = Paint().apply { color = Color.rgb(54, 84, 44); style = Paint.Style.FILL }
    private val roadPaint = Paint().apply { color = Color.rgb(104, 98, 84); style = Paint.Style.FILL }
    private val subtleGrid = Paint().apply { color = Color.argb(14, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f }

    private val shadowPaint = Paint().apply { color = Color.argb(95, 10, 14, 10); style = Paint.Style.FILL }
    private val oreBasePaint = Paint().apply { color = Color.rgb(175, 130, 24); style = Paint.Style.FILL }
    private val oreMidPaint = Paint().apply { color = Color.rgb(232, 188, 44); style = Paint.Style.FILL }
    private val oreSparkPaint = Paint().apply { color = Color.rgb(255, 242, 150); style = Paint.Style.FILL }
    private val treeTrunkPaint = Paint().apply { color = Color.rgb(78, 52, 30); style = Paint.Style.FILL }
    private val treeLeafPaint = Paint().apply { color = Color.rgb(34, 72, 34); style = Paint.Style.FILL }
    private val treeHighlightPaint = Paint().apply { color = Color.rgb(54, 102, 46); style = Paint.Style.FILL }
    private val rockPaint = Paint().apply { color = Color.rgb(112, 114, 118); style = Paint.Style.FILL }
    private val rockLightPaint = Paint().apply { color = Color.rgb(148, 150, 154); style = Paint.Style.FILL }

    private val selectPaint = Paint().apply { color = Color.rgb(80, 255, 110); style = Paint.Style.STROKE; strokeWidth = dp(2f) }
    private val selectFillPaint = Paint().apply { color = Color.argb(45, 80, 255, 110); style = Paint.Style.FILL }
    private val previewValidFill = Paint().apply { color = Color.argb(95, 60, 235, 95); style = Paint.Style.FILL }
    private val previewInvalidFill = Paint().apply { color = Color.argb(105, 245, 55, 55); style = Paint.Style.FILL }
    private val previewStroke = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(1.5f) }
    private val ghostBmpPaint = Paint().apply { isFilterBitmap = true; alpha = 170 }

    private val hpBgPaint = Paint().apply { color = Color.argb(195, 15, 15, 15); style = Paint.Style.FILL }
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
    private val uiDangerBtnPaint = Paint().apply { color = Color.rgb(155, 42, 42); style = Paint.Style.FILL }

    // Pinceles de texto pre-asignados en dp
    private val hudMsgPaint = Paint().apply { color = Color.rgb(255, 225, 100); textSize = dp(12f); typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
    private val btnWhiteCenterPaint = Paint().apply { color = Color.WHITE; textSize = dp(11.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val btnBlackCenterPaint = Paint().apply { color = Color.BLACK; textSize = dp(11.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val creditTextPaint = Paint().apply { color = Color.rgb(255, 220, 60); textSize = dp(16f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val powerTextPaint = Paint().apply { textSize = dp(11f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val costTextPaint = Paint().apply { textSize = dp(10.5f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val pauseTitlePaint = Paint().apply { color = Color.rgb(255, 215, 70); textSize = dp(20f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val pauseBtnTextPaint = Paint().apply { color = Color.WHITE; textSize = dp(14f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    private val resultBigPaint = Paint().apply { textSize = dp(28f); typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true }

    private val diamondPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()

    // Regiones clicables (copia inmutable por frame para lectura segura desde UI thread)
    @Volatile private var cameoRectsSnapshot: List<Pair<RectF, Any>> = emptyList()
    @Volatile private var tabRectsSnapshot: List<RectF> = emptyList()
    private val radarRect = RectF()
    private val pauseBtnRect = RectF()
    private val modeToggleBtnRect = RectF()
    private val selectAllBtnRect = RectF()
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
        soundPool.release()
    }

    private fun recalcLayout(w: Int) {
        sidebarWidth = (w * 0.27f).coerceIn(dp(195f), dp(270f))
        hudHeight = dp(42f)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        recalcLayout(width)
        if (terrainBitmap == null) {
            terrainBitmap = buildTexturedTerrainBitmap()
        }
        centerCameraOn(5.5f, 5.5f)
        resumeLoop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        recalcLayout(width)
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

            // Procesar todas las acciones táctiles pendientes sin bloquear UI thread
            while (true) {
                val action = inputQueue.poll() ?: break
                action()
            }

            if (!isPaused) {
                world.update(dt)
                flushSounds()
            }

            val canvas = holder.lockCanvas()
            if (canvas != null) {
                try {
                    drawFrame(canvas)
                } finally {
                    holder.unlockCanvasAndPost(canvas)
                }
            }

            // Respiro breve si el frame fue muy rápido (~60 FPS)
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
        camX += (width - sidebarWidth) * 0.5f - sx
        camY += height * 0.5f - sy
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

        val mapViewportW = width - sidebarWidth
        canvas.save()
        canvas.clipRect(0f, 0f, mapViewportW, height.toFloat())

        drawIsometricTerrain(canvas, mapViewportW)
        drawBuildingPlacementPreview(canvas)
        drawEntitiesDepthSorted(canvas)
        drawProjectilesAndExplosions(canvas)

        if (isBoxSelecting) {
            canvas.drawRect(selectionBox, selectFillPaint)
            canvas.drawRect(selectionBox, selectPaint)
        }

        drawZoomButtons(canvas)
        drawHudBanner(canvas, mapViewportW)
        canvas.restore()

        drawSidebar(canvas, mapViewportW)

        // Overlay de Pausa
        if (isPaused) {
            drawPauseOverlay(canvas)
        } else {
            // Mensaje de Victoria / Derrota
            world.matchResult?.let { res ->
                canvas.drawRect(0f, 0f, mapViewportW, height.toFloat(), uiOverlayPaint)
                resultBigPaint.color = if (res == "VICTORY") Color.rgb(90, 255, 110) else Color.rgb(255, 80, 80)
                canvas.drawText(
                    if (res == "VICTORY") "¡MISIÓN CUMPLIDA!" else "MISIÓN FALLIDA",
                    mapViewportW / 2f,
                    height / 2f,
                    resultBigPaint
                )
            }
        }
    }

    private fun drawPauseOverlay(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), uiOverlayPaint)

        val panelW = dp(260f)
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
        canvas.drawText("↻  REINICIAR", pauseRestartRect.centerX(), pauseRestartRect.centerY() + dp(5f), btnBlackCenterPaint.apply { textSize = dp(14f) })
        btnBlackCenterPaint.textSize = dp(11.5f)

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

        // Ruido determinista rápido para terreno orgánico estilo Red Alert 2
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

                // Capas de ruido suave + micro-textura pixel-art
                val macro = smoothNoise(gx * 0.35f, gy * 0.35f)
                val mid = smoothNoise(gx * 1.4f, gy * 1.4f)
                val grain = hash2(px shr 1, py shr 1)

                // Camino orgánico diagonal entre ambas bases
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
                    // Mezcla orgánica de pasto verde oliva, pradera y parches de tierra seca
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

                // Borde suave oscuro en las orillas del mapa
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

    private fun drawZoomButtons(canvas: Canvas) {
        val pad = dp(10f)
        val btnSize = dp(40f)
        val bottom = height - pad
        zoomOutBtnRect.set(pad, bottom - btnSize, pad + btnSize, bottom)
        zoomInBtnRect.set(pad + btnSize + dp(8f), bottom - btnSize, pad + btnSize * 2f + dp(8f), bottom)

        canvas.drawRect(zoomOutBtnRect, uiBgPaint)
        canvas.drawRect(zoomOutBtnRect, uiBorderPaint)
        canvas.drawText("−", zoomOutBtnRect.centerX(), zoomOutBtnRect.centerY() + dp(7f), pauseTitlePaint)

        canvas.drawRect(zoomInBtnRect, uiBgPaint)
        canvas.drawRect(zoomInBtnRect, uiBorderPaint)
        canvas.drawText("+", zoomInBtnRect.centerX(), zoomInBtnRect.centerY() + dp(7f), pauseTitlePaint)
    }

    private fun drawIsometricTerrain(canvas: Canvas, viewportW: Float) {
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
                    if (cx + hw < 0 || cx - hw > viewportW || cy + hh < 0 || cy - hh > height) continue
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
                val dir = u.facingDir.coerceIn(0, 7)
                srcRect.set(dir * fs, 0, (dir + 1) * fs, fs)
                val drawS = 96f * zoom
                dstRect.set(cx - drawS / 2f, cy - drawS * 0.6f, cx + drawS / 2f, cy + drawS * 0.4f)
                canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
                drawHealthBar(canvas, cx, dstRect.top - dp(3f), 52f * zoom, u.hp, u.maxHp, u.owner == "player")
            } else {
                val drawH = 56f * zoom
                val drawW = drawH * (bmp.width.toFloat() / max(1, bmp.height))
                dstRect.set(cx - drawW / 2f, cy - drawH * 0.85f, cx + drawW / 2f, cy + drawH * 0.15f)
                canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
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

    private fun drawHudBanner(canvas: Canvas, viewportW: Float) {
        canvas.drawRect(0f, 0f, viewportW, hudHeight, uiBgPaint)
        canvas.drawLine(0f, hudHeight, viewportW, hudHeight, uiBorderPaint)

        val pad = dp(5f)
        val btnTop = pad
        val btnBot = hudHeight - pad

        // Botón PAUSA (izquierda)
        val pauseW = dp(82f)
        pauseBtnRect.set(pad, btnTop, pad + pauseW, btnBot)
        canvas.drawRect(pauseBtnRect, uiPauseBtnPaint)
        canvas.drawRect(pauseBtnRect, uiBorderPaint)
        canvas.drawText("⏸ PAUSA", pauseBtnRect.centerX(), pauseBtnRect.centerY() + dp(4f), btnWhiteCenterPaint)

        // Botón SELEC. EJÉRCITO (derecha)
        val selAllW = dp(116f)
        selectAllBtnRect.set(viewportW - pad - selAllW, btnTop, viewportW - pad, btnBot)
        canvas.drawRect(selectAllBtnRect, uiTabActivePaint)
        canvas.drawText("EJÉRCITO", selectAllBtnRect.centerX(), selectAllBtnRect.centerY() + dp(4f), btnBlackCenterPaint)

        // Botón MODO CÁMARA / SELECCIÓN
        val modeW = dp(116f)
        modeToggleBtnRect.set(selectAllBtnRect.left - pad - modeW, btnTop, selectAllBtnRect.left - pad, btnBot)
        canvas.drawRect(modeToggleBtnRect, if (boxSelectMode) uiModeSelectPaint else uiTabPaint)
        canvas.drawRect(modeToggleBtnRect, uiBorderPaint)
        canvas.drawText(
            if (boxSelectMode) "SELECCIÓN" else "CÁMARA",
            modeToggleBtnRect.centerX(),
            modeToggleBtnRect.centerY() + dp(4f),
            btnWhiteCenterPaint
        )

        // Mensaje de estado entre Pausa y los botones derechos
        val msgLeft = pauseBtnRect.right + dp(10f)
        if (modeToggleBtnRect.left - msgLeft > dp(60f)) {
            canvas.save()
            canvas.clipRect(msgLeft, 0f, modeToggleBtnRect.left - dp(6f), hudHeight)
            val msg = if (pendingBuilding != null) {
                "COLOCAR: ${pendingBuilding!!.name}"
            } else {
                world.statusMessage
            }
            canvas.drawText(msg, msgLeft, hudHeight * 0.64f, hudMsgPaint)
            canvas.restore()
        }
    }

    private fun drawSidebar(canvas: Canvas, leftX: Float) {
        val rightX = width.toFloat()
        canvas.drawRect(leftX, 0f, rightX, height.toFloat(), uiBgPaint)
        canvas.drawLine(leftX, 0f, leftX, height.toFloat(), uiBorderPaint)

        // 1. Créditos y Energía
        val (pProd, pCons) = world.getPlayerPower()
        canvas.drawText("$ ${world.playerCredits}", leftX + sidebarWidth / 2f, dp(22f), creditTextPaint)

        powerTextPaint.color = if (pProd >= pCons) Color.rgb(80, 240, 100) else Color.rgb(255, 80, 80)
        canvas.drawText("ENERGÍA: $pProd / $pCons", leftX + sidebarWidth / 2f, dp(38f), powerTextPaint)

        // 2. Mini-radar interactivo más grande y cómodo
        val radarSize = min(sidebarWidth - dp(20f), height * 0.28f)
        val radarLeft = leftX + (sidebarWidth - radarSize) / 2f
        val radarTop = dp(46f)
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
        val (cgx, cgy) = screenToWorld(leftX * 0.5f, height * 0.5f)
        val camRx = (radarLeft + cgx * scaleR).coerceIn(radarRect.left + dp(6f), radarRect.right - dp(6f))
        val camRy = (radarTop + cgy * scaleR).coerceIn(radarRect.top + dp(5f), radarRect.bottom - dp(5f))
        canvas.drawRect(camRx - dp(8f), camRy - dp(5f), camRx + dp(8f), camRy + dp(5f), previewStroke)

        // 3. Pestañas grandes en dp (EDIF, DEF, INF, VEH)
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
            canvas.drawText(
                labels[i],
                r.centerX(),
                r.centerY() + dp(4f),
                if (activeTab == i) btnBlackCenterPaint else btnWhiteCenterPaint
            )
        }
        tabRectsSnapshot = newTabRects

        // 4. Cuadrícula de Cameos grandes en 2 columnas
        val items: List<Any> = when (activeTab) {
            0 -> catalog.buildingsFor(world.playerFaction).filter { it.role != "defense" && it.role != "hq" }
            1 -> catalog.buildingsFor(world.playerFaction).filter { it.role == "defense" }
            2 -> catalog.infantryFor(world.playerFaction)
            else -> catalog.vehiclesFor(world.playerFaction)
        }

        val gridTop = tabsTop + tabH + dp(8f)
        val cols = 2
        val gap = dp(6f)
        val cellW = (sidebarWidth - sidePad * 2f - gap) / cols
        val cellH = cellW * 0.78f
        val newCameoRects = ArrayList<Pair<RectF, Any>>(items.size)

        for ((idx, item) in items.withIndex()) {
            val col = idx % cols
            val row = idx / cols
            val x0 = leftX + sidePad + col * (cellW + gap)
            val y0 = gridTop + row * (cellH + gap)
            val r = RectF(x0, y0, x0 + cellW, y0 + cellH)
            if (r.bottom > height - dp(4f)) break
            newCameoRects.add(r to item)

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

            // Pastilla de costo en esquina superior derecha
            val badgeW = dp(42f)
            val badgeH = dp(16f)
            canvas.drawRect(r.right - badgeW, r.top, r.right, r.top + badgeH, hpBgPaint)
            costTextPaint.color = if (world.playerCredits >= cost) Color.rgb(255, 230, 90) else Color.rgb(255, 90, 90)
            canvas.drawText("$$cost", r.right - badgeW / 2f, r.top + dp(12f), costTextPaint)
        }
        cameoRectsSnapshot = newCameoRects
    }

    private fun jumpCameraFromRadar(x: Float, y: Float) {
        val normX = ((x - radarRect.left) / max(1f, radarRect.width())).coerceIn(0f, 1f)
        val normY = ((y - radarRect.top) / max(1f, radarRect.height())).coerceIn(0f, 1f)
        centerCameraOn(normX * world.mapSize, normY * world.mapSize)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        // Si está en pausa, solo responder a los 3 botones del menú de pausa (respuesta inmediata)
        if (isPaused) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                when {
                    pauseResumeRect.contains(x, y) -> isPaused = false
                    pauseRestartRect.contains(x, y) -> {
                        inputQueue.add {
                            world = GameWorld(catalog, playerFaction)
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

        val mapViewportW = width - sidebarWidth

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                lastTouchX = x
                lastTouchY = y
                isDragging = false
                isBoxSelecting = false
                isDraggingRadar = radarRect.contains(x, y)

                if (isDraggingRadar) {
                    jumpCameraFromRadar(x, y)
                    return true
                }

                if (pendingBuilding != null && x < mapViewportW && y > hudHeight) {
                    val (gx, gy) = screenToWorld(x, y)
                    previewGx = gx.toInt()
                    previewGy = gy.toInt()
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDraggingRadar) {
                    jumpCameraFromRadar(x, y)
                    return true
                }
                if (x < mapViewportW) {
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    if (!isDragging && hypot((x - downX).toDouble(), (y - downY).toDouble()) > dragThresholdPx) {
                        isDragging = true
                    }
                    if (pendingBuilding != null && y > hudHeight) {
                        val (gx, gy) = screenToWorld(x, y)
                        previewGx = gx.toInt()
                        previewGy = gy.toInt()
                    } else if (boxSelectMode && isDragging && downY > hudHeight) {
                        isBoxSelecting = true
                        selectionBox.set(min(downX, x), min(downY, y), max(downX, x), max(downY, y))
                    } else if (isDragging) {
                        camX += dx
                        camY += dy
                    }
                    lastTouchX = x
                    lastTouchY = y
                }
            }

            MotionEvent.ACTION_UP -> {
                if (isDraggingRadar) {
                    isDraggingRadar = false
                    return true
                }
                if (isBoxSelecting) {
                    isBoxSelecting = false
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
                if (pendingBuilding != null && x < mapViewportW && y > hudHeight) {
                    val bDef = pendingBuilding!!
                    val (gx, gy) = screenToWorld(x, y)
                    val gxInt = gx.toInt()
                    val gyInt = gy.toInt()
                    inputQueue.add {
                        val placed = world.buildPlayerBuilding(bDef, gxInt, gyInt)
                        if (placed) {
                            pendingBuilding = null
                            previewGx = -1
                            previewGy = -1
                        }
                    }
                    return true
                }
                if (!isDragging) {
                    // Respuesta inmediata para botones de UI; acciones del mundo van a inputQueue sin bloqueo
                    handleTapFast(x, y, mapViewportW)
                }
            }
        }
        return true
    }

    private fun handleTapFast(x: Float, y: Float, mapViewportW: Float) {
        // 1. Botón PAUSA (instantáneo)
        if (pauseBtnRect.contains(x, y)) {
            isPaused = true
            return
        }

        // 1b. Botones rápidos de Zoom + / -
        if (zoomInBtnRect.contains(x, y)) {
            applyCenteredZoom((zoom * 1.25f).coerceIn(0.60f, 3.20f), mapViewportW * 0.5f, height * 0.5f)
            return
        }
        if (zoomOutBtnRect.contains(x, y)) {
            applyCenteredZoom((zoom / 1.25f).coerceIn(0.60f, 3.20f), mapViewportW * 0.5f, height * 0.5f)
            return
        }

        // 2. Barra lateral derecha
        if (x >= mapViewportW) {
            pendingBuilding = null
            previewGx = -1
            previewGy = -1
            for ((idx, r) in tabRectsSnapshot.withIndex()) {
                if (r.contains(x, y)) {
                    activeTab = idx
                    return
                }
            }
            for ((r, item) in cameoRectsSnapshot) {
                if (r.contains(x, y)) {
                    when (item) {
                        is BuildingDef -> {
                            pendingBuilding = item
                            val (cgx, cgy) = screenToWorld(mapViewportW * 0.5f, height * 0.5f)
                            previewGx = cgx.toInt()
                            previewGy = cgy.toInt()
                            inputQueue.add { world.statusMessage = "Coloca en verde: ${item.name}" }
                        }
                        is com.ra2mobile.port.data.InfantryDef -> inputQueue.add { world.trainPlayerInfantry(item) }
                        is com.ra2mobile.port.data.VehicleDef -> inputQueue.add { world.trainPlayerVehicle(item) }
                    }
                    return
                }
            }
            return
        }

        // 3. Botón alternar MODO CÁMARA / SELECCIÓN
        if (modeToggleBtnRect.contains(x, y)) {
            boxSelectMode = !boxSelectMode
            val msg = if (boxSelectMode) "Modo SELECCIÓN: arrastra para elegir grupo." else "Modo CÁMARA: arrastra para mover mapa."
            inputQueue.add { world.statusMessage = msg }
            return
        }

        // 4. Botón EJÉRCITO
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

        // 5. Toque en el mapa isométrico
        val (gx, gy) = screenToWorld(x, y)
        inputQueue.add {
            val tappedEnemyUnit = world.units.firstOrNull {
                it.owner != "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.4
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
                world.statusMessage = "¡Atacando objetivo!"
                return@add
            }

            val tappedOwn = world.units.firstOrNull {
                it.owner == "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.4
            }
            if (tappedOwn != null) {
                for (u in world.units) u.selected = (u.uid == tappedOwn.uid)
                world.statusMessage = "Unidad seleccionada."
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
                world.statusMessage = "Moviendo ${selectedUnits.size} unidad(es)."
            }
        }
    }
}
