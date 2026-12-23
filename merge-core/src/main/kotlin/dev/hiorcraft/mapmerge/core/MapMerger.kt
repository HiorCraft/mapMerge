package dev.hiorcraft.mapmerge.core

import dev.hiorcraft.mapmerge.core.region.RegionCodec
import dev.hiorcraft.mapmerge.core.region.RegionData
import dev.hiorcraft.mapmerge.core.region.RegionMerger
import dev.hiorcraft.mapmerge.core.region.UnsupportedRegionFormatException
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Eine Quell-Map: ein Ordner mit `<x>_<z>.zip`-Regionen und optional `caves/<ebene>/`. */
data class SourceMap(val id: String, val displayName: String, val folder: Path)

data class RegionRef(val layer: String, val x: Int, val z: Int) {
    override fun toString(): String = if (layer.isEmpty()) "$x,$z" else "$layer: $x,$z"
}

/** Region, die nicht zusammengefuehrt, sondern unveraendert aus der neuesten Datei kopiert wurde. */
data class FallbackCopy(val region: RegionRef, val copiedFrom: String, val reason: String)

class MergeReport(
    val regionsTotal: Int,
    /** Nur in einer Map vorhanden: uebernommen. */
    val regionsCopied: Int,
    /** In mehreren Maps vorhanden und Kachel fuer Kachel zusammengefuehrt. */
    val regionsMerged: Int,
    /** In mehreren Maps vorhanden, die neueste deckte bereits alles ab. */
    val regionsNewestComplete: Int,
    val fallbackCopies: List<FallbackCopy>,
    /** Ueberlappende Regionen, deren Inhalt nach verschiedenen Welten aussieht. */
    val suspiciousRegions: List<RegionRef>,
) {
    val regionsOverlapping: Int get() = regionsMerged + regionsNewestComplete + fallbackCopies.size
}

fun interface MergeProgress {
    fun onRegionDone(done: Int, total: Int)
}

class MapMergeException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Fuehrt die Regionen mehrerer Map-Ordner in einen NEUEN Ordner zusammen.
 *
 * Garantien: Quellordner werden nur gelesen. Geschrieben wird zuerst in einen Arbeitsordner neben
 * dem Ziel, der erst nach vollstaendigem Erfolg auf den Zielnamen umbenannt wird. Bei Abbruch oder
 * Fehler wird ausschliesslich dieser selbst angelegte Arbeitsordner wieder entfernt.
 */
object MapMerger {
    private val REGION_FILE = Regex("^(-?\\d+)_(-?\\d+)\\.zip$")
    private val CAVE_LAYER = Regex("^-?\\d+$")
    private const val CAVES = "caves"

    private class Candidate(val source: SourceMap, val file: Path, val modified: Long, val order: Int)

