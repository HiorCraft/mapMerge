package dev.hiorcraft.mapmerge.core

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Fuehrt die Waypoint-Dateien der Minimap zusammen (Textformat, eine Datei pro Map).
 *
 * Zeilen: `sets:<name>:<name>...` und
 * `waypoint:name:initials:x:y:z:color:disabled:type:set:...`. Unbekannte Felder am Zeilenende
 * werden unveraendert uebernommen. Duplikate sind Waypoints mit gleichem Namen und gleicher Position
 * im selben Set; es bleibt der Eintrag aus der neuesten Datei. Alle Sets bleiben erhalten.
 */
object WaypointMerger {
    const val DEFAULT_SET = "gui.xaero_default"

    private const val WAYPOINT = "waypoint"
    private const val SETS = "sets"
    private const val SET_FIELD = 9

    class Result(val lines: List<String>, val sets: Int, val waypoints: Int, val duplicatesRemoved: Int)

    /** @param newestFirst Inhalt der Quelldateien (Zeilen), die neueste zuerst. */
    fun merge(newestFirst: List<List<String>>): Result {
        val sets = LinkedHashSet<String>()
        val waypoints = LinkedHashMap<String, String>()
        val extras = LinkedHashMap<String, String>()
        var duplicates = 0

        for (file in newestFirst) {
            for (raw in file) {
                val line = raw.trimEnd('\r', '\n')
                if (line.isBlank() || line.startsWith("#")) continue
                val parts = line.split(":")
                when (parts[0]) {
                    SETS -> parts.drop(1).filter { it.isNotEmpty() }.forEach(sets::add)
                    WAYPOINT -> {
                        if (parts.size < 6) continue
                        val set = parts.getOrNull(SET_FIELD)?.takeIf { it.isNotEmpty() } ?: DEFAULT_SET
                        sets.add(set)
                        // Gleicher Name + gleiche Position (x, y, z) im selben Set.
                        val key = listOf(set, parts[1], parts[3], parts[4], parts[5]).joinToString("\u0000")
                        if (waypoints.putIfAbsent(key, line) != null) duplicates++
                    }
                    // Sonstige Einstellungen der Map (z. B. Slime-Chunk-Seed): neueste gewinnt.
                    else -> extras.putIfAbsent(parts[0], line)
                }
            }
        }
        if (sets.isEmpty()) sets.add(DEFAULT_SET)

        val out = ArrayList<String>(waypoints.size + extras.size + 4)
        out.addAll(extras.values)
        out.add(SETS + ":" + sets.joinToString(":"))
        out.add("#")
        out.add("#waypoint:name:initials:x:y:z:color:disabled:type:set:rotate_on_tp:tp_yaw:visibility_type:destination")
        out.add("#")
        out.addAll(waypoints.values)
        return Result(out, sets.size, waypoints.size, duplicates)
    }

    /** Liest die Quelldateien (neueste zuerst sortiert nach Aenderungsdatum) und schreibt [target]. */
    @Throws(IOException::class)
    fun mergeFiles(sourceFiles: List<Path>, target: Path): Result {
        if (Files.exists(target)) throw IOException("Waypoint-Zieldatei existiert bereits: $target")
        val newestFirst = sourceFiles
            .sortedByDescending { Files.getLastModifiedTime(it).toMillis() }
            .map { Files.readAllLines(it, StandardCharsets.UTF_8) }
        val result = merge(newestFirst)
        val temp = target.resolveSibling(target.fileName.toString() + ".mapmerge-tmp")
        Files.write(temp, result.lines, StandardCharsets.UTF_8)
        Files.move(temp, target)
        return result
    }
}
