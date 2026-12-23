package dev.hiorcraft.mapmerge.bridge

import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.module.MinimapSession
import xaero.hud.minimap.world.container.MinimapWorldContainer
import java.nio.file.Files
import java.nio.file.Path

/** Waypoint-Ablage der Minimap fuer die Dimension eines [MapContext]. */
class WaypointContext internal constructor(
    val directory: Path,
    internal val session: MinimapSession,
    internal val container: MinimapWorldContainer,
)

/**
 * Einzige Stelle, die Klassen von Xaero's Minimap beruehrt. Nur aufrufen, wenn
 * [XaeroCompat.Status.waypointsEnabled] gilt -- sonst wuerden fehlende Klassen geladen.
 */
object MinimapBridge {
    /** Auf dem Client-Thread aufrufen. `null`, wenn es fuer die Dimension keine Waypoints gibt. */
    fun context(map: MapContext): WaypointContext? {
        val session = BuiltInHudModules.MINIMAP.currentSession ?: return null
        val root = session.worldManager.currentRootContainer ?: return null
        val dimKey = map.dimension.dimId
        val container = root.subContainers.firstOrNull { it.equivalentDimKey == dimKey } ?: return null
        val directory = container.directoryPath ?: return null
        return WaypointContext(directory, session, container)
    }

    /**
     * Laesst die Minimap die Waypoints der genannten Maps speichern und liefert deren Dateien.
     * Auf dem Client-Thread aufrufen.
     */
    fun saveAndFindFiles(context: WaypointContext, mapIds: Collection<String>): Map<String, List<Path>> {
        for (world in context.container.worldsCopy) {
            if (world.node in mapIds) context.session.worldManagerIO.saveWorld(world)
        }
        if (!Files.isDirectory(context.directory)) return emptyMap()
        val files = Files.newDirectoryStream(context.directory, "*.txt").use { it.toList() }
        return mapIds.associateWith { id ->
            files.filter { file ->
                val name = file.fileName.toString().removeSuffix(".txt")
                Files.isRegularFile(file) && (name == id || name.startsWith(id + "_"))
            }
        }.filterValues { it.isNotEmpty() }
    }

    /** Dateiname, unter dem die Minimap die Waypoints einer Map mit diesem Namen erwartet. */
    fun fileName(mapId: String, displayName: String): String {
        val safe = displayName.replace("_", "%us%").replace(":", "\u00a7\u00a7")
            .replace(Regex("[\\\\/*?\"<>|\\p{Cntrl}]"), "-").trim().trimEnd('.')
        return mapId + "_" + safe.ifEmpty { "MapMerge" } + ".txt"
    }

    /** Laedt die fertig geschriebene Waypoint-Datei in die laufende Minimap. Client-Thread. */
    fun load(context: WaypointContext, file: Path): Boolean {
        if (BuiltInHudModules.MINIMAP.currentSession !== context.session) return false
        return context.session.worldManagerIO.loadWorldFile(context.container, file.fileName.toString(), file)
    }
}
