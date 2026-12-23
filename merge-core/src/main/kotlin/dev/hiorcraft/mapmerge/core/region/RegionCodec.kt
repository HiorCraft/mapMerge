package dev.hiorcraft.mapmerge.core.region

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Liest und schreibt die Regionsdateien der World Map (`<x>_<z>.zip` mit dem Eintrag `region.xaero`).
 *
 * Das Format wurde ausschliesslich zur Interoperabilitaet nachvollzogen und hier eigenstaendig
 * implementiert; es wird kein Code von Xaero verwendet. Unterstuetzt wird genau die Formatversion
 * [SUPPORTED_VERSION]. Alles andere fuehrt zu [UnsupportedRegionFormatException], damit der Aufrufer
 * die Datei unveraendert kopieren kann, statt sie falsch zu interpretieren.
 *
 * Aufbau (Version 8.8):
 * ```
 * u8  255                       Kennung "versioniert"
 * i32 (major << 16) | minor
 * wiederholt bis Dateiende:
 *   u8  (chunkX << 4) | chunkZ  Kachel-Chunk 0..7 / 0..7 (je 64x64 Bloecke)
 *   16x Kachel (4x4, x aussen):
 *     i32 -1                    Kachel fehlt   -- oder --
 *     256x Pixel, danach u8 interpretationVersion, i32 caveStart, u8 caveDepth
 * ```
 * Blockzustaende (als NBT) und Biome (als Text) stehen beim ersten Vorkommen inline und werden danach
 * ueber einen Index in eine pro Datei laufende Palette referenziert.
 */
object RegionCodec {
    const val SUPPORTED_MAJOR = 8
    const val SUPPORTED_MINOR = 8
    const val SUPPORTED_VERSION = (SUPPORTED_MAJOR shl 16) or SUPPORTED_MINOR
    const val ENTRY_NAME = "region.xaero"

    const val CHUNKS_PER_SIDE = 8
    const val TILES_PER_CHUNK_SIDE = 4
    const val PIXELS_PER_TILE = 256
    const val CHUNK_COUNT = CHUNKS_PER_SIDE * CHUNKS_PER_SIDE
    const val TILE_COUNT = CHUNKS_PER_SIDE * CHUNKS_PER_SIDE * TILES_PER_CHUNK_SIDE * TILES_PER_CHUNK_SIDE

    private const val VERSIONED_MARKER = 255

    // Pixel-Bits
    internal const val P_NOT_GRASS = 0x1
    internal const val P_HAS_OVERLAYS = 0x2
    internal const val P_HEIGHT_BYTE = 0x40
    internal const val P_HAS_BIOME = 0x100000
    internal const val P_NEW_STATE = 0x200000
    internal const val P_NEW_BIOME = 0x400000
    internal const val P_BIOME_AS_INT = 0x800000
    internal const val P_TOP_HEIGHT = 0x1000000

    // Overlay-Bits
    internal const val O_NOT_WATER = 0x1
    internal const val O_LEGACY_INT = 0x4
    internal const val O_NEW_STATE = 0x400

    fun tileIndex(chunkX: Int, chunkZ: Int, tileX: Int, tileZ: Int): Int =
        ((chunkX * CHUNKS_PER_SIDE + chunkZ) * TILES_PER_CHUNK_SIDE + tileX) * TILES_PER_CHUNK_SIDE + tileZ

    @Throws(IOException::class)
    fun read(file: Path): RegionData = Files.newInputStream(file).use { read(it) }

    @Throws(IOException::class)
    fun read(zipped: InputStream): RegionData {
        val zip = ZipInputStream(zipped.buffered())
        zip.nextEntry ?: throw IOException("Leeres Zip, kein $ENTRY_NAME")
        return readRaw(DataInputStream(zip.buffered(1 shl 16)))
    }

    /**
     * Wie [read], prueft aber zusaetzlich, dass sich die Datei aus den gelesenen Daten byte-genau
     * wieder erzeugen laesst. Nur dann ist sicher, dass wirklich alles verstanden wurde; sonst gilt
     * die Datei als nicht unterstuetzt und wird vom Aufrufer unveraendert kopiert.
     */
    @Throws(IOException::class)
    fun readVerified(file: Path): RegionData {
        val original = Files.newInputStream(file).use { stream ->
            val zip = ZipInputStream(stream.buffered())
            zip.nextEntry ?: throw IOException("Leeres Zip, kein $ENTRY_NAME")
            zip.readBytes()
        }
        val data = readRaw(DataInputStream(original.inputStream()))
        val again = ByteArrayOutputStream(original.size)
        writeRaw(data, DataOutputStream(again))
        if (!again.toByteArray().contentEquals(original)) {
            throw UnsupportedRegionFormatException("Inhalt laesst sich nicht verlustfrei nachbilden", null)
        }
        return data
    }

