package com.ra2mobile.port.engine

import android.content.Context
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Motor gráfico isométrico en tiempo real (SurfaceView a 60 FPS) + Barra Lateral (Sidebar)
 * estilo Red Alert 2 con cameos reales, explosiones .SHP animadas, audio SoundPool,
 * mini-radar interactivo, vista previa de construcción y recuadro de selección táctil.
 */
class GameView(
    context: Context,
    private val catalog: GameCatalog,
    playerFaction: String
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private val world = GameWorld(catalog, playerFaction)
    private val worldLock = Any()

    @Volatile
    private var running = false
    private var renderThread: Thread? = null

    // Audio de combate real (SoundPool)
    private val soundPool: SoundPool
    private val soundIds = HashMap<String, Int>()
    private val lastSoundMs = HashMap<String, Long>()

    // Cámara isométrica (en píxeles de pantalla)
    private var camX = 0f
    private var camY = 120f
    private var zoom = 1.0f

    // Dimensiones base de celda isométrica
    private val tileW = 92f
    private val tileH = 46f

    // Estado de la barra lateral derecha (Sidebar RA2)
    private var sidebarWidth = 310f
    private var activeTab = 0 // 0=EDIF, 1=DEF, 2=INF, 3=VEH
    private var pendingBuilding: BuildingDef? = null
    private var previewGx: Int = -1
    private var previewGy: Int = -1

    // Modos táctiles: false = arrastrar mueve cámara, true = arrastrar hace recuadro de selección
    private var boxSelectMode = false
    private var isBoxSelecting = false
    private val selectionBox = RectF()
    private var isDraggingRadar = false

    // Controles táctiles
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var isScaling = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom = (zoom * detector.scaleFactor).coerceIn(0.55f, 1.85f)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    // Pinceles reutilizables
    private val grassPaint0 = Paint().apply { color = Color.rgb(64, 96, 50); style = Paint.Style.FILL }
    private val grassPaint1 = Paint().apply { color = Color.rgb(86, 90, 56); style = Paint.Style.FILL }
    private val grassPaint2 = Paint().apply { color = Color.rgb(54, 84, 44); style = Paint.Style.FILL }
    private val roadPaint = Paint().apply { color = Color.rgb(104, 98, 84); style = Paint.Style.FILL }
    private val subtleGrid = Paint().apply { color = Color.argb(16, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f }

    private val shadowPaint = Paint().apply { color = Color.argb(95, 10, 14, 10); style = Paint.Style.FILL }
    private val oreBasePaint = Paint().apply { color = Color.rgb(175, 130, 24); style = Paint.Style.FILL }
    private val oreMidPaint = Paint().apply { color = Color.rgb(232, 188, 44); style = Paint.Style.FILL }
    private val oreSparkPaint = Paint().apply { color = Color.rgb(255, 242, 150); style = Paint.Style.FILL }
    private val treeTrunkPaint = Paint().apply { color = Color.rgb(78, 52, 30); style = Paint.Style.FILL }
    private val treeLeafPaint = Paint().apply { color = Color.rgb(34, 72, 34); style = Paint.Style.FILL }
    private val treeHighlightPaint = Paint().apply { color = Color.rgb(54, 102, 46); style = Paint.Style.FILL }
    private val rockPaint = Paint().apply { color = Color.rgb(112, 114, 118); style = Paint.Style.FILL }
    private val rockLightPaint = Paint().apply { color = Color.rgb(148, 150, 154); style = Paint.Style.FILL }

    private val selectPaint = Paint().apply { color = Color.rgb(80, 255, 110); style = Paint.Style.STROKE; strokeWidth = 3f }
    private val selectFillPaint = Paint().apply { color = Color.argb(45, 80, 255, 110); style = Paint.Style.FILL }
    private val previewValidFill = Paint().apply { color = Color.argb(95, 60, 235, 95); style = Paint.Style.FILL }
    private val previewInvalidFill = Paint().apply { color = Color.argb(105, 245, 55, 55); style = Paint.Style.FILL }
    private val previewStroke = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f }
    private val ghostBmpPaint = Paint().apply { isFilterBitmap = true; alpha = 170 }

    private val hpBgPaint = Paint().apply { color = Color.argb(190, 15, 15, 15); style = Paint.Style.FILL }
    private val hpFillPaint = Paint().apply { style = Paint.Style.FILL }
    private val projPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true }
    private val explPaint = Paint().apply { style = Paint.Style.FILL; isAntiAlias = true }
    private val bmpPaint = Paint().apply { isFilterBitmap = true }

    private val uiBgPaint = Paint().apply { color = Color.rgb(22, 26, 34); style = Paint.Style.FILL }
    private val uiBorderPaint = Paint().apply { color = Color.rgb(95, 105, 125); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val uiTabPaint = Paint().apply { color = Color.rgb(42, 48, 62); style = Paint.Style.FILL }
    private val uiTabActivePaint = Paint().apply { color = Color.rgb(185, 140, 25); style = Paint.Style.FILL }
    private val uiModeSelectPaint = Paint().apply { color = Color.rgb(45, 165, 85); style = Paint.Style.FILL }
    private val textPaint = Paint().apply { color = Color.WHITE; textSize = 24f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
    private val smallTextPaint = Paint().apply { color = Color.rgb(255, 225, 100); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }

    private val diamondPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val cameoRects = mutableListOf<Pair<RectF, Any>>()
    private val tabRects = mutableListOf<RectF>()
    private var radarRect = RectF()
    private var selectAllBtnRect = RectF()
    private var modeToggleBtnRect = RectF()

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
        } catch (_: Exception) {
            // Ignorar si falta algún audio
        }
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

    override fun surfaceCreated(holder: SurfaceHolder) {
        sidebarWidth = min(330f, width * 0.24f)
        centerCameraOn(5.5f, 5.5f)
        resumeLoop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        sidebarWidth = min(330f, width * 0.24f)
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
            val nowNs = System.nanoTime()
            val dt = ((nowNs - lastNs) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
            lastNs = nowNs

            synchronized(worldLock) {
                world.update(dt)
                flushSounds()

                val canvas = holder.lockCanvas()
                if (canvas != null) {
                    try {
                        drawFrame(canvas)
                    } finally {
                        holder.unlockCanvasAndPost(canvas)
                    }
                }
            }
        }
    }

    private fun centerCameraOn(gx: Float, gy: Float) {
        val (sx, sy) = worldToScreen(gx, gy)
        camX += (width - sidebarWidth) * 0.5f - sx
        camY += height * 0.5f - sy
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

        // Recuadro de selección verde al arrastrar en modo selección
        if (isBoxSelecting) {
            canvas.drawRect(selectionBox, selectFillPaint)
            canvas.drawRect(selectionBox, selectPaint)
        }

        drawHudBanner(canvas, mapViewportW)

        canvas.restore()

        drawSidebar(canvas, mapViewportW)

        // Mensaje de Victoria / Derrota
        world.matchResult?.let { res ->
            val overlay = Paint().apply { color = Color.argb(170, 0, 0, 0) }
            canvas.drawRect(0f, 0f, mapViewportW, height.toFloat(), overlay)
            val big = Paint(textPaint).apply {
                textSize = 54f
                textAlign = Paint.Align.CENTER
                color = if (res == "VICTORY") Color.rgb(90, 255, 110) else Color.rgb(255, 80, 80)
            }
            canvas.drawText(
                if (res == "VICTORY") "¡MISIÓN CUMPLIDA!" else "MISIÓN FALLIDA",
                mapViewportW / 2f,
                height / 2f,
                big
            )
        }
    }

    private fun drawIsometricTerrain(canvas: Canvas, viewportW: Float) {
        val hw = (tileW * 0.5f) * zoom
        val hh = (tileH * 0.5f) * zoom

        for (y in 0 until world.mapSize) {
            for (x in 0 until world.mapSize) {
                val (cx, cy) = worldToScreen(x + 0.5f, y + 0.5f)
                if (cx + hw < 0 || cx - hw > viewportW || cy + hh < 0 || cy - hh > height) continue

                diamondPath.reset()
                diamondPath.moveTo(cx, cy - hh)
                diamondPath.lineTo(cx + hw, cy)
                diamondPath.lineTo(cx, cy + hh)
                diamondPath.lineTo(cx - hw, cy)
                diamondPath.close()

                val p = when (world.terrainGrid[y][x]) {
                    1 -> grassPaint1
                    2 -> grassPaint2
                    3 -> roadPaint
                    else -> grassPaint0
                }
                canvas.drawPath(diamondPath, p)
                canvas.drawPath(diamondPath, subtleGrid)

                // Mineral dorado estilo cristales/rocas isométricas
                val ore = world.oreGrid[y][x]
                if (ore > 0) {
                    drawOreCluster(canvas, cx, cy, ore, x * 31 + y * 17)
                }
            }
        }
    }

    private fun drawOreCluster(canvas: Canvas, cx: Float, cy: Float, ore: Int, seed: Int) {
        val scale = (0.55f + (ore / 600f) * 0.45f) * zoom
        // Sombra suave debajo del cúmulo
        canvas.drawOval(cx - 20f * scale, cy - 7f * scale, cx + 20f * scale, cy + 10f * scale, shadowPaint)

        // 4-5 cristales/pepitas doradas con faceta brillante
        val offsets = arrayOf(
            -11f to -2f, 9f to -3f, 0f to 4f, -6f to -8f, 6f to 2f
        )
        val count = if (ore > 350) 5 else 3
        for (i in 0 until count) {
            val (ox, oy) = offsets[(i + (seed and 3)) % offsets.size]
            val px = cx + ox * scale
            val py = cy + oy * scale
            val rw = (6.5f + (i % 2) * 2.5f) * scale
            val rh = (5.0f + (i % 3) * 1.8f) * scale

            diamondPath.reset()
            diamondPath.moveTo(px, py - rh)
            diamondPath.lineTo(px + rw, py)
            diamondPath.lineTo(px, py + rh * 0.7f)
            diamondPath.lineTo(px - rw, py)
            diamondPath.close()
            canvas.drawPath(diamondPath, if (i % 2 == 0) oreMidPaint else oreBasePaint)

            // Destello superior de mineral
            canvas.drawRect(px - rw * 0.3f, py - rh * 0.5f, px + rw * 0.2f, py - rh * 0.1f, oreSparkPaint)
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

        // Silueta translúcida del edificio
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

        // Árboles y rocas decorativas
        for (y in 0 until world.mapSize) {
            for (x in 0 until world.mapSize) {
                val d = world.decorGrid[y][x]
                if (d != 0) {
                    val depth = x + y + 0.5f
                    drawables.add(depth to { drawDecor(canvas, x + 0.5f, y + 0.5f, d) })
                }
            }
        }

        for (b in world.buildings) {
            if (!b.isAlive) continue
            val depth = b.centerX + b.centerY
            drawables.add(depth to { drawBuilding(canvas, b) })
        }
        for (u in world.units) {
            if (!u.isAlive) continue
            val depth = u.x + u.y + 0.2f
            drawables.add(depth to { drawUnit(canvas, u) })
        }

        drawables.sortBy { it.first }
        for ((_, fn) in drawables) fn()
    }

    private fun drawDecor(canvas: Canvas, gx: Float, gy: Float, kind: Int) {
        val (cx, cy) = worldToScreen(gx, gy)
        if (kind == 1) {
            // Árbol isométrico con sombra
            canvas.drawOval(cx - 16f * zoom, cy - 6f * zoom, cx + 16f * zoom, cy + 8f * zoom, shadowPaint)
            canvas.drawRect(cx - 3f * zoom, cy - 16f * zoom, cx + 3f * zoom, cy + 2f * zoom, treeTrunkPaint)
            canvas.drawCircle(cx, cy - 22f * zoom, 15f * zoom, treeLeafPaint)
            canvas.drawCircle(cx - 4f * zoom, cy - 26f * zoom, 10f * zoom, treeHighlightPaint)
        } else {
            // Roca gris con sombra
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
            drawHealthBar(canvas, cx, dstRect.top - 8f, targetW * 0.65f, b.hp, b.def.hp, b.owner == "player")
        }
    }

    private fun drawUnit(canvas: Canvas, u: UnitInstance) {
        val (cx, cy) = worldToScreen(u.x, u.y)

        if (u.selected) {
            val selR = (if (u.isVehicle) 28f else 15f) * zoom
            canvas.drawOval(cx - selR, cy - selR * 0.55f, cx + selR, cy + selR * 0.55f, selectPaint)
        }

        val bmp = catalog.getBitmap(u.spritePath)
        if (bmp != null) {
            if (u.isVehicle && u.frameSize > 0) {
                val fs = u.frameSize
                val dir = u.facingDir.coerceIn(0, 7)
                srcRect.set(dir * fs, 0, (dir + 1) * fs, fs)
                val drawS = 68f * zoom
                dstRect.set(cx - drawS / 2f, cy - drawS * 0.6f, cx + drawS / 2f, cy + drawS * 0.4f)
                canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
                drawHealthBar(canvas, cx, dstRect.top - 4f, 40f * zoom, u.hp, u.maxHp, u.owner == "player")
            } else {
                val drawH = 38f * zoom
                val drawW = drawH * (bmp.width.toFloat() / max(1, bmp.height))
                dstRect.set(cx - drawW / 2f, cy - drawH * 0.85f, cx + drawW / 2f, cy + drawH * 0.15f)
                canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
                drawHealthBar(canvas, cx, dstRect.top - 5f, 24f * zoom, u.hp, u.maxHp, u.owner == "player")
            }
        }
    }

    private fun drawHealthBar(canvas: Canvas, cx: Float, y: Float, w: Float, hp: Int, maxHp: Int, isPlayer: Boolean) {
        val ratio = (hp.toFloat() / max(1, maxHp)).coerceIn(0f, 1f)
        val h = 5f * zoom.coerceAtLeast(0.8f)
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
                projPaint.strokeWidth = 5f * zoom
                canvas.drawLine(x0, y0, x1, y1, projPaint)
            } else {
                val (x1, y1) = worldToScreen(p.x, p.y)
                explPaint.color = p.color
                canvas.drawCircle(x1, y1, 4.5f * zoom, explPaint)
            }
        }

        // Explosiones reales animadas desde spritesheets .SHP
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
            } else {
                val rad = e.maxRadius * 36f * zoom
                explPaint.color = Color.argb(180, 255, 165, 45)
                canvas.drawCircle(ex, ey, rad, explPaint)
            }
        }
    }

    private fun drawHudBanner(canvas: Canvas, viewportW: Float) {
        canvas.drawRect(0f, 0f, viewportW, 54f, uiBgPaint)
        val msg = if (pendingBuilding != null) {
            "ARRASTRA O TOCA EL MAPA PARA COLOCAR: ${pendingBuilding!!.name}"
        } else {
            world.statusMessage
        }
        canvas.drawText(msg, 16f, 36f, smallTextPaint)

        // Botón modo Cámara / Recuadro de selección
        modeToggleBtnRect.set(viewportW - 435f, 6f, viewportW - 228f, 48f)
        canvas.drawRect(modeToggleBtnRect, if (boxSelectMode) uiModeSelectPaint else uiTabPaint)
        canvas.drawRect(modeToggleBtnRect, uiBorderPaint)
        val modeTxt = Paint(smallTextPaint).apply {
            textSize = 15f
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(
            if (boxSelectMode) "MODO: SELECCIÓN" else "MODO: CÁMARA",
            modeToggleBtnRect.centerX(),
            modeToggleBtnRect.centerY() + 5f,
            modeTxt
        )

        // Botón rápido "SELEC. EJÉRCITO"
        selectAllBtnRect.set(viewportW - 218f, 6f, viewportW - 10f, 48f)
        canvas.drawRect(selectAllBtnRect, uiTabActivePaint)
        val btnTxt = Paint(smallTextPaint).apply {
            textSize = 15f
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("SELEC. EJÉRCITO", selectAllBtnRect.centerX(), selectAllBtnRect.centerY() + 5f, btnTxt)
    }

    private fun drawSidebar(canvas: Canvas, leftX: Float) {
        val rightX = width.toFloat()
        canvas.drawRect(leftX, 0f, rightX, height.toFloat(), uiBgPaint)
        canvas.drawLine(leftX, 0f, leftX, height.toFloat(), uiBorderPaint)

        // 1. Créditos y Energía
        val (pProd, pCons) = world.getPlayerPower()
        val credTxt = Paint(textPaint).apply { color = Color.rgb(255, 220, 60); textAlign = Paint.Align.CENTER }
        canvas.drawText("$ ${world.playerCredits}", leftX + sidebarWidth / 2f, 36f, credTxt)

        val pwrColor = if (pProd >= pCons) Color.rgb(80, 240, 100) else Color.rgb(255, 80, 80)
        val pwrTxt = Paint(smallTextPaint).apply { color = pwrColor; textAlign = Paint.Align.CENTER }
        canvas.drawText("ENERGÍA: $pProd / $pCons", leftX + sidebarWidth / 2f, 64f, pwrTxt)

        // 2. Mini-radar interactivo
        val radarSize = min(sidebarWidth - 28f, 150f)
        val radarLeft = leftX + (sidebarWidth - radarSize) / 2f
        val radarTop = 76f
        radarRect.set(radarLeft, radarTop, radarLeft + radarSize, radarTop + radarSize)
        canvas.drawRect(radarRect, hpBgPaint)
        canvas.drawRect(radarRect, uiBorderPaint)

        val scaleR = radarSize / world.mapSize
        // Mineral en el radar
        for (y in 0 until world.mapSize step 2) {
            for (x in 0 until world.mapSize step 2) {
                if (world.oreGrid[y][x] > 0) {
                    canvas.drawPoint(radarLeft + x * scaleR, radarTop + y * scaleR, oreMidPaint)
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
            canvas.drawCircle(radarLeft + u.x * scaleR, radarTop + u.y * scaleR, 2.5f, hpFillPaint)
        }
        // Indicador del centro de cámara en el radar
        val (cgx, cgy) = screenToWorld(leftX * 0.5f, height * 0.5f)
        val camRx = (radarLeft + cgx * scaleR).coerceIn(radarRect.left + 8f, radarRect.right - 8f)
        val camRy = (radarTop + cgy * scaleR).coerceIn(radarRect.top + 8f, radarRect.bottom - 8f)
        canvas.drawRect(camRx - 12f, camRy - 8f, camRx + 12f, camRy + 8f, previewStroke)

        // 3. Pestañas (EDIF, DEF, INF, VEH)
        val tabsTop = radarTop + radarSize + 12f
        val tabH = 42f
        val labels = listOf("EDIF", "DEF", "INF", "VEH")
        val tabW = (sidebarWidth - 20f) / labels.size
        tabRects.clear()
        for (i in labels.indices) {
            val r = RectF(leftX + 10f + i * tabW, tabsTop, leftX + 10f + (i + 1) * tabW - 3f, tabsTop + tabH)
            tabRects.add(r)
            canvas.drawRect(r, if (activeTab == i) uiTabActivePaint else uiTabPaint)
            val tPaint = Paint(smallTextPaint).apply {
                textAlign = Paint.Align.CENTER
                color = if (activeTab == i) Color.BLACK else Color.WHITE
            }
            canvas.drawText(labels[i], r.centerX(), r.centerY() + 6f, tPaint)
        }

        // 4. Cuadrícula de Cameos (precio limpio en esquina superior derecha)
        cameoRects.clear()
        val items: List<Any> = when (activeTab) {
            0 -> catalog.buildingsFor(world.playerFaction).filter { it.role != "defense" && it.role != "hq" }
            1 -> catalog.buildingsFor(world.playerFaction).filter { it.role == "defense" }
            2 -> catalog.infantryFor(world.playerFaction)
            else -> catalog.vehiclesFor(world.playerFaction)
        }

        val gridTop = tabsTop + tabH + 10f
        val cols = 2
        val cellW = (sidebarWidth - 28f) / cols
        val cellH = cellW * 0.78f

        for ((idx, item) in items.withIndex()) {
            val col = idx % cols
            val row = idx / cols
            val r = RectF(
                leftX + 12f + col * cellW,
                gridTop + row * (cellH + 8f),
                leftX + 12f + (col + 1) * cellW - 6f,
                gridTop + row * (cellH + 8f) + cellH
            )
            if (r.bottom > height - 6f) break
            cameoRects.add(r to item)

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

            if (pendingBuilding != null && item == pendingBuilding) {
                canvas.drawRect(r, selectPaint)
            } else {
                canvas.drawRect(r, uiBorderPaint)
            }

            // Etiqueta compacta de costo en esquina superior derecha (sin tapar el texto del cameo)
            val badgeW = 62f
            val badgeH = 22f
            canvas.drawRect(r.right - badgeW, r.top, r.right, r.top + badgeH, hpBgPaint)
            val costTxt = Paint(smallTextPaint).apply {
                textSize = 14f
                textAlign = Paint.Align.CENTER
                color = if (world.playerCredits >= cost) Color.rgb(255, 230, 90) else Color.rgb(255, 90, 90)
            }
            canvas.drawText("$$cost", r.right - badgeW / 2f, r.top + 16f, costTxt)
        }
    }

    private fun jumpCameraFromRadar(x: Float, y: Float) {
        val normX = ((x - radarRect.left) / max(1f, radarRect.width())).coerceIn(0f, 1f)
        val normY = ((y - radarRect.top) / max(1f, radarRect.height())).coerceIn(0f, 1f)
        centerCameraOn(normX * world.mapSize, normY * world.mapSize)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (isScaling) return true

        val x = event.x
        val y = event.y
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

                // Si estamos colocando edificio y toca el mapa, actualizar vista previa en vivo
                if (pendingBuilding != null && x < mapViewportW && y > 54f) {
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
                    if (hypot((x - downX).toDouble(), (y - downY).toDouble()) > 16.0) {
                        isDragging = true
                    }
                    if (pendingBuilding != null && y > 54f) {
                        // Arrastrar vista previa verde/roja del edificio
                        val (gx, gy) = screenToWorld(x, y)
                        previewGx = gx.toInt()
                        previewGy = gy.toInt()
                    } else if (boxSelectMode && isDragging && downY > 54f) {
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
                    synchronized(worldLock) {
                        var selectedCount = 0
                        for (u in world.units) {
                            if (u.owner == "player" && u.isAlive && !u.isHarvester) {
                                val (ux, uy) = worldToScreen(u.x, u.y)
                                u.selected = selectionBox.contains(ux, uy)
                                if (u.selected) selectedCount++
                            } else {
                                u.selected = false
                            }
                        }
                        world.statusMessage = "Recuadro: $selectedCount unidad(es) seleccionada(s)."
                    }
                    return true
                }
                if (pendingBuilding != null && x < mapViewportW && y > 54f) {
                    synchronized(worldLock) {
                        val bDef = pendingBuilding!!
                        val (gx, gy) = screenToWorld(x, y)
                        val placed = world.buildPlayerBuilding(bDef, gx.toInt(), gy.toInt())
                        if (placed) {
                            pendingBuilding = null
                            previewGx = -1
                            previewGy = -1
                        }
                    }
                    return true
                }
                if (!isDragging) {
                    synchronized(worldLock) {
                        handleTap(x, y, mapViewportW)
                    }
                }
            }
        }
        return true
    }

    private fun handleTap(x: Float, y: Float, mapViewportW: Float) {
        // 1. Toque en la barra lateral derecha
        if (x >= mapViewportW) {
            pendingBuilding = null
            previewGx = -1
            previewGy = -1
            for ((idx, r) in tabRects.withIndex()) {
                if (r.contains(x, y)) {
                    activeTab = idx
                    return
                }
            }
            for ((r, item) in cameoRects) {
                if (r.contains(x, y)) {
                    when (item) {
                        is BuildingDef -> {
                            pendingBuilding = item
                            val (cgx, cgy) = screenToWorld(mapViewportW * 0.5f, height * 0.5f)
                            previewGx = cgx.toInt()
                            previewGy = cgy.toInt()
                            world.statusMessage = "Arrastra o toca en verde para colocar: ${item.name}"
                        }
                        is com.ra2mobile.port.data.InfantryDef -> world.trainPlayerInfantry(item)
                        is com.ra2mobile.port.data.VehicleDef -> world.trainPlayerVehicle(item)
                    }
                    return
                }
            }
            return
        }

        // 2. Botón alternar modo Cámara / Selección por recuadro
        if (modeToggleBtnRect.contains(x, y)) {
            boxSelectMode = !boxSelectMode
            world.statusMessage = if (boxSelectMode) {
                "Modo SELECCIÓN: arrastra el dedo para encerrar unidades."
            } else {
                "Modo CÁMARA: arrastra el dedo para mover el mapa."
            }
            return
        }

        // 3. Botón rápido "SELECCIONAR EJÉRCITO"
        if (selectAllBtnRect.contains(x, y)) {
            var count = 0
            for (u in world.units) {
                val pick = u.owner == "player" && !u.isHarvester
                u.selected = pick
                if (pick) count++
            }
            world.statusMessage = "Seleccionadas $count unidades de combate."
            return
        }

        // 4. Toque en el mapa isométrico
        val (gx, gy) = screenToWorld(x, y)

        val tappedEnemyUnit = world.units.firstOrNull {
            it.owner != "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.3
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
            return
        }

        val tappedOwn = world.units.firstOrNull {
            it.owner == "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.3
        }
        if (tappedOwn != null) {
            for (u in world.units) u.selected = (u.uid == tappedOwn.uid)
            world.statusMessage = "Unidad seleccionada. Toca el mapa para mover o un enemigo para atacar."
            return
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
