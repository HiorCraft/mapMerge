package dev.hiorcraft.mapmerge.bridge

import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import xaero.map.region.MapRegion
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path

/** Eine Map ("Multiworld") der World Map, mit dem Anzeigenamen aus Xaero. */
data class XaeroMapInfo(val id: String, val displayName: String, val folder: Path, val isCurrent: Boolean)

/** Momentaufnahme: Server, aktuelle Dimension und deren Maps. */
class MapContext internal constructor(
    val serverId: String,
    val dimensionId: String,
    val dimensionFolder: Path,
    val configFile: Path,
    val maps: List<XaeroMapInfo>,
    internal val processor: MapProcessor,
    internal val dimension: MapDimension,
)

/** Regionen, deren Speicherung bei Xaero angefordert wurde. */
class SaveTicket internal constructor(
    internal val regions: List<Pair<MapRegion, Path>>,
    internal val requestedAt: Long,
) {
    val regionCount: Int get() = regions.size
}

enum class RegisterResult { REGISTERED, NEEDS_RESTART }

/**
 * Einzige Stelle, die Klassen von Xaero's World Map beruehrt. Es werden nur oeffentliche Klassen
 * und Methoden verwendet (keine Mixins, keine Reflection); eine offizielle API bietet die World
 * Map nicht an.
 */
object WorldMapBridge {
    private const val LOAD_STATE_LOADED: Byte = 2
    private const val NO_CAVE_LAYER = Int.MAX_VALUE

    fun isMapScreen(screen: Any?): Boolean = screen != null && screen.javaClass.name == "xaero.map.gui.GuiMap"

    /** Auf dem Client-Thread aufrufen. `null`, wenn gerade keine nutzbare Map-Sitzung besteht. */
    fun currentContext(): MapContext? {
        val session = WorldMapSession.getCurrentSession() ?: return null
        if (!session.isUsable) return null
        val processor = session.mapProcessor ?: return null
        if (!processor.isMapWorldUsable) return null
        val world = processor.mapWorld ?: return null
        if (world.currentDimensionId == null) return null
        val dimension = world.currentDimension ?: return null
        val folder = dimension.mainFolderPath ?: return null
        val current = dimension.currentMultiworld

        val maps = dimension.multiworldIdsCopy
            .filter { it.isNotEmpty() && Files.isDirectory(folder.resolve(it)) }
            .map { id -> XaeroMapInfo(id, dimension.getMultiworldName(id), folder.resolve(id), id == current) }

        return MapContext(
            serverId = world.mainId ?: "?",
            dimensionId = dimension.dimId.identifier().toString(),
            dimensionFolder = folder,
            configFile = folder.resolve("dimension_config.txt"),
            maps = maps,
            processor = processor,
            dimension = dimension,
        )
    }

    private fun isUnsaved(region: MapRegion): Boolean =
        region.isNormalMapData && region.loadState == LOAD_STATE_LOADED && region.isBeingWritten

    /**
     * Bittet Xaero, alle noch nicht gespeicherten Regionen der gerade offenen Map sofort zu sichern.
     * Geschrieben wird ausschliesslich von Xaero selbst ueber dessen normalen Speicherweg; hier wird
     * nur dessen Wartezeit bis zum naechsten automatischen Speichern auf null gesetzt.
     */
    fun requestSave(context: MapContext, sourceMapIds: Collection<String>): SaveTicket {
        val now = System.currentTimeMillis()
        val current = context.dimension.currentMultiworld
        if (current == null || current !in sourceMapIds) return SaveTicket(emptyList(), now)

        val loaded = snapshotRegions(context.dimension)
        val pending = ArrayList<Pair<MapRegion, Path>>()
        for (region in loaded) {
            if (region !is MapRegion || region.mwId != current || !isUnsaved(region)) continue
            var dir = context.dimensionFolder.resolve(current)
            if (region.caveLayer != NO_CAVE_LAYER) dir = dir.resolve("caves").resolve(region.caveLayer.toString())
            region.lastSaveTime = 0L
            pending.add(region to dir.resolve("${region.regionX}_${region.regionZ}.zip"))
        }
        return SaveTicket(pending, now)
    }

