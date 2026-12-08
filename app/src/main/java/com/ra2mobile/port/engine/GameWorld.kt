package com.ra2mobile.port.engine

import com.ra2mobile.port.data.BuildingDef
import com.ra2mobile.port.data.GameCatalog
import com.ra2mobile.port.data.InfantryDef
import com.ra2mobile.port.data.VehicleDef
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Instancia de edificio en el mapa (coordenadas en celdas del mundo).
 */
class BuildingInstance(
    val uid: Int,
    val def: BuildingDef,
    val owner: String,      // "player" o "ai"
    val gx: Int,
    val gy: Int,
    var hp: Int = def.hp,
    var fireCooldown: Float = 0f
) {
    val centerX: Float get() = gx + def.footprint / 2f
    val centerY: Float get() = gy + def.footprint / 2f
    val isAlive: Boolean get() = hp > 0
}

/**
 * Instancia de unidad (infantería o vehículo 3D voxel de 8 direcciones).
 */
class UnitInstance(
    val uid: Int,
    val owner: String,
    val isVehicle: Boolean,
    val infantryDef: InfantryDef? = null,
    val vehicleDef: VehicleDef? = null,
    var x: Float,
    var y: Float,
    var hp: Int,
    val maxHp: Int,
    val speed: Float,
    val damage: Int,
    val range: Float,
    val attackCooldown: Float,
    val isHarvester: Boolean = false
) {
    var selected: Boolean = false
    var targetX: Float = x
    var targetY: Float = y
    var hasMoveOrder: Boolean = false
    var attackTargetUnitId: Int? = null
    var attackTargetBuildingId: Int? = null
    var fireTimer: Float = 0f
    var facingDir: Int = 0 // 0..(directions-1)
    var animTimer: Float = 0f
    var isMoving: Boolean = false
    var controlGroup: Int = 0 // 0 = ninguno, 1..3 = grupo táctico

    // Estado de cosechador
    var cargo: Int = 0
    var harvestTimer: Float = 0f

    val isAlive: Boolean get() = hp > 0
    val spritePath: String get() = if (isVehicle) vehicleDef!!.spritePath else infantryDef!!.spritePath
    val frameSize: Int get() = if (isVehicle) (vehicleDef?.frameSize ?: 72) else (infantryDef?.frameSize ?: 48)
    val directions: Int get() = if (isVehicle) (vehicleDef?.directions ?: 16) else (infantryDef?.directions ?: 8)
}

/**
 * Proyectil visual (bala, proyectil de tanque, rayo Tesla o rayo Prisma).
 */
class Projectile(
    val startX: Float,
    val startY: Float,
    var x: Float,
    var y: Float,
    val targetX: Float,
    val targetY: Float,
    val color: Int,
    val isBeam: Boolean,
    var life: Float = if (isBeam) 0.22f else 0.35f,
    val maxLife: Float = if (isBeam) 0.22f else 0.35f
)

/**
 * Efecto visual de explosión / impacto animado desde spritesheet .SHP real.
 */
class Explosion(
    val x: Float,
    val y: Float,
    val maxRadius: Float,
    val kind: String = "small", // "small", "large", "blue"
    var life: Float = 0.42f,
    val maxLife: Float = 0.42f
)

/**
 * Estado y simulación completa de la partida Skirmish.
 */