    /** Liest den unkomprimierten Inhalt von `region.xaero`. */
    @Throws(IOException::class)
    fun readRaw(input: DataInputStream): RegionData {
        val marker = input.read()
        if (marker != VERSIONED_MARKER) {
            throw UnsupportedRegionFormatException("Altes Format ohne Versionskennung", null)
        }
        val version = input.readInt()
        if (version != SUPPORTED_VERSION) {
            throw UnsupportedRegionFormatException(
                "Formatversion ${version ushr 16}.${version and 0xFFFF} wird nicht unterstuetzt", version,
            )
        }

        val states = ArrayList<BlockStateKey>()
        val biomes = ArrayList<String>()
        val tiles = arrayOfNulls<Tile>(TILE_COUNT)
        val seenChunks = BooleanArray(CHUNK_COUNT)

        while (true) {
            val coords = input.read()
            if (coords == -1) break
            val chunkX = coords shr 4
            val chunkZ = coords and 15
            if (chunkX >= CHUNKS_PER_SIDE || chunkZ >= CHUNKS_PER_SIDE) {
                throw IOException("Ungueltige Kachel-Chunk-Koordinate $chunkX/$chunkZ")
            }
            val chunkIndex = chunkX * CHUNKS_PER_SIDE + chunkZ
            if (seenChunks[chunkIndex]) throw IOException("Kachel-Chunk $chunkX/$chunkZ doppelt gespeichert")
            seenChunks[chunkIndex] = true

            for (tileX in 0 until TILES_PER_CHUNK_SIDE) {
                for (tileZ in 0 until TILES_PER_CHUNK_SIDE) {
                    val first = input.readInt()
                    if (first == -1) continue
                    val pixels = arrayOfNulls<Pixel>(PIXELS_PER_TILE)
                    for (i in 0 until PIXELS_PER_TILE) {
                        pixels[i] = readPixel(if (i == 0) first else input.readInt(), input, states, biomes)
                    }
                    val interpretation = input.readUnsignedByte()
                    val caveStart = input.readInt()
                    val caveDepth = input.readUnsignedByte()
                    @Suppress("UNCHECKED_CAST")
                    tiles[tileIndex(chunkX, chunkZ, tileX, tileZ)] =
                        Tile(pixels as Array<Pixel>, interpretation, caveStart, caveDepth)
                }
            }
        }
        return RegionData(tiles, seenChunks)
    }

    private fun readPixel(
        rawParams: Int,
        input: DataInputStream,
        states: MutableList<BlockStateKey>,
        biomes: MutableList<String>,
    ): Pixel {
        var state: BlockStateKey? = null
        if (rawParams and P_NOT_GRASS != 0) {
            state = readState(rawParams and P_NEW_STATE != 0, input, states)
        }
        val heightByte = if (rawParams and P_HEIGHT_BYTE != 0) input.readUnsignedByte() else -1
        val topHeight = if (rawParams and P_TOP_HEIGHT != 0) input.readUnsignedByte() else -1

        var overlays: List<Overlay> = emptyList()
        if (rawParams and P_HAS_OVERLAYS != 0) {
            val count = input.readUnsignedByte()
            val list = ArrayList<Overlay>(count)
            repeat(count) { list.add(readOverlay(input, states)) }
            overlays = list
        }

        var biome: String? = null
        if (rawParams and P_HAS_BIOME != 0) {
            if (rawParams and P_NEW_BIOME != 0) {
                if (rawParams and P_BIOME_AS_INT != 0) {
                    throw UnsupportedRegionFormatException("Numerische Biom-IDs werden nicht unterstuetzt", null)
                }
                biome = input.readUTF()
                biomes.add(biome)
            } else {
                val index = input.readInt()
                biome = biomes.getOrNull(index) ?: throw IOException("Biom-Palettenindex $index ungueltig")
            }
        }
        return Pixel(rawParams and (P_NEW_STATE or P_NEW_BIOME).inv(), state, heightByte, topHeight, overlays, biome)
    }

    private fun readOverlay(input: DataInputStream, states: MutableList<BlockStateKey>): Overlay {
        val rawParams = input.readInt()
        var state: BlockStateKey? = null
        if (rawParams and O_NOT_WATER != 0) {
            state = readState(rawParams and O_NEW_STATE != 0, input, states)
        }
        val legacy = if (rawParams and O_LEGACY_INT != 0) input.readInt() else 0
        return Overlay(rawParams and O_NEW_STATE.inv(), state, legacy)
    }