    @Throws(IOException::class)
    fun merge(
        sources: List<SourceMap>,
        target: Path,
        progress: MergeProgress = MergeProgress { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): MergeReport {
        validate(sources, target)

        val regions = LinkedHashMap<RegionRef, MutableList<Candidate>>()
        sources.forEachIndexed { order, source -> scan(source, order, regions) }
        if (regions.isEmpty()) throw MapMergeException("Die ausgewaehlten Maps enthalten keine Regionen.")

        val staging = target.resolveSibling("mapmerge-staging-" + target.fileName + "-" + System.nanoTime())
        Files.createDirectories(staging)

        val copied = AtomicInteger()
        val merged = AtomicInteger()
        val newestComplete = AtomicInteger()
        val fallbacks = java.util.Collections.synchronizedList(ArrayList<FallbackCopy>())
        val suspicious = java.util.Collections.synchronizedList(ArrayList<RegionRef>())
        val done = AtomicInteger()
        val total = regions.size

        val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)
        val pool = Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "MapMerge-Merge").apply { isDaemon = true }
        }
        try {
            val futures = regions.map { (ref, candidates) ->
                pool.submit {
                    if (isCancelled()) throw CancellationException()
                    val layerDir = if (ref.layer.isEmpty()) staging else staging.resolve(ref.layer)
                    Files.createDirectories(layerDir)
                    val out = layerDir.resolve("${ref.x}_${ref.z}.zip")
                    // Neueste zuerst; bei gleichem Datum entscheidet die Auswahlreihenfolge.
                    val ordered = candidates.sortedWith(
                        compareByDescending<Candidate> { it.modified }.thenBy { it.order },
                    )
                    if (ordered.size == 1) {
                        copyUnchanged(ordered[0].file, out)
                        copied.incrementAndGet()
                    } else {
                        mergeRegion(ref, ordered, out, merged, newestComplete, fallbacks, suspicious)
                    }
                    progress.onRegionDone(done.incrementAndGet(), total)
                }
            }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
            pool.shutdown()
            if (isCancelled()) throw CancellationException()
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (t: Throwable) {
            pool.shutdownNow()
            pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
            deleteOwnDirectory(staging)
            when (t) {
                is CancellationException, is InterruptedException -> throw CancellationException("Abgebrochen")
                is IOException -> throw t
                else -> throw MapMergeException("Zusammenfuehren fehlgeschlagen: $t", t)
            }
        }

        return MergeReport(
            regionsTotal = total,
            regionsCopied = copied.get(),
            regionsMerged = merged.get(),
            regionsNewestComplete = newestComplete.get(),
            fallbackCopies = fallbacks.sortedBy { it.region.toString() },
            suspiciousRegions = suspicious.sortedBy { it.toString() },
        )
    }

    private fun mergeRegion(
        ref: RegionRef,
        newestFirst: List<Candidate>,
        out: Path,
        merged: AtomicInteger,
        newestComplete: AtomicInteger,
        fallbacks: MutableList<FallbackCopy>,
        suspicious: MutableList<RegionRef>,
    ) {
        val newest = newestFirst[0]
        val parsed = ArrayList<RegionData>(newestFirst.size)
        for (candidate in newestFirst) {
            try {
                parsed.add(readWithRetry(candidate.file))
            } catch (e: UnsupportedRegionFormatException) {
                copyUnchanged(newest.file, out)
                fallbacks.add(
                    FallbackCopy(ref, newest.source.displayName, "${candidate.source.displayName}: ${e.message}"),
                )
                return
            } catch (e: IOException) {
                copyUnchanged(newest.file, out)
                fallbacks.add(
                    FallbackCopy(
                        ref, newest.source.displayName,
                        "${candidate.source.displayName}: Datei nicht lesbar (${e.message ?: e.javaClass.simpleName})",
                    ),
                )
                return
            }
        }

        val result = RegionMerger.merge(parsed)
        if (result.looksLikeDifferentWorlds) suspicious.add(ref)
        if (result.filledTiles == 0) {
            // Nichts zu ergaenzen: die neueste Datei bleibt byte-genau erhalten.
            copyUnchanged(newest.file, out)
            newestComplete.incrementAndGet()
            return
        }
        val temp = out.resolveSibling(out.fileName.toString() + ".tmp")
        RegionCodec.write(result.data, temp)
        Files.move(temp, out, StandardCopyOption.ATOMIC_MOVE)
        // Gleiches Datum wie der neueste Stand, damit spaetere Zusammenfuehrungen stimmig bleiben.
        Files.setLastModifiedTime(out, Files.getLastModifiedTime(newest.file))
        merged.incrementAndGet()
    }

    /** Xaero ersetzt Regionsdateien beim Speichern; ein kurzer zweiter Versuch faengt das ab. */
    private fun readWithRetry(file: Path): RegionData {
        try {
            return RegionCodec.readVerified(file)
        } catch (e: UnsupportedRegionFormatException) {
            throw e
        } catch (e: IOException) {
            Thread.sleep(150)
            return RegionCodec.readVerified(file)
        }
    }

    private fun copyUnchanged(from: Path, to: Path) {
        Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES)
    }

    private fun validate(sources: List<SourceMap>, target: Path) {
        if (sources.size < 2) throw MapMergeException("Es muessen mindestens zwei Maps ausgewaehlt sein.")
        val targetAbs = target.toAbsolutePath().normalize()
        if (Files.exists(targetAbs)) throw MapMergeException("Der Zielordner existiert bereits: $targetAbs")
        val seen = HashSet<Path>()
        for (source in sources) {
            val folder = source.folder.toAbsolutePath().normalize()
            if (!Files.isDirectory(folder)) {
                throw MapMergeException("Map \"${source.displayName}\" hat keinen Ordner: $folder")
            }
            if (!seen.add(folder)) throw MapMergeException("Map \"${source.displayName}\" ist doppelt ausgewaehlt.")
            if (targetAbs.startsWith(folder) || folder.startsWith(targetAbs)) {
                throw MapMergeException("Der Zielordner darf nicht in einer Quell-Map liegen (oder umgekehrt).")
            }
        }
    }

    private fun scan(source: SourceMap, order: Int, into: MutableMap<RegionRef, MutableList<Candidate>>) {
        scanLayer(source, order, "", source.folder, into)
        val caves = source.folder.resolve(CAVES)
        if (Files.isDirectory(caves)) {
            Files.newDirectoryStream(caves).use { layers ->
                for (layer in layers) {
                    val name = layer.fileName.toString()
                    if (Files.isDirectory(layer) && CAVE_LAYER.matches(name)) {
                        scanLayer(source, order, "$CAVES/$name", layer, into)
                    }
                }
            }
        }
    }

    private fun scanLayer(
        source: SourceMap,
        order: Int,
        layer: String,
        dir: Path,
        into: MutableMap<RegionRef, MutableList<Candidate>>,
    ) {
        Files.newDirectoryStream(dir).use { files ->
            for (file in files) {
                val match = REGION_FILE.matchEntire(file.fileName.toString()) ?: continue
                if (!Files.isRegularFile(file)) continue
                val ref = RegionRef(layer, match.groupValues[1].toInt(), match.groupValues[2].toInt())
                into.getOrPut(ref) { ArrayList() }
                    .add(Candidate(source, file, Files.getLastModifiedTime(file).toMillis(), order))
            }
        }
    }

    /** Loescht nur den selbst angelegten Arbeitsordner. */
    private fun deleteOwnDirectory(dir: Path) {
        if (!Files.exists(dir) || !dir.fileName.toString().startsWith("mapmerge-staging-")) return
        try {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(d)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (_: IOException) {
            // Ein liegengebliebener Arbeitsordner ist harmlos; Xaero ignoriert ihn.
        }
    }
}