class GameWorld(
    val catalog: GameCatalog,
    val playerFaction: String
) {
    val aiFaction: String = if (playerFaction == "allies") "soviet" else "allies"
    val mapSize = 32

    // Cantidad de mineral en cada celda (0 = terreno normal)
    val oreGrid = Array(mapSize) { IntArray(mapSize) }
    // Variación visual del terreno (0=pasto, 1=tierra, 2=pasto oscuro, 3=camino)
    val terrainGrid = Array(mapSize) { IntArray(mapSize) }
    // Decoración del terreno (0=nada, 1=árbol, 2=roca)
    val decorGrid = Array(mapSize) { IntArray(mapSize) }

    val buildings = mutableListOf<BuildingInstance>()
    val units = mutableListOf<UnitInstance>()
    val projectiles = mutableListOf<Projectile>()
    val explosions = mutableListOf<Explosion>()
    val pendingSounds = mutableListOf<String>()

    var playerCredits: Int = catalog.startingCredits
    var aiCredits: Int = catalog.startingCredits
    var statusMessage: String = "Base lista. Construye y defiende tu territorio."
    var matchResult: String? = null // null, "VICTORY", "DEFEAT"

    private var nextUid = 1
    private var aiThinkTimer = 4.0f
    private var passiveIncomeTimer = 0f

    init {
        generateMap()
        spawnInitialBases()
    }

    private fun generateMap() {
        val rng = Random(42)
        for (y in 0 until mapSize) {
            for (x in 0 until mapSize) {
                val diagDist = kotlin.math.abs(x - y)
                terrainGrid[y][x] = when {
                    diagDist <= 1 && x in 4..(mapSize - 5) -> 3 // Camino central entre bases
                    (x * 3 + y * 5) % 11 == 0 && rng.nextFloat() < 0.45f -> 1
                    rng.nextFloat() < 0.30f -> 2
                    else -> 0
                }
            }
        }
        // Campos de mineral dorado: cerca de base jugador, cerca de base IA y centro disputado
        placeOrePatch(9, 6, 3)
        placeOrePatch(6, 11, 2)
        placeOrePatch(mapSize - 10, mapSize - 7, 3)
        placeOrePatch(mapSize - 7, mapSize - 12, 2)
        placeOrePatch(mapSize / 2, mapSize / 2, 3)

        // Árboles y rocas decorativas fuera de las bases y caminos
        for (y in 2 until mapSize - 2) {
            for (x in 2 until mapSize - 2) {
                val nearBases = (x < 10 && y < 10) || (x > mapSize - 11 && y > mapSize - 11)
                if (!nearBases && oreGrid[y][x] == 0 && terrainGrid[y][x] != 3) {
                    val roll = rng.nextFloat()
                    if (roll < 0.045f) decorGrid[y][x] = 1      // Árbol
                    else if (roll < 0.065f) decorGrid[y][x] = 2 // Roca
                }
            }
        }
    }

    private fun placeOrePatch(cx: Int, cy: Int, radius: Int) {
        for (y in max(1, cy - radius)..min(mapSize - 2, cy + radius)) {
            for (x in max(1, cx - radius)..min(mapSize - 2, cx + radius)) {
                if (hypot((x - cx).toDouble(), (y - cy).toDouble()) <= radius + 0.3) {
                    oreGrid[y][x] = 600
                }
            }
        }
    }

    private fun spawnInitialBases() {
        // Base del jugador (esquina superior-izquierda)
        val pHq = findBuildingRole(playerFaction, "hq")
        val pPow = findBuildingRole(playerFaction, "power")
        val pRef = findBuildingRole(playerFaction, "refinery")
        if (pHq != null) addBuilding(pHq, "player", 3, 3)
        if (pPow != null) addBuilding(pPow, "player", 7, 3)
        if (pRef != null) addBuilding(pRef, "player", 3, 7)

        // Recolector + 2 soldados iniciales para el jugador
        val pHarv = catalog.vehiclesFor(playerFaction).firstOrNull { it.role == "harvester" }
        if (pHarv != null) spawnVehicle(pHarv, "player", 7.2f, 8.2f)
        val pInf = catalog.infantryFor(playerFaction).firstOrNull()
        if (pInf != null) {
            spawnInfantry(pInf, "player", 6.5f, 6.5f)
            spawnInfantry(pInf, "player", 7.5f, 6.8f)
        }

        // Base de la IA (esquina inferior-derecha)
        val aHq = findBuildingRole(aiFaction, "hq")
        val aPow = findBuildingRole(aiFaction, "power")
        val aRef = findBuildingRole(aiFaction, "refinery")
        val aFac = findBuildingRole(aiFaction, "factory")
        if (aHq != null) addBuilding(aHq, "ai", mapSize - 7, mapSize - 7)
        if (aPow != null) addBuilding(aPow, "ai", mapSize - 10, mapSize - 6)
        if (aRef != null) addBuilding(aRef, "ai", mapSize - 7, mapSize - 11)
        if (aFac != null) addBuilding(aFac, "ai", mapSize - 11, mapSize - 10)

        val aHarv = catalog.vehiclesFor(aiFaction).firstOrNull { it.role == "harvester" }
        if (aHarv != null) spawnVehicle(aHarv, "ai", mapSize - 8.5f, mapSize - 11.5f)
        val aTank = catalog.vehiclesFor(aiFaction).firstOrNull { it.role == "combat" }
        if (aTank != null) spawnVehicle(aTank, "ai", mapSize - 11.5f, mapSize - 8.0f)
    }

    private fun findBuildingRole(faction: String, role: String): BuildingDef? =
        catalog.buildingsFor(faction).firstOrNull { it.role == role }

    fun getPlayerPower(): Pair<Int, Int> {
        var produced = 0
        var consumed = 0
        for (b in buildings) {
            if (b.owner == "player" && b.isAlive) {
                if (b.def.power >= 0) produced += b.def.power else consumed += -b.def.power
            }
        }
        return produced to consumed
    }

    fun canPlaceBuilding(def: BuildingDef, gx: Int, gy: Int): Boolean {
        if (gx < 1 || gy < 1 || gx + def.footprint >= mapSize || gy + def.footprint >= mapSize) return false
        // Verificar que no choque con otro edificio
        for (b in buildings) {
            if (!b.isAlive) continue
            val overlapX = gx < b.gx + b.def.footprint && gx + def.footprint > b.gx
            val overlapY = gy < b.gy + b.def.footprint && gy + def.footprint > b.gy
            if (overlapX && overlapY) return false
        }
        // Debe estar relativamente cerca de algún edificio propio (rango de construcción RA2)
        val nearOwn = buildings.any { b ->
            b.owner == "player" && b.isAlive &&
                hypot((gx + def.footprint / 2f - b.centerX).toDouble(), (gy + def.footprint / 2f - b.centerY).toDouble()) <= 9.5
        }
        return nearOwn
    }

    fun buildPlayerBuilding(def: BuildingDef, gx: Int, gy: Int): Boolean {
        if (playerCredits < def.cost) {
            statusMessage = "Créditos insuficientes ($${def.cost})"
            return false
        }
        if (!canPlaceBuilding(def, gx, gy)) {
            statusMessage = "No se puede construir aquí (acércate a tu base)"
            return false
        }
        playerCredits -= def.cost
        addBuilding(def, "player", gx, gy)
        pendingSounds.add("place")
        // Si es refinería, regala un recolector gratis como en Red Alert 2
        if (def.role == "refinery") {
            val harv = catalog.vehiclesFor(playerFaction).firstOrNull { it.role == "harvester" }
            if (harv != null) spawnVehicle(harv, "player", gx + def.footprint + 0.6f, gy + 1.5f)
        }
        statusMessage = "Construcción completada: ${def.name}"
        return true
    }

    fun trainPlayerInfantry(def: InfantryDef): Boolean {
        if (playerCredits < def.cost) {
            statusMessage = "Créditos insuficientes ($${def.cost})"
            return false
        }
        val spawnFrom = buildings.firstOrNull { it.owner == "player" && it.isAlive && (it.def.role == "barracks" || it.def.role == "hq") }
            ?: return false
        playerCredits -= def.cost
        val jitterX = Random.nextFloat() * 1.4f - 0.7f
        val jitterY = Random.nextFloat() * 1.4f - 0.7f
        spawnInfantry(def, "player", spawnFrom.centerX + 2.0f + jitterX, spawnFrom.centerY + 2.0f + jitterY)
        statusMessage = "Unidad lista: ${def.name}"
        return true
    }

    fun trainPlayerVehicle(def: VehicleDef): Boolean {
        if (playerCredits < def.cost) {
            statusMessage = "Créditos insuficientes ($${def.cost})"
            return false
        }
        val spawnFrom = buildings.firstOrNull { it.owner == "player" && it.isAlive && (it.def.role == "factory" || it.def.role == "hq") }
            ?: return false
        playerCredits -= def.cost
        val jitterX = Random.nextFloat() * 1.6f - 0.8f
        val jitterY = Random.nextFloat() * 1.6f - 0.8f
        spawnVehicle(def, "player", spawnFrom.centerX + 2.3f + jitterX, spawnFrom.centerY + 2.3f + jitterY)
        statusMessage = "Vehículo listo: ${def.name}"
        return true
    }

    private fun addBuilding(def: BuildingDef, owner: String, gx: Int, gy: Int): BuildingInstance {
        val b = BuildingInstance(nextUid++, def, owner, gx, gy)
        buildings.add(b)
        return b
    }

    private fun spawnInfantry(def: InfantryDef, owner: String, x: Float, y: Float): UnitInstance {
        val u = UnitInstance(
            uid = nextUid++,
            owner = owner,
            isVehicle = false,
            infantryDef = def,
            x = x.coerceIn(1f, mapSize - 2f),
            y = y.coerceIn(1f, mapSize - 2f),
            hp = def.hp,
            maxHp = def.hp,
            speed = def.speed,
            damage = def.damage,
            range = def.range,
            attackCooldown = def.cooldown
        )
        units.add(u)
        return u
    }

    private fun spawnVehicle(def: VehicleDef, owner: String, x: Float, y: Float): UnitInstance {
        val u = UnitInstance(
            uid = nextUid++,
            owner = owner,
            isVehicle = true,
            vehicleDef = def,
            x = x.coerceIn(1f, mapSize - 2f),
            y = y.coerceIn(1f, mapSize - 2f),
            hp = def.hp,
            maxHp = def.hp,
            speed = def.speed,
            damage = def.damage,
            range = def.range,
            attackCooldown = def.cooldown,
            isHarvester = def.role == "harvester"
        )
        units.add(u)
        return u
    }

    /**
     * Paso de simulación (llamado a ~60 Hz desde GameView).
     */
    fun update(dt: Float) {
        if (matchResult != null) return

        // Ingreso pasivo mínimo para que la partida nunca se trabe si se acaba el mineral
        passiveIncomeTimer += dt
        if (passiveIncomeTimer >= 3.0f) {
            passiveIncomeTimer = 0f
            playerCredits += 40
            aiCredits += 50
        }

        updateUnits(dt)
        updateDefenses(dt)
        updateProjectilesAndExplosions(dt)
        updateAi(dt)
        cleanupAndCheckWin()
    }

    private fun updateUnits(dt: Float) {
        for (u in units) {
            if (!u.isAlive) continue
            u.isMoving = false
            if (u.fireTimer > 0f) u.fireTimer -= dt

            if (u.isHarvester && !u.hasMoveOrder) {
                updateHarvester(u, dt)
                continue
            }

            // 1. Buscar objetivo de ataque si está asignado o cercano
            var targetU = u.attackTargetUnitId?.let { id -> units.firstOrNull { it.uid == id && it.isAlive } }
            var targetB = u.attackTargetBuildingId?.let { id -> buildings.firstOrNull { it.uid == id && it.isAlive } }

            if (targetU == null && targetB == null && u.damage > 0) {
                // Auto-adquirir enemigo dentro del rango de visión
                targetU = units.filter { it.owner != u.owner && it.isAlive }
                    .minByOrNull { hypot((it.x - u.x).toDouble(), (it.y - u.y).toDouble()) }
                    ?.takeIf { hypot((it.x - u.x).toDouble(), (it.y - u.y).toDouble()) <= u.range + 2.5 }

                if (targetU == null) {
                    targetB = buildings.filter { it.owner != u.owner && it.isAlive }
                        .minByOrNull { hypot((it.centerX - u.x).toDouble(), (it.centerY - u.y).toDouble()) }
                        ?.takeIf { hypot((it.centerX - u.x).toDouble(), (it.centerY - u.y).toDouble()) <= u.range + 2.5 }
                }
            }

            // 2. Si hay objetivo y está en rango -> disparar
            if (targetU != null && u.damage > 0) {
                val dist = hypot((targetU.x - u.x).toDouble(), (targetU.y - u.y).toDouble()).toFloat()
                if (dist <= u.range) {
                    updateFacing(u, targetU.x - u.x, targetU.y - u.y)
                    if (u.fireTimer <= 0f) {
                        u.fireTimer = u.attackCooldown
                        targetU.hp -= u.damage
                        spawnShot(u, targetU.x, targetU.y)
                    }
                    continue
                } else if (u.attackTargetUnitId != null || u.owner == "ai") {
                    moveToward(u, targetU.x, targetU.y, dt)
                    continue
                }
            } else if (targetB != null && u.damage > 0) {
                val dist = hypot((targetB.centerX - u.x).toDouble(), (targetB.centerY - u.y).toDouble()).toFloat()
                if (dist <= u.range + targetB.def.footprint * 0.4f) {
                    updateFacing(u, targetB.centerX - u.x, targetB.centerY - u.y)
                    if (u.fireTimer <= 0f) {
                        u.fireTimer = u.attackCooldown
                        targetB.hp -= u.damage
                        spawnShot(u, targetB.centerX, targetB.centerY)
                    }
                    continue
                } else if (u.attackTargetBuildingId != null || u.owner == "ai") {
                    moveToward(u, targetB.centerX, targetB.centerY, dt)
                    continue
                }
            }

            // 3. Moverse hacia el punto ordenado
            if (u.hasMoveOrder) {
                val arrived = moveToward(u, u.targetX, u.targetY, dt)
                if (arrived) u.hasMoveOrder = false
            }
        }
    }

    private fun updateHarvester(u: UnitInstance, dt: Float) {
        val ref = buildings.firstOrNull { it.owner == u.owner && it.isAlive && it.def.role == "refinery" }
            ?: buildings.firstOrNull { it.owner == u.owner && it.isAlive && it.def.role == "hq" }
            ?: return

        if (u.cargo >= 500) {
            // Volver a la refinería a descargar
            val dist = hypot((ref.centerX - u.x).toDouble(), (ref.centerY - u.y).toDouble()).toFloat()
            if (dist <= 2.4f) {
                if (u.owner == "player") playerCredits += u.cargo else aiCredits += u.cargo
                u.cargo = 0
            } else {
                moveToward(u, ref.centerX, ref.centerY, dt)
            }
        } else {
            // Buscar celda con mineral más cercana
            var bestX = -1
            var bestY = -1
            var bestDist = Float.MAX_VALUE
            for (y in 0 until mapSize) {
                for (x in 0 until mapSize) {
                    if (oreGrid[y][x] > 0) {
                        val d = hypot((x + 0.5f - u.x).toDouble(), (y + 0.5f - u.y).toDouble()).toFloat()
                        if (d < bestDist) {
                            bestDist = d
                            bestX = x
                            bestY = y
                        }
                    }
                }
            }
            if (bestX >= 0) {
                if (bestDist <= 1.2f) {
                    u.harvestTimer += dt
                    if (u.harvestTimer >= 0.45f) {
                        u.harvestTimer = 0f
                        val take = min(100, oreGrid[bestY][bestX])
                        oreGrid[bestY][bestX] -= take
                        u.cargo += take
                    }
                } else {
                    moveToward(u, bestX + 0.5f, bestY + 0.5f, dt)
                }
            }
        }
    }

    private fun updateDefenses(dt: Float) {
        val (pProd, pCons) = getPlayerPower()
        val playerLowPower = pProd < pCons

        for (b in buildings) {
            if (!b.isAlive || b.def.damage <= 0) continue
            if (b.fireCooldown > 0f) {
                b.fireCooldown -= dt
                continue
            }
            // Si falta energía, las defensas eléctricas disparan más lento
            val rateMult = if (b.owner == "player" && playerLowPower) 1.8f else 1.0f

            val target = units.filter { it.owner != b.owner && it.isAlive }
                .minByOrNull { hypot((it.x - b.centerX).toDouble(), (it.y - b.centerY).toDouble()) }
                ?.takeIf { hypot((it.x - b.centerX).toDouble(), (it.y - b.centerY).toDouble()) <= b.def.range }

            if (target != null) {
                b.fireCooldown = 1.15f * rateMult
                target.hp -= b.def.damage
                val isElectric = b.def.id == "TESLA" || b.def.id == "GASONIC"
                val color = if (b.def.id == "TESLA") 0xFF66E0FF.toInt() else 0xFFFFD84D.toInt()
                projectiles.add(Projectile(b.centerX, b.centerY, b.centerX, b.centerY, target.x, target.y, color, isElectric))
                explosions.add(Explosion(target.x, target.y, 0.7f, if (isElectric) "blue" else "small"))
                pendingSounds.add(if (isElectric) "laser" else "cannon")
            }
        }
    }

    private fun spawnShot(u: UnitInstance, tx: Float, ty: Float) {
        val id = if (u.isVehicle) u.vehicleDef?.id else u.infantryDef?.id
        val isBeam = id == "SREF" || id == "SHK"
        val color = when (id) {
            "SREF" -> 0xFF99EEFF.toInt()
            "SHK" -> 0xFF55CCFF.toInt()
            "APOC", "HTNK", "MTNK" -> 0xFFFFAA33.toInt()
            else -> 0xFFFFFF88.toInt()
        }
        projectiles.add(Projectile(u.x, u.y, u.x, u.y, tx, ty, color, isBeam))
        val expKind = if (isBeam) "blue" else "small"
        explosions.add(Explosion(tx, ty, if (u.isVehicle) 0.75f else 0.45f, expKind))
        pendingSounds.add(when {
            isBeam -> "laser"
            u.isVehicle -> "cannon"
            else -> "gun"
        })
    }

    private fun moveToward(u: UnitInstance, tx: Float, ty: Float, dt: Float): Boolean {
        val dx = tx - u.x
        val dy = ty - u.y
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < 0.2f) return true

        u.isMoving = true
        u.animTimer += dt * 7.5f
        updateFacing(u, dx, dy)
        val step = min(dist, u.speed * dt)
        u.x = (u.x + (dx / dist) * step).coerceIn(0.8f, mapSize - 1.2f)
        u.y = (u.y + (dy / dist) * step).coerceIn(0.8f, mapSize - 1.2f)
        return false
    }

    private fun updateFacing(u: UnitInstance, dx: Float, dy: Float) {
        val dirs = max(1, u.directions)
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val norm = ((angle / (2.0 * Math.PI)) + 1.0) % 1.0
        u.facingDir = (norm * dirs).roundToInt() % dirs
    }

    fun scatterSelectedUnits() {
        var count = 0
        for (u in units) {
            if (u.owner == "player" && u.selected && u.isAlive) {
                val ox = (Random.nextFloat() * 4.4f) - 2.2f
                val oy = (Random.nextFloat() * 4.4f) - 2.2f
                u.targetX = (u.x + ox).coerceIn(1f, mapSize - 2f)
                u.targetY = (u.y + oy).coerceIn(1f, mapSize - 2f)
                u.hasMoveOrder = true
                u.attackTargetUnitId = null
                u.attackTargetBuildingId = null
                count++
            }
        }
        if (count > 0) statusMessage = "Dispersando $count unidad(es)."
    }

    private fun updateProjectilesAndExplosions(dt: Float) {
        val pIt = projectiles.iterator()
        while (pIt.hasNext()) {
            val p = pIt.next()
            p.life -= dt
            if (!p.isBeam) {
                val t = 1f - (p.life / p.maxLife).coerceIn(0f, 1f)
                p.x = p.startX + (p.targetX - p.startX) * t
                p.y = p.startY + (p.targetY - p.startY) * t
            }
            if (p.life <= 0f) pIt.remove()
        }
        val eIt = explosions.iterator()
        while (eIt.hasNext()) {
            val e = eIt.next()
            e.life -= dt
            if (e.life <= 0f) eIt.remove()
        }
    }

    private fun updateAi(dt: Float) {
        aiThinkTimer -= dt
        if (aiThinkTimer > 0f) return
        aiThinkTimer = 6.5f

        val aiUnits = units.filter { it.owner == "ai" && it.isAlive && !it.isHarvester }
        val aiFac = buildings.firstOrNull { it.owner == "ai" && it.isAlive && (it.def.role == "factory" || it.def.role == "hq") }

        // Producir unidades si tiene créditos y menos de 10 unidades de combate
        if (aiFac != null && aiUnits.size < 10) {
            val combatVehs = catalog.vehiclesFor(aiFaction).filter { it.role == "combat" }
            val infs = catalog.infantryFor(aiFaction)
            val pickVeh = combatVehs.randomOrNull()
            if (pickVeh != null && aiCredits >= pickVeh.cost && Random.nextFloat() < 0.65f) {
                aiCredits -= pickVeh.cost
                spawnVehicle(pickVeh, "ai", aiFac.centerX - 2.0f, aiFac.centerY - 2.0f)
            } else {
                val pickInf = infs.randomOrNull()
                if (pickInf != null && aiCredits >= pickInf.cost) {
                    aiCredits -= pickInf.cost
                    spawnInfantry(pickInf, "ai", aiFac.centerX - 1.8f, aiFac.centerY - 1.8f)
                }
            }
        }

        // Enviar oleada si hay al menos 3 unidades listas
        val playerTarget = buildings.firstOrNull { it.owner == "player" && it.isAlive }
        if (playerTarget != null && aiUnits.size >= 3) {
            for (u in aiUnits) {
                if (u.attackTargetBuildingId == null && !u.hasMoveOrder) {
                    u.attackTargetBuildingId = playerTarget.uid
                }
            }
        }
    }

    private fun cleanupAndCheckWin() {
        units.removeAll { u ->
            if (!u.isAlive) {
                explosions.add(Explosion(u.x, u.y, if (u.isVehicle) 1.25f else 0.65f, if (u.isVehicle) "large" else "small", 0.55f, 0.55f))
                if (u.isVehicle) pendingSounds.add("explode")
                true
            } else false
        }
        buildings.removeAll { b ->
            if (!b.isAlive) {
                explosions.add(Explosion(b.centerX, b.centerY, 2.0f, "large", 0.70f, 0.70f))
                pendingSounds.add("explode")
                true
            } else false
        }

        val playerHasBuildings = buildings.any { it.owner == "player" }
        val aiHasBuildings = buildings.any { it.owner == "ai" }
        if (!aiHasBuildings) {
            matchResult = "VICTORY"
            statusMessage = "¡VICTORIA! Has destruido la base enemiga."
        } else if (!playerHasBuildings) {
            matchResult = "DEFEAT"
            statusMessage = "DERROTA. Tu base ha sido destruida."
        }
    }
}

