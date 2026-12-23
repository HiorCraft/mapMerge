package dev.hiorcraft.mapmerge.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Legt vor dem Zusammenfuehren eine Kopie der Quelldaten an. Es wird nur gelesen und in einen neuen,
 * noch nicht existierenden Ordner geschrieben.
 */
object Backup {
    private val REGION_FILE = Regex("^-?\\d+_-?\\d+\\.zip$")
    private val CAVE_LAYER = Regex("^-?\\d+$")

    class Result(val folder: Path, val files: Int, val bytes: Long)

    /**
     * @param backupFolder neuer Ordner fuer dieses Backup (darf noch nicht existieren)
     * @param extraFiles einzelne Dateien (z. B. Map-Konfiguration, Waypoints), landen in `_dateien/`
     */
    @Throws(IOException::class)
    fun create(
        sources: List<SourceMap>,
        extraFiles: List<Path>,
        backupFolder: Path,
        isCancelled: () -> Boolean = { false },
    ): Result {
        if (Files.exists(backupFolder)) throw IOException("Backup-Ordner existiert bereits: $backupFolder")
        Files.createDirectories(backupFolder)
        var files = 0
        var bytes = 0L

        fun copy(from: Path, to: Path) {
            if (isCancelled()) throw java.util.concurrent.CancellationException("Abgebrochen")
            Files.createDirectories(to.parent)
            Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES)
            files++
            bytes += Files.size(to)
        }

        fun copyRegions(from: Path, to: Path) {
            Files.newDirectoryStream(from).use { stream ->
                for (file in stream) {
                    val name = file.fileName.toString()
                    if (Files.isRegularFile(file) && REGION_FILE.matches(name)) copy(file, to.resolve(name))
                }
            }
        }

        sources.forEachIndexed { index, source ->
            // Index voran, damit gleich benannte Ordner nie kollidieren.
            val mapTarget = backupFolder.resolve("${index + 1}-" + safeName(source.folder.fileName.toString()))
            copyRegions(source.folder, mapTarget)
            val caves = source.folder.resolve("caves")
            if (Files.isDirectory(caves)) {
                Files.newDirectoryStream(caves).use { layers ->
                    for (layer in layers) {
                        val name = layer.fileName.toString()
                        if (Files.isDirectory(layer) && CAVE_LAYER.matches(name)) {
                            copyRegions(layer, mapTarget.resolve("caves").resolve(name))
                        }
                    }
                }
            }
        }
        extraFiles.filter { Files.isRegularFile(it) }.forEachIndexed { index, file ->
            copy(file, backupFolder.resolve("_dateien").resolve("${index + 1}-" + file.fileName.toString()))
        }
        return Result(backupFolder, files, bytes)
    }

    fun safeName(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|]"), "-")
}