    private fun readState(isNew: Boolean, input: DataInputStream, states: MutableList<BlockStateKey>): BlockStateKey {
        if (isNew) {
            val key = BlockStateKey(NbtRaw.readNamedTag(input))
            states.add(key)
            return key
        }
        val index = input.readInt()
        return states.getOrNull(index) ?: throw IOException("Blockzustand-Palettenindex $index ungueltig")
    }

    @Throws(IOException::class)
    fun write(data: RegionData, file: Path) {
        Files.newOutputStream(file).use { write(data, it) }
    }

    @Throws(IOException::class)
    fun write(data: RegionData, target: OutputStream) {
        val zip = ZipOutputStream(target.buffered())
        zip.putNextEntry(ZipEntry(ENTRY_NAME))
        val out = DataOutputStream(zip.buffered(1 shl 16))
        writeRaw(data, out)
        out.flush()
        zip.closeEntry()
        zip.finish()
        zip.flush()
    }

    @Throws(IOException::class)
    fun writeRaw(data: RegionData, out: DataOutputStream) {
        out.write(VERSIONED_MARKER)
        out.writeInt(SUPPORTED_VERSION)
        val states = HashMap<BlockStateKey, Int>()
        val biomes = HashMap<String, Int>()

        for (chunkX in 0 until CHUNKS_PER_SIDE) {
            for (chunkZ in 0 until CHUNKS_PER_SIDE) {
                val base = tileIndex(chunkX, chunkZ, 0, 0)
                val tilesPerChunk = TILES_PER_CHUNK_SIDE * TILES_PER_CHUNK_SIDE
                val listed = data.listedChunks[chunkX * CHUNKS_PER_SIDE + chunkZ]
                if (!listed && (0 until tilesPerChunk).none { data.tiles[base + it] != null }) continue

                out.write((chunkX shl 4) or chunkZ)
                for (t in 0 until tilesPerChunk) {
                    val tile = data.tiles[base + t]
                    if (tile == null) {
                        out.writeInt(-1)
                        continue
                    }
                    for (pixel in tile.pixels) writePixel(pixel, out, states, biomes)
                    out.write(tile.interpretationVersion)
                    out.writeInt(tile.caveStart)
                    out.write(tile.caveDepth)
                }
            }
        }
    }

    private fun writePixel(
        pixel: Pixel,
        out: DataOutputStream,
        states: MutableMap<BlockStateKey, Int>,
        biomes: MutableMap<String, Int>,
    ) {
        var params = pixel.params
        val stateIndex = pixel.state?.let { states[it] }
        if (pixel.state != null && stateIndex == null) params = params or P_NEW_STATE
        val biomeIndex = pixel.biome?.let { biomes[it] }
        if (pixel.biome != null && biomeIndex == null) params = params or P_NEW_BIOME
        check(params != -1) { "Pixel-Parameter duerfen nicht -1 sein" }

        out.writeInt(params)
        pixel.state?.let { writeState(it, stateIndex, out, states) }
        if (pixel.heightByte >= 0) out.write(pixel.heightByte)
        if (pixel.topHeight >= 0) out.write(pixel.topHeight)
        if (params and P_HAS_OVERLAYS != 0) {
            out.write(pixel.overlays.size)
            for (overlay in pixel.overlays) writeOverlay(overlay, out, states)
        }
        pixel.biome?.let {
            if (biomeIndex != null) {
                out.writeInt(biomeIndex)
            } else {
                out.writeUTF(it)
                biomes[it] = biomes.size
            }
        }
    }

    private fun writeOverlay(overlay: Overlay, out: DataOutputStream, states: MutableMap<BlockStateKey, Int>) {
        var params = overlay.params
        val stateIndex = overlay.state?.let { states[it] }
        if (overlay.state != null && stateIndex == null) params = params or O_NEW_STATE
        out.writeInt(params)
        overlay.state?.let { writeState(it, stateIndex, out, states) }
        if (params and O_LEGACY_INT != 0) out.writeInt(overlay.legacyInt)
    }

    private fun writeState(
        state: BlockStateKey,
        knownIndex: Int?,
        out: DataOutputStream,
        states: MutableMap<BlockStateKey, Int>,
    ) {
        if (knownIndex != null) {
            out.writeInt(knownIndex)
        } else {
            out.write(state.bytes)
            states[state] = states.size
        }
    }
}

/** Die Datei hat ein Format, das dieser Codec bewusst nicht anfasst. */
class UnsupportedRegionFormatException(message: String, val version: Int?) : IOException(message)

