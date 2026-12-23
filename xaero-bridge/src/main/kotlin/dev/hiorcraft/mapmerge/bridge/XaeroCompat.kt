package dev.hiorcraft.mapmerge.bridge

import net.fabricmc.loader.api.FabricLoader
import net.fabricmc.loader.api.metadata.version.VersionPredicate

/**
 * Prueft, ob die installierten Xaero-Mods zu den getesteten Versionen passen und ob die genutzten
 * Klassen vorhanden sind. Passt etwas nicht, wird das Addon abgeschaltet statt abzustuerzen.
 *
 * Die getesteten Bereiche stehen in `fabric.mod.json` unter `custom.mapmerge.tested`.
 */
object XaeroCompat {
    const val MOD_ID = "mapmerge"
    const val WORLD_MAP = "xaeroworldmap"
    const val MINIMAP = "xaerominimap"

    class Status(
        /** `null`, wenn alles passt; sonst der Grund, warum das Addon aus bleibt. */
        val worldMapProblem: String?,
        /** `null`, wenn Waypoints zusammengefuehrt werden koennen. */
        val minimapProblem: String?,
        val worldMapVersion: String?,
        val minimapVersion: String?,
    ) {
        val enabled: Boolean get() = worldMapProblem == null
        val waypointsEnabled: Boolean get() = enabled && minimapProblem == null
    }

    private val worldMapClasses = listOf(
        "xaero.map.WorldMapSession", "xaero.map.MapProcessor", "xaero.map.world.MapWorld",
        "xaero.map.world.MapDimension", "xaero.map.region.MapRegion", "xaero.map.region.LayeredRegionManager",
        "xaero.map.file.MapSaveLoad", "xaero.map.gui.GuiMap",
    )
    private val minimapClasses = listOf(
        "xaero.hud.minimap.BuiltInHudModules", "xaero.hud.minimap.module.MinimapSession",
        "xaero.hud.minimap.world.MinimapWorldManager", "xaero.hud.minimap.world.MinimapWorld",
        "xaero.hud.minimap.world.container.MinimapWorldContainer",
        "xaero.hud.minimap.world.io.MinimapWorldManagerIO",
    )

    fun check(): Status {
        val loader = FabricLoader.getInstance()
        val tested = runCatching {
            loader.getModContainer(MOD_ID).get().metadata.getCustomValue(MOD_ID).asObject.get("tested").asObject
        }.getOrNull()

        fun problem(modId: String, label: String, classes: List<String>): Pair<String?, String?> {
            val container = loader.getModContainer(modId).orElse(null) ?: return "$label ist nicht installiert" to null
            val version = container.metadata.version
            val range = runCatching { tested?.get(modId)?.asString }.getOrNull()
                ?: return "Kein getesteter Versionsbereich fuer $label hinterlegt" to version.friendlyString
            val matches = runCatching { VersionPredicate.parse(range).test(version) }.getOrDefault(false)
            if (!matches) {
                return "$label ${version.friendlyString} wurde nicht getestet (unterstuetzt: $range)" to
                    version.friendlyString
            }
            for (name in classes) {
                try {
                    Class.forName(name, false, XaeroCompat::class.java.classLoader)
                } catch (e: Throwable) {
                    return "$label: erwartete Klasse $name fehlt" to version.friendlyString
                }
            }
            return null to version.friendlyString
        }

        val (worldMapProblem, worldMapVersion) = problem(WORLD_MAP, "Xaero's World Map", worldMapClasses)
        val (minimapProblem, minimapVersion) = problem(MINIMAP, "Xaero's Minimap", minimapClasses)
        return Status(worldMapProblem, minimapProblem, worldMapVersion, minimapVersion)
    }
}
