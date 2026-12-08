package com.ra2mobile.port.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject

/**
 * Definición de un edificio cargada desde rulesmo.ini -> game_data.json
 */
data class BuildingDef(
    val id: String,
    val name: String,
    val faction: String,
    val role: String,       // hq, power, barracks, refinery, factory, defense
    val cost: Int,
    val hp: Int,
    val power: Int,
    val footprint: Int,
    val damage: Int,
    val range: Float,
    val spritePath: String,
    val cameoPath: String
)

/**
 * Definición de una unidad de infantería cargada desde game_data.json
 */
data class InfantryDef(
    val id: String,
    val name: String,
    val faction: String,
    val cost: Int,
    val hp: Int,
    val speed: Float,
    val damage: Int,
    val range: Float,
    val cooldown: Float,
    val spritePath: String,
    val frameSize: Int,
    val directions: Int,
    val animRows: Int,
    val cameoPath: String
)

/**
 * Definición de un vehículo (con spritesheet de 8 direcciones prerenderizado desde .vxl)
 */
data class VehicleDef(
    val id: String,
    val name: String,
    val faction: String,
    val role: String,       // combat, harvester
    val cost: Int,
    val hp: Int,
    val speed: Float,
    val damage: Int,
    val range: Float,
    val cooldown: Float,
    val spritePath: String,
    val frameSize: Int,
    val directions: Int,
    val cameoPath: String
)

/**
 * Catálogo completo del juego + caché en memoria de bitmaps de sprites y cameos.
 */
class GameCatalog(
    val title: String,
    val startingCredits: Int,
    val buildings: List<BuildingDef>,
    val infantry: List<InfantryDef>,
    val vehicles: List<VehicleDef>,
    private val context: Context
) {
    private val bitmapCache = HashMap<String, Bitmap?>()

    fun getBitmap(relativePath: String): Bitmap? {
        if (relativePath.isBlank()) return null
        if (bitmapCache.containsKey(relativePath)) return bitmapCache[relativePath]
        val bmp = try {
            context.assets.open("ra2/$relativePath").use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        } catch (_: Exception) {
            null
        }
        bitmapCache[relativePath] = bmp
        return bmp
    }

    fun buildingsFor(faction: String): List<BuildingDef> =
        buildings.filter { it.faction == faction }

    fun infantryFor(faction: String): List<InfantryDef> =
        infantry.filter { it.faction == faction }

    fun vehiclesFor(faction: String): List<VehicleDef> =
        vehicles.filter { it.faction == faction }

    fun buildingById(id: String): BuildingDef? = buildings.firstOrNull { it.id == id }
    fun infantryById(id: String): InfantryDef? = infantry.firstOrNull { it.id == id }
    fun vehicleById(id: String): VehicleDef? = vehicles.firstOrNull { it.id == id }

    companion object {
        fun load(context: Context): GameCatalog {
            val jsonText = context.assets.open("ra2/game_data.json")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val root = JSONObject(jsonText)

            val bList = mutableListOf<BuildingDef>()
            val bArr = root.getJSONArray("buildings")
            for (i in 0 until bArr.length()) {
                val o = bArr.getJSONObject(i)
                bList.add(
                    BuildingDef(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        faction = o.getString("faction"),
                        role = o.getString("role"),
                        cost = o.getInt("cost"),
                        hp = o.getInt("hp"),
                        power = o.getInt("power"),
                        footprint = o.getInt("footprint"),
                        damage = o.getInt("damage"),
                        range = o.getDouble("range").toFloat(),
                        spritePath = o.getString("sprite"),
                        cameoPath = o.optString("cameo", "")
                    )
                )
            }

            val iList = mutableListOf<InfantryDef>()
            val iArr = root.getJSONArray("infantry")
            for (i in 0 until iArr.length()) {
                val o = iArr.getJSONObject(i)
                iList.add(
                    InfantryDef(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        faction = o.getString("faction"),
                        cost = o.getInt("cost"),
                        hp = o.getInt("hp"),
                        speed = o.getDouble("speed").toFloat(),
                        damage = o.getInt("damage"),
                        range = o.getDouble("range").toFloat(),
                        cooldown = o.getDouble("cooldown").toFloat(),
                        spritePath = o.getString("sprite"),
                        frameSize = o.optInt("frame_size", 48),
                        directions = o.optInt("directions", 8),
                        animRows = o.optInt("anim_rows", 4),
                        cameoPath = o.optString("cameo", "")
                    )
                )
            }

            val vList = mutableListOf<VehicleDef>()
            val vArr = root.getJSONArray("vehicles")
            for (i in 0 until vArr.length()) {
                val o = vArr.getJSONObject(i)
                vList.add(
                    VehicleDef(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        faction = o.getString("faction"),
                        role = o.getString("role"),
                        cost = o.getInt("cost"),
                        hp = o.getInt("hp"),
                        speed = o.getDouble("speed").toFloat(),
                        damage = o.getInt("damage"),
                        range = o.getDouble("range").toFloat(),
                        cooldown = o.getDouble("cooldown").toFloat(),
                        spritePath = o.getString("sprite"),
                        frameSize = o.getInt("frame_size"),
                        directions = o.getInt("directions"),
                        cameoPath = o.optString("cameo", "")
                    )
                )
            }

            return GameCatalog(
                title = root.optString("title", "RA2 Mobile"),
                startingCredits = root.optInt("starting_credits", 5000),
                buildings = bList,
                infantry = iList,
                vehicles = vList,
                context = context.applicationContext
            )
        }
    }
}

