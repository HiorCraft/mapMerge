package dev.hiorcraft.mapmerge

import dev.hiorcraft.mapmerge.bridge.WorldMapBridge
import dev.hiorcraft.mapmerge.bridge.XaeroCompat
import dev.hiorcraft.mapmerge.gui.MergeSelectScreen
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.contents.TranslatableContents
import org.slf4j.LoggerFactory

object MapMergeClient : ClientModInitializer {
    val LOGGER = LoggerFactory.getLogger("MapMerge")!!

    private const val BUTTON_WIDTH = 110
    private const val XAERO_DELETE_KEY = "gui.xaero_delete"
    private const val BUTTON_HEIGHT = 20

    /** Wird einmal beim Start ermittelt; bei unpassender Xaero-Version bleibt das Addon aus. */
    lateinit var status: XaeroCompat.Status
        private set

    @Volatile
    private var disabledReason: String? = null
    private var noticeShown = false

    override fun onInitializeClient() {
        status = try {
            XaeroCompat.check()
        } catch (t: Throwable) {
            LOGGER.error("Versionspruefung fehlgeschlagen, MapMerge bleibt aus", t)
            XaeroCompat.Status("Versionspruefung fehlgeschlagen: $t", "nicht geprueft", null, null)
        }
        disabledReason = status.worldMapProblem

        if (status.enabled) {
            LOGGER.info("MapMerge aktiv (World Map {}, Minimap {})", status.worldMapVersion, status.minimapVersion ?: "-")
            status.minimapProblem?.let { LOGGER.warn("Waypoints werden nicht zusammengefuehrt: {}", it) }
        } else {
            LOGGER.warn("MapMerge ist deaktiviert: {}", disabledReason)
        }

        ScreenEvents.AFTER_INIT.register { client, screen, _, _ ->
            if (!isMapScreen(screen)) return@register
            // Der Button sitzt in Xaeros Map-Auswahl, direkt unter dessen "Delete"-Button.
            val widgets = Screens.getWidgets(screen)
            val anchor = widgets.firstOrNull {
                (it.message.contents as? TranslatableContents)?.key == XAERO_DELETE_KEY
            } ?: return@register
            val reason = disabledReason
            val button = Button.builder(Component.translatable("mapmerge.button.merge")) {
                if (disabledReason == null) client.gui.setScreen(MergeSelectScreen(screen))
            }.bounds(anchor.x + anchor.width - BUTTON_WIDTH, anchor.y + anchor.height + 2, BUTTON_WIDTH, BUTTON_HEIGHT)
                .build()
            if (reason != null) {
                button.active = false
                button.setTooltip(Tooltip.create(Component.translatable("mapmerge.button.merge.disabled", reason)))
            }
            widgets.add(button)
        }

        ClientPlayConnectionEvents.JOIN.register { _, _, client ->
            if (noticeShown) return@register
            val message = disabledReason?.let { Component.translatable("mapmerge.chat.disabled", it) }
                ?: return@register
            noticeShown = true
            client.execute { client.player?.sendSystemMessage(message) }
        }
    }

    private fun isMapScreen(screen: Any?): Boolean = try {
        WorldMapBridge.isMapScreen(screen)
    } catch (t: Throwable) {
        disable("Kartenbildschirm nicht erkennbar", t)
        false
    }

    /** Schaltet das Addon nach einem unerwarteten Fehler an der Xaero-Schnittstelle ab. */
    fun disable(what: String, cause: Throwable) {
        if (disabledReason != null) return
        LOGGER.error("MapMerge wird deaktiviert: {}", what, cause)
        disabledReason = "$what (${cause.javaClass.simpleName})"
    }
}