/** Ein Blockzustand als roher, unveraendert uebernommener NBT-Block (Paletten-Schluessel). */
class BlockStateKey(val bytes: ByteArray) {
    private val hash = bytes.contentHashCode()
    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean =
        this === other || (other is BlockStateKey && hash == other.hash && bytes.contentEquals(other.bytes))
}

class Overlay(val params: Int, val state: BlockStateKey?, val legacyInt: Int)

class Pixel(
    /** Parameter ohne die Paletten-Bits "neu", die beim Schreiben neu vergeben werden. */
    val params: Int,
    val state: BlockStateKey?,
    /** -1, wenn nicht vorhanden. */
    val heightByte: Int,
    /** -1, wenn nicht vorhanden. */
    val topHeight: Int,
    val overlays: List<Overlay>,
    val biome: String?,
)

/** Eine 16x16-Kachel (ein Minecraft-Chunk). */
class Tile(val pixels: Array<Pixel>, val interpretationVersion: Int, val caveStart: Int, val caveDepth: Int)

/** Eine Region (512x512 Bloecke) als 32x32 Kacheln; fehlende Kacheln sind `null`. */
class RegionData(
    val tiles: Array<Tile?>,
    /** Kachel-Chunks, die in der Datei aufgefuehrt waren, auch wenn sie keine Kachel enthalten. */
    val listedChunks: BooleanArray = BooleanArray(RegionCodec.CHUNK_COUNT),
) {
    init {
        require(tiles.size == RegionCodec.TILE_COUNT)
        require(listedChunks.size == RegionCodec.CHUNK_COUNT)
    }

    val tileCount: Int get() = tiles.count { it != null }
}

/** Kopiert NBT-Daten byte-genau, ohne sie zu interpretieren. */
internal object NbtRaw {
    private const val MAX_DEPTH = 512

    /** Liest einen benannten Wurzel-Tag (Typ, Name, Inhalt) und gibt genau dessen Bytes zurueck. */
    fun readNamedTag(input: DataInputStream): ByteArray {
        val buffer = ByteArrayOutputStream(96)
        val out = DataOutputStream(buffer)
        val type = input.readUnsignedByte()
        out.write(type)
        if (type != 0) {
            copyString(input, out)
            copyPayload(type, input, out, 0)
        }
        return buffer.toByteArray()
    }

    private fun copyString(input: DataInputStream, out: DataOutputStream) {
        val length = input.readUnsignedShort()
        out.writeShort(length)
        copyBytes(input, out, length.toLong())
    }

    private fun copyBytes(input: DataInputStream, out: DataOutputStream, count: Long) {
        if (count < 0) throw IOException("Negative NBT-Laenge")
        var remaining = count
        val chunk = ByteArray(minOf(remaining, 8192L).toInt().coerceAtLeast(1))
        while (remaining > 0) {
            val read = input.read(chunk, 0, minOf(remaining, chunk.size.toLong()).toInt())
            if (read < 0) throw EOFException("NBT-Daten abgeschnitten")
            out.write(chunk, 0, read)
            remaining -= read
        }
    }

    private fun copyPayload(type: Int, input: DataInputStream, out: DataOutputStream, depth: Int) {
        if (depth > MAX_DEPTH) throw IOException("NBT zu tief verschachtelt")
        when (type) {
            1 -> copyBytes(input, out, 1)
            2 -> copyBytes(input, out, 2)
            3, 5 -> copyBytes(input, out, 4)
            4, 6 -> copyBytes(input, out, 8)
            7 -> copyBytes(input, out, copyLength(input, out).toLong())
            8 -> copyString(input, out)
            9 -> {
                val elementType = input.readUnsignedByte()
                out.write(elementType)
                val count = copyLength(input, out)
                if (elementType == 0 && count > 0) throw IOException("NBT-Liste vom Typ END mit Inhalt")
                repeat(count) { copyPayload(elementType, input, out, depth + 1) }
            }
            10 -> while (true) {
                val childType = input.readUnsignedByte()
                out.write(childType)
                if (childType == 0) break
                copyString(input, out)
                copyPayload(childType, input, out, depth + 1)
            }
            11 -> copyBytes(input, out, copyLength(input, out) * 4L)
            12 -> copyBytes(input, out, copyLength(input, out) * 8L)
            else -> throw IOException("Unbekannter NBT-Typ $type")
        }
    }

    private fun copyLength(input: DataInputStream, out: DataOutputStream): Int {
        val length = input.readInt()
        if (length < 0) throw IOException("Negative NBT-Laenge")
        out.writeInt(length)
        return length
    }
}
