package dev.hiorcraft.mapmerge.gui

import dev.hiorcraft.mapmerge.MergeJob
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.MultiLineTextWidget
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/** Zeigt Fortschritt und Ergebnis eines [MergeJob]; der Job selbst laeuft nicht auf dem Render-Thread. */
class MergeProgressScreen(private val parent: Screen, private val job: MergeJob) :
    Screen(Component.translatable("mapmerge.progress.title")) {
    private var shownVersion = -1

    override fun init() {
        shownVersion = job.version
        val titleWidth = font.width(title) + 4
        addRenderableWidget(StringWidget((width - titleWidth) / 2, 16, titleWidth, 10, title, font))

        val text = Component.empty()
        job.lines.forEachIndexed { index, line ->
            if (index > 0) text.append("\n\n")
            text.append(line)
        }
        val body = MultiLineTextWidget(text, font).setMaxWidth(width - 40).setCentered(true)
        body.setX((width - body.width) / 2)
        body.setY(40)
        addRenderableWidget(body)

        val y = height - 28
        when (job.phase) {
            MergeJob.Phase.RUNNING -> addRenderableWidget(
                Button.builder(Component.translatable("mapmerge.progress.cancel")) { job.cancel() }
                    .bounds(width / 2 - 75, y, 150, 20).build(),
            )
            MergeJob.Phase.AWAITING_DECISION -> {
                addRenderableWidget(
                    Button.builder(Component.translatable("mapmerge.progress.continue")) { job.continueAnyway() }
                        .bounds(width / 2 - 154, y, 150, 20).build(),
                )
                addRenderableWidget(
                    Button.builder(Component.translatable("mapmerge.progress.cancel")) { job.cancel() }
                        .bounds(width / 2 + 4, y, 150, 20).build(),
                )
            }
            MergeJob.Phase.FINISHED -> if (job.canDeleteSources) {
                addRenderableWidget(
                    Button.builder(Component.translatable("mapmerge.progress.delete_sources")) { confirmDelete() }
                        .bounds(width / 2 - 154, y, 150, 20).build(),
                )
                addRenderableWidget(
                    Button.builder(Component.translatable("mapmerge.progress.done")) { onClose() }
                        .bounds(width / 2 + 4, y, 150, 20).build(),
                )
            } else {
                addRenderableWidget(
                    Button.builder(Component.translatable("mapmerge.progress.done")) { onClose() }
                        .bounds(width / 2 - 75, y, 150, 20).build(),
                )
            }
        }
    }

    /** Loeschen ist nicht umkehrbar (bis auf das Backup) und braucht deshalb eine eigene Abfrage. */
    private fun confirmDelete() {
        val message = Component.translatable("mapmerge.delete.message", job.sourceCount)
        if (job.problemRegions > 0) {
            message.append("\n\n").append(Component.translatable("mapmerge.delete.warning", job.problemRegions))
        }
        minecraft.gui.setScreen(
            ConfirmScreen(
                { yes ->
                    if (yes) job.deleteSources()
                    minecraft.gui.setScreen(this)
                },
                Component.translatable("mapmerge.delete.title"),
                message,
            ),
        )
    }

    override fun tick() {
        super.tick()
        if (job.version != shownVersion) rebuildWidgets()
    }

    override fun shouldCloseOnEsc(): Boolean = job.phase == MergeJob.Phase.FINISHED

    override fun onClose() {
        minecraft.gui.setScreen(parent)
    }
}
