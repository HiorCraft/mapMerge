package dev.hiorcraft.mapmerge

import dev.hiorcraft.mapmerge.bridge.MapContext
import dev.hiorcraft.mapmerge.bridge.MinimapBridge
import dev.hiorcraft.mapmerge.bridge.RegisterResult
import dev.hiorcraft.mapmerge.bridge.SaveTicket
import dev.hiorcraft.mapmerge.bridge.WaypointContext
import dev.hiorcraft.mapmerge.bridge.WorldMapBridge
import dev.hiorcraft.mapmerge.core.Backup
import dev.hiorcraft.mapmerge.core.MapMerger
import dev.hiorcraft.mapmerge.core.MergeReport
import dev.hiorcraft.mapmerge.core.SourceMap
import dev.hiorcraft.mapmerge.core.WaypointMerger
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Ein kompletter Zusammenfuehr-Vorgang. Laeuft auf einem eigenen Thread; nur das Anmelden bei Xaero
 * am Ende wird kurz auf den Client-Thread gelegt.
 */
class MergeJob(
    private val client: Minecraft,
    private val context: MapContext,
    private val sources: List<SourceMap>,
    private val newMapId: String,
    private val newMapName: String,
    private val saveTicket: SaveTicket,
    private val waypointContext: WaypointContext?,
    private val waypointFiles: List<Path>,
    private val waypointsDisabledReason: String?,
) {
    enum class Phase { RUNNING, AWAITING_DECISION, FINISHED }

    @Volatile var phase = Phase.RUNNING
        private set

    /** Aktueller Text fuer den Fortschrittsbildschirm; `version` aendert sich bei jeder Aktualisierung. */
    @Volatile var lines: List<Component> = emptyList()
        private set

    @Volatile var version = 0
        private set

    /** Nach erfolgreichem Merge mit live angemeldeter Map duerfen die Quell-Maps geloescht werden. */
    @Volatile var canDeleteSources = false
        private set

    val sourceCount: Int get() = sources.size

    /** Hinweis fuer die Sicherheitsabfrage: Regionen, die nicht sauber zusammengefuehrt wurden. */
    @Volatile var problemRegions = 0
        private set

    @Volatile private var cancelled = false
    private val decision = CompletableFuture<Boolean>()

    fun start() {
        Thread({ run() }, "MapMerge-Worker").apply { isDaemon = true }.start()
    }

    fun cancel() {
        cancelled = true
        decision.complete(false)
        if (phase != Phase.FINISHED) show(Component.translatable("mapmerge.progress.cancelling"))
    }

    fun continueAnyway() {
        decision.complete(true)
    }

    private fun show(vararg text: Component) {
        lines = text.toList()
        version++
    }

    private fun finish(text: List<Component>) {
        lines = text
        phase = Phase.FINISHED
        version++
    }

    private fun run() {
        try {
            waitForXaeroSave()
            checkCancelled()

            show(Component.translatable("mapmerge.progress.backup"))
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
            val backupFolder = client.gameDirectory.toPath().resolve("mapmerge").resolve("backups")
                .resolve(stamp + "_" + Backup.safeName(newMapId))
            val backup = Backup.create(sources, listOf(context.configFile) + waypointFiles, backupFolder) { cancelled }
            checkCancelled()

            show(Component.translatable("mapmerge.progress.merging", 0, "?"))
            var lastShown = 0L
            val report = MapMerger.merge(
                sources,
                context.dimensionFolder.resolve(newMapId),
                { done, total ->
                    val now = System.nanoTime()
                    if (done == total || now - lastShown > 100_000_000L) {
                        lastShown = now
                        if (!cancelled) show(Component.translatable("mapmerge.progress.merging", done, total))
                    }
                },
                { cancelled },
            )
            // Ab hier existiert die neue Map vollstaendig; ein Abbruch waere nur noch verwirrend.

            val result = ArrayList<Component>()
            result.add(Component.translatable("mapmerge.result.success", newMapName))
            result.addAll(describe(report))
            val waypointLine = mergeWaypoints()

            show(Component.translatable("mapmerge.progress.registering"))
            val registered = onClientThread {
                val map = WorldMapBridge.registerMap(context, newMapId, newMapName)
                val waypointsLoaded = waypointLine.second?.let { file ->
                    waypointContext != null && MinimapBridge.load(waypointContext, file)
                }
                map to waypointsLoaded
            }
            result.add(waypointLine.first)
            if (registered.second == false) result.add(Component.translatable("mapmerge.result.waypoints.restart"))
            result.add(
                Component.translatable(
                    if (registered.first == RegisterResult.REGISTERED) "mapmerge.result.registered"
                    else "mapmerge.result.restart",
                ),
            )
            result.add(Component.translatable("mapmerge.result.backup", client.gameDirectory.toPath().relativize(backup.folder).toString()))
            MapMergeClient.LOGGER.info(
                "Map {} ({}) erstellt: {} Regionen, {} zusammengefuehrt, {} unveraendert kopiert (Fallback), {} verdaechtig",
                newMapName, newMapId, report.regionsTotal, report.regionsMerged,
                report.fallbackCopies.size, report.suspiciousRegions.size,
            )
            report.fallbackCopies.forEach { MapMergeClient.LOGGER.warn("Region {} unveraendert aus \"{}\" kopiert: {}", it.region, it.copiedFrom, it.reason) }
            report.suspiciousRegions.forEach { MapMergeClient.LOGGER.warn("Region {} sieht nach verschiedenen Welten aus", it) }
            problemRegions = report.fallbackCopies.size + report.suspiciousRegions.size
            canDeleteSources = registered.first == RegisterResult.REGISTERED
            finish(result)
        } catch (e: CancellationException) {
            finish(listOf(Component.translatable("mapmerge.result.cancelled")))
        } catch (t: Throwable) {
            MapMergeClient.LOGGER.error("Zusammenfuehren fehlgeschlagen", t)
            if (t is LinkageError) MapMergeClient.disable("Xaero-Schnittstelle passt nicht", t)
            finish(listOf(Component.translatable("mapmerge.result.failed", t.message ?: t.javaClass.simpleName)))
        }
    }

    /**
     * Loescht die zusammengefuehrten Quell-Maps ueber Xaero. Nur auf dem Client-Thread und erst
     * nach ausdruecklicher Bestaetigung aufrufen; das Backup wurde vorher bereits angelegt.
     */
    fun deleteSources() {
        if (!canDeleteSources) return
        canDeleteSources = false
        val line = try {
            val deleted = WorldMapBridge.deleteMaps(context, sources.map { it.id })
            MapMergeClient.LOGGER.info("{} Quell-Maps nach dem Zusammenfuehren geloescht: {}", deleted, sources.map { it.displayName })
            if (deleted < 0) Component.translatable("mapmerge.result.delete.unavailable")
            else Component.translatable("mapmerge.result.deleted", deleted)
        } catch (t: Throwable) {
            MapMergeClient.LOGGER.error("Quell-Maps konnten nicht geloescht werden", t)
            if (t is LinkageError) MapMergeClient.disable("Xaero-Schnittstelle passt nicht", t)
            Component.translatable("mapmerge.result.delete.failed", t.message ?: t.javaClass.simpleName)
        }
        lines = lines + line
        version++
    }

    private fun checkCancelled() {
        if (cancelled) throw CancellationException()
    }

    /** Wartet, bis Xaero die offenen Regionen der aktiven Map geschrieben hat. */
    private fun waitForXaeroSave() {
        if (saveTicket.regionCount == 0) return
        show(Component.translatable("mapmerge.progress.saving", saveTicket.regionCount))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAVE_TIMEOUT_SECONDS)
        while (!WorldMapBridge.isSaveComplete(saveTicket)) {
            checkCancelled()
            if (System.nanoTime() > deadline) {
                phase = Phase.AWAITING_DECISION
                show(Component.translatable("mapmerge.progress.save_timeout", saveTicket.regionCount))
                val proceed = decision.get()
                phase = Phase.RUNNING
                if (!proceed) throw CancellationException()
                return
            }
            Thread.sleep(100)
        }
        // Xaero ersetzt die Datei erst nach dem Schreiben; kurz warten, bis das durch ist.
        Thread.sleep(250)
    }

    private fun describe(report: MergeReport): List<Component> {
        val out = ArrayList<Component>()
        out.add(
            Component.translatable(
                "mapmerge.result.regions",
                report.regionsTotal, report.regionsCopied, report.regionsMerged, report.regionsNewestComplete,
            ),
        )
        if (report.fallbackCopies.isNotEmpty()) {
            out.add(
                Component.translatable(
                    "mapmerge.result.fallback", report.fallbackCopies.size,
                    report.fallbackCopies.take(3).joinToString("; ") { it.region.toString() },
                ),
            )
        }
        if (report.suspiciousRegions.isNotEmpty()) {
            out.add(
                Component.translatable(
                    "mapmerge.result.suspicious", report.suspiciousRegions.size,
                    report.suspiciousRegions.take(3).joinToString("; "),
                ),
            )
        }
        return out
    }

    /** @return Ergebniszeile und, falls geschrieben, die neue Waypoint-Datei. */
    private fun mergeWaypoints(): Pair<Component, Path?> {
        if (waypointsDisabledReason != null) {
            return Component.translatable("mapmerge.result.waypoints.disabled", waypointsDisabledReason) to null
        }
        if (waypointContext == null || waypointFiles.isEmpty()) {
            return Component.translatable("mapmerge.result.waypoints.none") to null
        }
        show(Component.translatable("mapmerge.progress.waypoints"))
        return try {
            val target = waypointContext.directory.resolve(MinimapBridge.fileName(newMapId, newMapName))
            val merged = WaypointMerger.mergeFiles(waypointFiles, target)
            Component.translatable(
                "mapmerge.result.waypoints", merged.waypoints, merged.sets, merged.duplicatesRemoved,
            ) to target
        } catch (t: Throwable) {
            MapMergeClient.LOGGER.error("Waypoints konnten nicht zusammengefuehrt werden", t)
            Component.translatable("mapmerge.result.waypoints.failed", t.message ?: t.javaClass.simpleName) to null
        }
    }

    private fun <T> onClientThread(action: () -> T): T {
        val future = CompletableFuture<T>()
        client.execute {
            try {
                future.complete(action())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        return try {
            future.get(30, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    companion object {
        private const val SAVE_TIMEOUT_SECONDS = 20L
    }
}