    /** `true`, sobald Xaero jede Region aus [ticket] seit der Anforderung gespeichert hat. */
    fun isSaveComplete(ticket: SaveTicket): Boolean = ticket.regions.all { (region, file) ->
        if (!isUnsaved(region)) return@all true
        // Die Region wird laufend weiter beschrieben; entscheidend ist ein Speichern NACH der Anfrage.
        region.lastSaveTime != 0L && runCatching {
            Files.getLastModifiedTime(file).toMillis() >= ticket.requestedAt - 2000
        }.getOrDefault(false)
    }

    private fun snapshotRegions(dimension: MapDimension): List<Any> {
        repeat(5) {
            try {
                return ArrayList<Any>(dimension.layeredMapRegions.unsyncedSet)
            } catch (_: ConcurrentModificationException) {
                Thread.onSpinWait()
            }
        }
        throw IllegalStateException("Xaeros Regionsliste aendert sich gerade; bitte erneut versuchen.")
    }

    /** Neue, noch unbenutzte Map-ID im Stil von Xaeros eigenen Maps (`mw$...`). */
    fun newMapId(context: MapContext): String {
        val existing = context.dimension.multiworldIdsCopy.toSet()
        var stamp = System.currentTimeMillis()
        while (true) {
            val id = "mw\$mapmerge" + java.lang.Long.toString(stamp, 36)
            if (id !in existing && !Files.exists(context.dimensionFolder.resolve(id))) return id
            stamp++
        }
    }

    /**
     * Meldet die fertige Map bei Xaero an, damit sie ohne Neustart in der Map-Auswahl erscheint.
     * Auf dem Client-Thread aufrufen.
     */
    fun registerMap(context: MapContext, id: String, displayName: String): RegisterResult {
        val session = WorldMapSession.getCurrentSession()
        val stillSame = session != null && session.isUsable && session.mapProcessor === context.processor &&
            context.processor.mapWorld?.getDimension(context.dimension.dimId) === context.dimension
        if (!stillSame) return RegisterResult.NEEDS_RESTART

        synchronized(context.processor.uiSync) {
            if (!context.dimension.addMultiworldChecked(id)) return RegisterResult.NEEDS_RESTART
            context.dimension.setMultiworldName(id, displayName)
            context.dimension.saveConfigUnsynced()
        }
        return RegisterResult.REGISTERED
    }

    /**
     * Loescht Maps auf demselben Weg wie Xaeros eigener "Delete"-Button: Der Ordner wandert nach
     * `last deleted`, die aktive Map wird von Xaero selbst verzoegert entfernt. Client-Thread.
     *
     * @return Anzahl geloeschter Maps, oder -1, wenn die Sitzung nicht mehr dieselbe ist
     */
    fun deleteMaps(context: MapContext, ids: Collection<String>): Int {
        val session = WorldMapSession.getCurrentSession()
        val processor = context.processor
        val dimension = context.dimension
        val stillSame = session != null && session.isUsable && session.mapProcessor === processor &&
            processor.mapWorld?.getDimension(dimension.dimId) === dimension
        if (!stillSame) return -1

        var deleted = 0
        synchronized(processor.uiSync) {
            val known = dimension.multiworldIdsCopy.toSet()
            val current = dimension.currentMultiworld
            val isCurrentDimension = processor.isMapWorldUsable && processor.mapWorld.currentDimension === dimension
            // Die aktive Map zuletzt: Xaero kann nur eine verzoegerte Loeschung gleichzeitig vormerken.
            for (id in ids.filter { it in known }.sortedBy { it == current }) {
                if (isCurrentDimension && id == current) {
                    processor.requestCurrentMapDeletion()
                } else {
                    dimension.deleteMultiworldMapDataUnsynced(id)
                }
                dimension.deleteMultiworldId(id)
                deleted++
            }
            if (deleted > 0) {
                dimension.pickDefaultCustomMultiworldUnsynced()
                dimension.saveConfigUnsynced()
                dimension.futureMultiworldWritable = false
            }
        }
        return deleted
    }
}
