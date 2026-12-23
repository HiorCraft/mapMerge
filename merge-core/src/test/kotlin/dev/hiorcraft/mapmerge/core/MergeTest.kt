package dev.hiorcraft.mapmerge.core

import dev.hiorcraft.mapmerge.core.region.RegionCodec
import dev.hiorcraft.mapmerge.core.region.RegionMerger
import dev.hiorcraft.mapmerge.core.region.UnsupportedRegionFormatException
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MergeTest {
    @TempDir
    lateinit var temp: Path

    private fun raw(data: dev.hiorcraft.mapmerge.core.region.RegionData): ByteArray {
        val buffer = ByteArrayOutputStream()
        RegionCodec.writeRaw(data, DataOutputStream(buffer))
        return buffer.toByteArray()
    }

    /** Hash ueber alle Dateien (Pfad, Inhalt, Aenderungsdatum) eines Ordners. */
    private fun snapshot(folder: Path): Map<String, String> =
        Files.walk(folder).use { stream ->
            stream.filter { Files.isRegularFile(it) }.toList().associate { file ->
                val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
                folder.relativize(file).toString() to
                    digest.joinToString("") { "%02x".format(it) } + "@" + Files.getLastModifiedTime(file).toMillis()
            }
        }

    @Test
    fun `codec schreibt gelesene Daten byte-genau zurueck`() {
        val data = TestData.region(
            mapOf(
                0 to TestData.tile("minecraft:stone", 64, "minecraft:plains", variant = 5),
                RegionCodec.tileIndex(7, 7, 3, 3) to TestData.tile(null, 63, null),
                RegionCodec.tileIndex(2, 5, 1, 0) to TestData.tile("minecraft:dirt", 200, "minecraft:forest", variant = 9),
            ),
        )
        val first = raw(data)
        val reread = RegionCodec.readRaw(DataInputStream(ByteArrayInputStream(first)))
        assertEquals(3, reread.tileCount)
        assertContentEquals(first, raw(reread))

        val file = temp.resolve("0_0.zip")
        RegionCodec.write(data, file)
        assertContentEquals(first, raw(RegionCodec.read(file)))
    }

    @Test
    fun `unbekannte Formatversion wird abgelehnt`() {
        val file = TestData.writeUnknownVersion(temp, 0, 0, TestData.NEW)
        val error = assertFailsWith<UnsupportedRegionFormatException> { RegionCodec.read(file) }
        assertEquals((9 shl 16) or 9, error.version)
    }

    @Test
    fun `neueste Region gewinnt und Luecken werden aus aelteren gefuellt`() {
        val older = TestData.region((0..9).associateWith { TestData.tile("minecraft:stone", 64, "minecraft:plains") })
        val newer = TestData.region((5..14).associateWith { TestData.tile("minecraft:stone", 64, "minecraft:plains", 3) })
        val result = RegionMerger.merge(listOf(newer, older))

        assertEquals(15, result.data.tileCount)
        assertEquals(5, result.filledTiles)
        assertEquals(5, result.overlappingTiles)
        for (i in 0..4) assertTrue(result.data.tiles[i] === older.tiles[i], "Kachel $i aus dem aelteren Stand")
        for (i in 5..14) assertTrue(result.data.tiles[i] === newer.tiles[i], "Kachel $i aus dem neueren Stand")
        assertNull(result.data.tiles[15])
        assertFalse(result.looksLikeDifferentWorlds)
    }

    @Test
    fun `komplette Maps zusammenfuehren ohne die Originale anzufassen`() {
        val (old, new) = TestData.generate(temp)
        val before = snapshot(old.folder) + snapshot(new.folder).mapKeys { "neu/" + it.key }
        val target = old.folder.resolveSibling("mw\$mapmergetest")
        val progress = java.util.concurrent.atomic.AtomicInteger()

        val report = MapMerger.merge(listOf(old, new), target, { _, _ -> progress.incrementAndGet() })

        assertEquals(before, snapshot(old.folder) + snapshot(new.folder).mapKeys { "neu/" + it.key })
        assertEquals(6, report.regionsTotal)
        assertEquals(6, progress.get())
        assertEquals(3, report.regionsCopied) // 1,0 und 0,1 und die Hoehlenebene
        assertEquals(2, report.regionsMerged) // 0,0 und 2,0
        assertEquals(1, report.fallbackCopies.size)
        assertEquals(listOf(RegionRef("", 2, 0)), report.suspiciousRegions)

        // 0,0: Kacheln 0-4 alt, 5-14 neu
        val merged = RegionCodec.read(target.resolve("0_0.zip"))
        assertEquals(15, merged.tileCount)
        assertTrue(merged.tiles[7]!!.pixels[3].overlays.isNotEmpty(), "Kachel 7 stammt aus der neueren Map")
        assertTrue(merged.tiles[2]!!.pixels[3].overlays.isEmpty(), "Kachel 2 stammt aus der aelteren Map")

        // Nur in einer Map vorhanden: byte-gleich uebernommen
        assertContentEquals(Files.readAllBytes(old.folder.resolve("1_0.zip")), Files.readAllBytes(target.resolve("1_0.zip")))
        assertContentEquals(Files.readAllBytes(new.folder.resolve("0_1.zip")), Files.readAllBytes(target.resolve("0_1.zip")))
        assertTrue(Files.exists(target.resolve("caves").resolve("-16").resolve("0_0.zip")))

        // Unbekannte Version: neueste Datei unveraendert kopiert und gemeldet
        assertContentEquals(Files.readAllBytes(new.folder.resolve("3_0.zip")), Files.readAllBytes(target.resolve("3_0.zip")))
        assertEquals(RegionRef("", 3, 0), report.fallbackCopies[0].region)
        assertEquals("Neue Map", report.fallbackCopies[0].copiedFrom)

        // Kein Arbeitsordner bleibt liegen
        Files.list(target.parent).use { s -> assertTrue(s.noneMatch { it.fileName.toString().startsWith("mapmerge-staging") }) }
    }

    @Test
    fun `vorhandenes Ziel und Ziel in einer Quelle werden abgelehnt`() {
        val (old, new) = TestData.generate(temp)
        assertFailsWith<MapMergeException> { MapMerger.merge(listOf(old, new), new.folder) }
        assertFailsWith<MapMergeException> { MapMerger.merge(listOf(old, new), old.folder.resolve("unterordner")) }
        assertFailsWith<MapMergeException> { MapMerger.merge(listOf(old), old.folder.resolveSibling("x")) }
        assertFalse(Files.exists(old.folder.resolve("unterordner")))
    }

    @Test
    fun `Abbruch raeumt nur den eigenen Arbeitsordner auf`() {
        val (old, new) = TestData.generate(temp)
        val before = snapshot(old.folder.parent)
        val target = old.folder.resolveSibling("mw\$abbruch")
        assertFailsWith<java.util.concurrent.CancellationException> {
            MapMerger.merge(listOf(old, new), target, isCancelled = { true })
        }
        assertFalse(Files.exists(target))
        assertEquals(before, snapshot(old.folder.parent))
    }

    @Test
    fun `Waypoints sammeln, Duplikate entfernen, Sets behalten`() {
        TestData.generate(temp)
        val dir = temp.resolve("minimap").resolve("Multiplayer_test.example").resolve("dim%0")
        val sources = Files.list(dir).use { it.toList() }
        val target = dir.resolve("mw\$mapmergetest_Zusammen.txt")
        val result = WaypointMerger.mergeFiles(sources, target)

        assertEquals(3, result.sets)
        assertEquals(4, result.waypoints)
        assertEquals(1, result.duplicatesRemoved)
        val lines = Files.readAllLines(target, StandardCharsets.UTF_8)
        assertTrue("sets:gui.xaero_default:Portale:Farmen" in lines)
        // Das Duplikat "Basis" bleibt in der Fassung der neueren Datei (Farbe 11).
        assertNotNull(lines.singleOrNull { it.startsWith("waypoint:Basis:") && it.contains(":gui.xaero_default:") })
            .let { assertTrue(it.contains(":11:")) }
        assertEquals(1, lines.count { it.startsWith("waypoint:Basis:") && it.contains(":Portale:") })
        assertEquals(1, lines.count { it.startsWith("waypoint:Eisenfarm:") })
        assertEquals(1, lines.count { it.startsWith("waypoint:Nether:") })
    }

    @Test
    fun `Backup kopiert Regionen und Zusatzdateien in einen neuen Ordner`() {
        val (old, new) = TestData.generate(temp)
        val config = old.folder.resolveSibling("dimension_config.txt")
        val backup = Backup.create(listOf(old, new), listOf(config), temp.resolve("backups").resolve("b1"))
        assertEquals(10, backup.files)
        assertTrue(Files.exists(backup.folder.resolve("1-mw\$alt").resolve("caves").resolve("-16").resolve("0_0.zip")))
        assertTrue(Files.exists(backup.folder.resolve("_dateien").resolve("1-dimension_config.txt")))
        assertFailsWith<java.io.IOException> { Backup.create(listOf(old, new), emptyList(), backup.folder) }
    }
}
