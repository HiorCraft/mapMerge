package dev.hiorcraft.mapmerge.gui

import dev.hiorcraft.mapmerge.MapMergeClient
import dev.hiorcraft.mapmerge.MergeJob
import dev.hiorcraft.mapmerge.bridge.MapContext
import dev.hiorcraft.mapmerge.bridge.MinimapBridge
import dev.hiorcraft.mapmerge.bridge.WorldMapBridge
import dev.hiorcraft.mapmerge.core.SourceMap
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Checkbox
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/** Auswahl der Maps des aktuellen Servers und der aktuellen Dimension. */
class MergeSelectScreen(private val parent: Screen) : Screen(Component.translatable("mapmerge.select.title")) {
    private var context: MapContext? = null
    private var loadError: Component? = null
    private val selected = LinkedHashSet<String>()
    private var name: String? = null
    private var startButton: Button? = null

    override fun init() {
        if (context == null && loadError == null) loadContext()
        val ctx = context
        var y = 16
        centered(title, y)
        y += 14

        if (ctx == null) {
            centered(loadError ?: Component.translatable("mapmerge.select.no_session"), y + 20)
            addRenderableWidget(
                Button.builder(Component.translatable("mapmerge.select.cancel")) { onClose() }
                    .bounds(width / 2 - 75, height - 28, 150, 20).build(),
            )
            return
        }

        centered(Component.translatable("mapmerge.select.context", ctx.serverId, ctx.dimensionId), y)
        y += 12
        centered(Component.translatable("mapmerge.select.hint"), y)
        y += 18

        // Maps in Spalten, damit auch viele Maps ohne Scrollen passen.
        val bottomReserved = 96
        val rowHeight = 22
        val rows = ((height - y - bottomReserved) / rowHeight).coerceAtLeast(1)
        val columns = ((ctx.maps.size + rows - 1) / rows).coerceAtLeast(1)
        val columnWidth = ((width - 40) / columns).coerceAtMost(220)
        val left = (width - columns * columnWidth) / 2
        ctx.maps.forEachIndexed { index, map ->
            val label = if (map.isCurrent) Component.translatable("mapmerge.select.current", map.displayName)
            else Component.literal(map.displayName)
            addRenderableWidget(
                Checkbox.builder(label, font)
                    .pos(left + (index / rows) * columnWidth, y + (index % rows) * rowHeight)
                    .maxWidth(columnWidth - 6)
                    .selected(map.id in selected)
                    .onValueChange { _, value ->
                        if (value) selected.add(map.id) else selected.remove(map.id)
                        updateStartButton()
                    }
                    .build(),
            )
        }

        var footer = height - bottomReserved + 6
        val nameLabel = Component.translatable("mapmerge.select.name")
        addRenderableWidget(StringWidget(width / 2 - 100, footer, 200, 10, nameLabel, font))
        footer += 12
        val box = EditBox(font, width / 2 - 100, footer, 200, 18, nameLabel)
        box.setMaxLength(48)
        box.value = name ?: Component.translatable("mapmerge.select.default_name").string
        box.setResponder {
            name = it
            updateStartButton()
        }
        name = box.value
        addRenderableWidget(box)
        footer += 24

        val waypointProblem = MapMergeClient.status.minimapProblem
        centered(
            if (waypointProblem != null) Component.translatable("mapmerge.select.no_waypoints", waypointProblem)
            else Component.translatable("mapmerge.select.safety"),
            footer,
        )
        footer += 14

        startButton = addRenderableWidget(
            Button.builder(Component.translatable("mapmerge.select.start")) { start(ctx) }
                .bounds(width / 2 - 154, footer, 150, 20).build(),
        )
        addRenderableWidget(
            Button.builder(Component.translatable("mapmerge.select.cancel")) { onClose() }
                .bounds(width / 2 + 4, footer, 150, 20).build(),
        )
        updateStartButton()
    }

    private fun loadContext() {
        try {
            val ctx = WorldMapBridge.currentContext()
            when {
                ctx == null -> loadError = Component.translatable("mapmerge.select.no_session")
                ctx.maps.size < 2 -> loadError = Component.translatable("mapmerge.select.too_few")
                else -> context = ctx
            }
        } catch (t: Throwable) {
            MapMergeClient.disable("Maps konnten nicht gelesen werden", t)
            loadError = Component.translatable("mapmerge.button.merge.disabled", t.toString())
        }
    }

    private fun centered(text: Component, y: Int) {
        val w = (width - 20).coerceAtMost(font.width(text) + 4)
        addRenderableWidget(StringWidget((width - w) / 2, y, w, 10, text, font))
    }

    private fun updateStartButton() {
        startButton?.active = selected.size >= 2 && !name.isNullOrBlank()
    }

    private fun start(ctx: MapContext) {
        val newName = name?.trim().orEmpty()
        val chosen = ctx.maps.filter { it.id in selected }
        if (chosen.size < 2 || newName.isEmpty()) return
        val client = minecraft
        try {
            val ids = chosen.map { it.id }
            // Alles, was Xaero-Zustand liest, passiert hier auf dem Client-Thread.
            val ticket = WorldMapBridge.requestSave(ctx, ids)
            val newId = WorldMapBridge.newMapId(ctx)
            val status = MapMergeClient.status
            val waypointContext = if (status.waypointsEnabled) MinimapBridge.context(ctx) else null
            val waypointFiles = waypointContext
                ?.let { MinimapBridge.saveAndFindFiles(it, ids).values.flatten() }.orEmpty()

            val job = MergeJob(
                client, ctx, chosen.map { SourceMap(it.id, it.displayName, it.folder) }, newId, newName,
                ticket, waypointContext, waypointFiles, status.minimapProblem,
            )
            client.gui.setScreen(MergeProgressScreen(parent, job))
            job.start()
        } catch (t: Throwable) {
            MapMergeClient.LOGGER.error("Zusammenfuehren konnte nicht gestartet werden", t)
            if (t is LinkageError) MapMergeClient.disable("Xaero-Schnittstelle passt nicht", t)
            context = null
            loadError = Component.translatable("mapmerge.result.failed", t.message ?: t.javaClass.simpleName)
            rebuildWidgets()
        }
    }

    override fun onClose() {
        minecraft.gui.setScreen(parent)
    }
}
