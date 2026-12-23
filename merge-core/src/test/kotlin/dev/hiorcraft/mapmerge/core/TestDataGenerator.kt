package dev.hiorcraft.mapmerge.core

import dev.hiorcraft.mapmerge.core.region.BlockStateKey
import dev.hiorcraft.mapmerge.core.region.Overlay
import dev.hiorcraft.mapmerge.core.region.Pixel
import dev.hiorcraft.mapmerge.core.region.RegionCodec
import dev.hiorcraft.mapmerge.core.region.RegionData
import dev.hiorcraft.mapmerge.core.region.Tile
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Baut synthetische Xaero-Daten fuer Tests und fuer `testdata/xaero`. */
object TestData {
    /** Blockzustand als NBT, so wie Minecraft ihn schreibt: `{Name:"<id>"}` mit leerem Wurzelnamen. */
    fun state(id: String): BlockStateKey {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).apply {
            writeByte(10); writeUTF("")
            writeByte(8); writeUTF("Name"); writeUTF(id)
            writeByte(0)
        }
        return BlockStateKey(buffer.toByteArray())
    }

    fun pixel(block: String?, height: Int, biome: String?, overlay: String? = null): Pixel {
        var params = (height and 0xFF) shl 12
        if (block != null) params = params or 0x1
        if (biome != null) params = params or 0x100000
        val overlays = if (overlay != null) {
            params = params or 0x2
            listOf(Overlay(0x1 or (7 shl 4), state(overlay), 0))
        } else {
            emptyList()
        }
        return Pixel(params, block?.let(::state), -1, -1, overlays, biome)
    }

    /** Eine einfarbige Kachel; `variant` veraendert einzelne Pixel, damit Staende unterscheidbar sind. */
    fun tile(block: String?, height: Int, biome: String?, variant: Int = 0): Tile =
        Tile(
            Array(RegionCodec.PIXELS_PER_TILE) { i ->
                if (variant != 0 && i == variant) pixel("minecraft:glass", height + 1, biome, "minecraft:water")
                else pixel(block, height, biome)
            },
            1, Int.MAX_VALUE, 32,
        )

    fun region(tiles: Map<Int, Tile>): RegionData {
        val array = arrayOfNulls<Tile>(RegionCodec.TILE_COUNT)
        tiles.forEach { (index, tile) -> array[index] = tile }
        return RegionData(array)
    }

    fun writeRegion(folder: Path, x: Int, z: Int, data: RegionData, modifiedMillis: Long): Path {
        Files.createDirectories(folder)
        val file = folder.resolve("${x}_$z.zip")
        RegionCodec.write(data, file)
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMillis))
        return file
    }

    /** Regionsdatei mit einer Formatversion, die der Codec nicht kennt. */
    fun writeUnknownVersion(folder: Path, x: Int, z: Int, modifiedMillis: Long): Path {
        Files.createDirectories(folder)
        val file = folder.resolve("${x}_$z.zip")
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry(RegionCodec.ENTRY_NAME))
            DataOutputStream(zip).apply {
                write(255); writeInt((9 shl 16) or 9); writeUTF("zukunft-$modifiedMillis"); flush()
            }
            zip.closeEntry()
        }
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMillis))
        return file
    }

    const val OLD = 1_700_000_000_000L
    const val NEW = 1_750_000_000_000L

    /**
     * Legt drei Maps an:
     * - `mw$alt`  (aelter): Regionen 0,0 (Kacheln 0-9), 1,0, 2,0 (andere Welt), 3,0, Hoehlenebene
     * - `mw$neu`  (neuer):  Regionen 0,0 (Kacheln 5-14), 0,1, 2,0, 3,0 (unbekannte Version)
     * - Waypoint-Dateien mit einem Duplikat und zwei Sets
     */
    fun generate(root: Path): Pair<SourceMap, SourceMap> {
        val dim = root.resolve("worldmap").resolve("Multiplayer_test.example").resolve("null")
        val old = dim.resolve("mw\$alt")
        val new = dim.resolve("mw\$neu")
        val stone = "minecraft:stone"
        val plains = "minecraft:plains"

        writeRegion(old, 0, 0, region((0..9).associateWith { tile(stone, 64, plains) }), OLD)
        writeRegion(new, 0, 0, region((5..14).associateWith { tile(stone, 64, plains, variant = 3) }), NEW)
        writeRegion(old, 1, 0, region(mapOf(0 to tile("minecraft:dirt", 70, plains))), OLD)
        writeRegion(new, 0, 1, region(mapOf(7 to tile(null, 63, "minecraft:forest"))), NEW)
        // Gleiche Region, aber voellig anderes Gelaende -> Warnung "verschiedene Welten".
        writeRegion(old, 2, 0, region((0..7).associateWith { tile("minecraft:sand", 80, "minecraft:desert") }), OLD)
        writeRegion(new, 2, 0, region((4..11).associateWith { tile("minecraft:snow_block", 120, "minecraft:ice_spikes") }), NEW)
        // Unbekannte Formatversion -> neueste Datei wird unveraendert kopiert.
        writeRegion(old, 3, 0, region(mapOf(0 to tile(stone, 64, plains))), OLD)
        writeUnknownVersion(new, 3, 0, NEW)
        writeRegion(old.resolve("caves").resolve("-16"), 0, 0, region(mapOf(1 to tile("minecraft:deepslate", 10, null))), OLD)

        Files.write(dim.resolve("dimension_config.txt"), listOf("MWName:mw\$alt:Alte Map", "MWName:mw\$neu:Neue Map", "caveModeType:1"))

        val waypoints = root.resolve("minimap").resolve("Multiplayer_test.example").resolve("dim%0")
        Files.createDirectories(waypoints)
        val header = "#waypoint:name:initials:x:y:z:color:disabled:type:set:rotate_on_tp:tp_yaw:visibility_type:destination"
        val oldFile = waypoints.resolve("mw\$alt_Alte Map.txt")
        Files.write(
            oldFile,
            listOf(
                "sets:gui.xaero_default:Farmen", "#", header, "#",
                "waypoint:Basis:B:10:64:-20:5:false:0:gui.xaero_default:false:0:0:false",
                "waypoint:Eisenfarm:E:300:70:120:2:false:0:Farmen:false:0:0:false",
            ),
            StandardCharsets.UTF_8,
        )
        Files.setLastModifiedTime(oldFile, FileTime.fromMillis(OLD))
        val newFile = waypoints.resolve("mw\$neu_Neue Map.txt")
        Files.write(
            newFile,
            listOf(
                "sets:gui.xaero_default:Portale", "#", header, "#",
                "waypoint:Basis:B:10:64:-20:11:false:0:gui.xaero_default:false:0:0:false",
                "waypoint:Basis:B:10:64:-20:11:false:0:Portale:false:0:0:false",
                "waypoint:Nether:N:-55:~:8:1:false:0:Portale:false:0:0:false",
            ),
            StandardCharsets.UTF_8,
        )
        Files.setLastModifiedTime(newFile, FileTime.fromMillis(NEW))

        return SourceMap("mw\$alt", "Alte Map", old) to SourceMap("mw\$neu", "Neue Map", new)
    }
}

/** `./gradlew :merge-core:generateTestData` -- schreibt nur in den uebergebenen Ordner. */
fun main(args: Array<String>) {
    val root = Paths.get(args.firstOrNull() ?: error("Zielordner fehlt")).toAbsolutePath().normalize()
    require(root.endsWith(Paths.get("testdata", "xaero"))) { "Testdaten nur unter testdata/xaero: $root" }
    val generated = root.resolve("generated")
    require(!Files.exists(generated)) { "$generated existiert bereits; bitte vorher selbst entfernen." }
    TestData.generate(generated)
    println("Testdaten geschrieben nach $generated")
}
