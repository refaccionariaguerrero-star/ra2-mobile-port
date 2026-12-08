package com.ra2mobile.port.engine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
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
 * estilo Red Alert 2 con cameos reales extraídos de Mental Omega.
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

    // Pinceles reutilizables (cero asignaciones por frame)
    private val grassPaint0 = Paint().apply { color = Color.rgb(66, 98, 52); style = Paint.Style.FILL }
    private val grassPaint1 = Paint().apply { color = Color.rgb(88, 92, 58); style = Paint.Style.FILL }
    private val grassPaint2 = Paint().apply { color = Color.rgb(54, 84, 44); style = Paint.Style.FILL }
    private val gridStroke = Paint().apply { color = Color.argb(40, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f }
    private val orePaint = Paint().apply { color = Color.rgb(225, 185, 45); style = Paint.Style.FILL }
    private val oreStroke = Paint().apply { color = Color.rgb(255, 235, 120); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val selectPaint = Paint().apply { color = Color.rgb(80, 255, 110); style = Paint.Style.STROKE; strokeWidth = 3f }
    private val hpBgPaint = Paint().apply { color = Color.argb(190, 15, 15, 15); style = Paint.Style.FILL }
    private val hpFillPaint = Paint().apply { style = Paint.Style.FILL }
    private val projPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true }
    private val explPaint = Paint().apply { style = Paint.Style.FILL; isAntiAlias = true }
    private val bmpPaint = Paint().apply { isFilterBitmap = true }

    private val uiBgPaint = Paint().apply { color = Color.rgb(24, 28, 36); style = Paint.Style.FILL }
    private val uiBorderPaint = Paint().apply { color = Color.rgb(95, 105, 125); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val uiTabPaint = Paint().apply { color = Color.rgb(42, 48, 62); style = Paint.Style.FILL }
    private val uiTabActivePaint = Paint().apply { color = Color.rgb(185, 140, 25); style = Paint.Style.FILL }
    private val textPaint = Paint().apply { color = Color.WHITE; textSize = 24f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
    private val smallTextPaint = Paint().apply { color = Color.rgb(255, 225, 100); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }

    private val diamondPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val cameoRects = mutableListOf<Pair<RectF, Any>>()
    private val tabRects = mutableListOf<RectF>()
    private var selectAllBtnRect = RectF()

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        sidebarWidth = min(330f, width * 0.24f)
        // Centrar cámara inicialmente en la base del jugador
        val (sx, sy) = worldToScreen(5.5f, 5.5f)
        camX += (width - sidebarWidth) * 0.5f - sx
        camY += height * 0.5f - sy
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

    // Conversión de coordenadas Mundo (gx, gy) <-> Pantalla isométrica (sx, sy)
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
        canvas.drawColor(Color.rgb(18, 22, 18))

        val mapViewportW = width - sidebarWidth
        canvas.save()
        canvas.clipRect(0f, 0f, mapViewportW, height.toFloat())

        drawIsometricTerrain(canvas, mapViewportW)
        drawEntitiesDepthSorted(canvas)
        drawProjectilesAndExplosions(canvas)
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
                    else -> grassPaint0
                }
                canvas.drawPath(diamondPath, p)
                canvas.drawPath(diamondPath, gridStroke)

                // Mineral dorado (Ore)
                if (world.oreGrid[y][x] > 0) {
                    val r = (8f + (world.oreGrid[y][x] / 600f) * 10f) * zoom
                    canvas.drawCircle(cx, cy, r, orePaint)
                    canvas.drawCircle(cx, cy, r, oreStroke)
                }
            }
        }
    }

    private fun drawEntitiesDepthSorted(canvas: Canvas) {
        // Lista unificada ordenada por profundidad isométrica (x + y)
        val drawables = mutableListOf<Pair<Float, () -> Unit>>()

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
        } else {
            val r = targetW * 0.35f
            hpFillPaint.color = if (b.owner == "player") Color.BLUE else Color.RED
            canvas.drawRect(cx - r, cy - r, cx + r, cy + r, hpFillPaint)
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
                // Elegir el frame exacto de las 8 direcciones del spritesheet .vxl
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
        for (e in world.explosions) {
            val (ex, ey) = worldToScreen(e.x, e.y)
            val progress = 1f - (e.life / e.maxLife).coerceIn(0f, 1f)
            val rad = e.maxRadius * 36f * zoom * (0.3f + progress * 0.7f)
            val alpha = ((1f - progress) * 220f).toInt().coerceIn(0, 255)
            explPaint.color = Color.argb(alpha, 255, 165, 45)
            canvas.drawCircle(ex, ey, rad, explPaint)
        }
    }

    private fun drawHudBanner(canvas: Canvas, viewportW: Float) {
        // Barra superior de estado + botón rápido "SELECCIONAR EJÉRCITO"
        canvas.drawRect(0f, 0f, viewportW, 54f, uiBgPaint)
        val msg = if (pendingBuilding != null) {
            "TOCA EL MAPA PARA CONSTRUIR: ${pendingBuilding!!.name} (Toca barra lateral para cancelar)"
        } else {
            world.statusMessage
        }
        canvas.drawText(msg, 18f, 36f, smallTextPaint)

        selectAllBtnRect.set(viewportW - 220f, 6f, viewportW - 10f, 48f)
        canvas.drawRect(selectAllBtnRect, uiTabActivePaint)
        val btnTxt = Paint(smallTextPaint).apply { color = Color.BLACK; textAlign = Paint.Align.CENTER }
        canvas.drawText("SELEC. EJÉRCITO", selectAllBtnRect.centerX(), selectAllBtnRect.centerY() + 6f, btnTxt)
    }

    private fun drawSidebar(canvas: Canvas, leftX: Float) {
        val rightX = width.toFloat()
        canvas.drawRect(leftX, 0f, rightX, height.toFloat(), uiBgPaint)
        canvas.drawLine(leftX, 0f, leftX, height.toFloat(), uiBorderPaint)

        // 1. Créditos y Energía
        val (pProd, pCons) = world.getPlayerPower()
        val credTxt = Paint(textPaint).apply { color = Color.rgb(255, 220, 60); textAlign = Paint.Align.CENTER }
        canvas.drawText("$ ${world.playerCredits}", leftX + sidebarWidth / 2f, 38f, credTxt)

        val pwrColor = if (pProd >= pCons) Color.rgb(80, 240, 100) else Color.rgb(255, 80, 80)
        val pwrTxt = Paint(smallTextPaint).apply { color = pwrColor; textAlign = Paint.Align.CENTER }
        canvas.drawText("ENERGÍA: $pProd / $pCons", leftX + sidebarWidth / 2f, 66f, pwrTxt)

        // 2. Mini-radar (minimapa)
        val radarSize = min(sidebarWidth - 28f, 150f)
        val radarLeft = leftX + (sidebarWidth - radarSize) / 2f
        val radarTop = 80f
        canvas.drawRect(radarLeft, radarTop, radarLeft + radarSize, radarTop + radarSize, hpBgPaint)
        canvas.drawRect(radarLeft, radarTop, radarLeft + radarSize, radarTop + radarSize, uiBorderPaint)

        val scaleR = radarSize / world.mapSize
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

        // 3. Pestañas (EDIF, DEF, INF, VEH)
        val tabsTop = radarTop + radarSize + 14f
        val tabH = 44f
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

        // 4. Cuadrícula de Cameos (2 columnas)
        cameoRects.clear()
        val items: List<Any> = when (activeTab) {
            0 -> catalog.buildingsFor(world.playerFaction).filter { it.role != "defense" && it.role != "hq" }
            1 -> catalog.buildingsFor(world.playerFaction).filter { it.role == "defense" }
            2 -> catalog.infantryFor(world.playerFaction)
            else -> catalog.vehiclesFor(world.playerFaction)
        }

        val gridTop = tabsTop + tabH + 12f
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

            // Resaltar si es el edificio pendiente de colocar
            if (pendingBuilding != null && item == pendingBuilding) {
                canvas.drawRect(r, selectPaint)
            } else {
                canvas.drawRect(r, uiBorderPaint)
            }

            // Etiqueta de costo abajo del cameo
            canvas.drawRect(r.left, r.bottom - 22f, r.right, r.bottom, hpBgPaint)
            val costTxt = Paint(smallTextPaint).apply {
                textSize = 15f
                textAlign = Paint.Align.CENTER
                color = if (world.playerCredits >= cost) Color.rgb(255, 230, 90) else Color.rgb(255, 90, 90)
            }
            canvas.drawText("$$cost", r.centerX(), r.bottom - 5f, costTxt)
        }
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
            }

            MotionEvent.ACTION_MOVE -> {
                if (x < mapViewportW) {
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    if (hypot((x - downX).toDouble(), (y - downY).toDouble()) > 16.0) {
                        isDragging = true
                    }
                    if (isDragging) {
                        camX += dx
                        camY += dy
                    }
                    lastTouchX = x
                    lastTouchY = y
                }
            }

            MotionEvent.ACTION_UP -> {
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
                            world.statusMessage = "Toca el mapa para colocar: ${item.name}"
                        }
                        is com.ra2mobile.port.data.InfantryDef -> world.trainPlayerInfantry(item)
                        is com.ra2mobile.port.data.VehicleDef -> world.trainPlayerVehicle(item)
                    }
                    return
                }
            }
            return
        }

        // 2. Botón rápido "SELECCIONAR EJÉRCITO"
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

        // 3. Toque en el mapa isométrico
        val (gx, gy) = screenToWorld(x, y)

        // Si hay edificio pendiente de construir -> colocarlo
        val bDef = pendingBuilding
        if (bDef != null) {
            val placed = world.buildPlayerBuilding(bDef, gx.toInt(), gy.toInt())
            if (placed) pendingBuilding = null
            return
        }

        // ¿Tocó un enemigo? -> Ordenar ataque a unidades seleccionadas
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

        // ¿Tocó una unidad propia? -> Seleccionarla
        val tappedOwn = world.units.firstOrNull {
            it.owner == "player" && it.isAlive && hypot((it.x - gx).toDouble(), (it.y - gy).toDouble()) < 1.3
        }
        if (tappedOwn != null) {
            for (u in world.units) u.selected = (u.uid == tappedOwn.uid)
            world.statusMessage = "Unidad seleccionada. Toca el mapa para mover o un enemigo para atacar."
            return
        }

        // Si hay unidades seleccionadas y tocó terreno libre -> mover en formación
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

