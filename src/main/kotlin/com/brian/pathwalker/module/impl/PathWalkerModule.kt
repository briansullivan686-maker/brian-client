package com.brian.pathwalker.module.impl

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.api.messaging.Chat
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.impl.catppuccin.MochaColorScheme
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import com.mojang.blaze3d.platform.InputConstants
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui
import foo.starred.kontext.abstraction.text.measurer.MinecraftFontMeasurer
import foo.starred.kontext.abstraction.text.renderer.MinecraftFontRenderer
import foo.starred.kontext.api.text.parser.impl.parse

/**
 * Template module that declares one of every option type.
 *
 * Every `by config.xxx(...)` line registers an option in the GUI and gives you a
 * property that always holds the current (saved) value. The config key is
 * `<moduleKey>.<propertyName>`, e.g. `pathWalker.nodeSpacing`.
 *
 * All logic here is a stub that only logs values. Replace the TODOs with your own code.
 */
object PathWalkerModule : Module(
    "Path Walker",
    "Example module showing every config widget.",
    ConfigCategory.GENERAL
) {
    // --- Information + variables -------------------------------------------------
    private val _help by config.information(
        "How to use",
        "Press <#B4BEFE>Add Waypoint<reset> to record your position. Use the variables below in <#B4BEFE>Path Name<reset>."
    )
    private val _vars by config.variables("Variables", listOf("{waypoints}", "{mode}", "{name}"))

    // --- Switches ---------------------------------------------------------------
    // The module's own on/off state is the ON/OFF pill in the module list (`enabled`).
    // "Enabled" below is an extra walker-level switch you can toggle from a keybind.
    private val walkerEnabled by config.switch("Enabled", false).description("Whether the walker is active.")
    private val loopPath by config.switch("Loop Path").description("Start again from the first waypoint when finished.")

    // --- Slider -----------------------------------------------------------------
    private val nodeSpacing by config.slider("Node Spacing", 3, 1, 10, " blocks").description("Distance between generated path nodes.")

    // --- Selector / multi-selector ---------------------------------------------
    private val pathModes = listOf("Shortest", "Waypoint Order", "Custom")
    private val pathMode by config.selector("Path Mode", pathModes)
    private val avoidOptions = listOf("Water", "Lava", "Drops", "Mobs")
    private val avoid by config.multiSelector("Avoid", avoidOptions, listOf(0, 1))

    // --- Text input -------------------------------------------------------------
    private val pathName by config.input("Path Name", "path-{waypoints}", "Name used when saving")

    // --- Keybinds ---------------------------------------------------------------
    private val toggleKey by config.keybind("Toggle Walker", InputConstants.KEY_P)
    private val addWaypointKey by config.keybind("Add Waypoint", InputConstants.KEY_O)
    private val clearKey by config.keybind("Clear Path")

    // --- Collapsible group ------------------------------------------------------
    private val render by config.group("Render")
    private val showPathLine by render.switch("Show Path Line", true)
    private val lineWidth by render.slider("Line Width", 2, 1, 10)
    private val pathColor by render.colorPicker("Path Color", MochaColorScheme.Lavender.argb)
    private val nodeColor by render.colorPicker("Node Color", MochaColorScheme.Peach.argb)

    // --- Buttons ----------------------------------------------------------------
    private val _save by config.button("Save Path") {
        Chat.info("Save Path pressed: name='${resolvedName()}', mode=${pathModes[pathMode]}") // TODO: write path to disk
    }
    private val _load by config.button("Load Path") {
        Chat.info("Load Path pressed: name='${resolvedName()}'") // TODO: read path from disk
    }
    private val _clear by config.button("Clear Waypoints") {
        WaypointManagerModule.clear()
    }

    // --- HUD element (move it in /pathwalker hud) -------------------------------
    private val statusHud by config.hud("Path Status") {
        val example = listOf("<#B4BEFE>Path Walker", "Waypoints: <white>3", "Mode: <white>Shortest", "Walker: <#A6E3A1>ON")

        preview { lines(example) }
        constrain { size(example) }
        render { lines(statusLines()) }
    }

    init {
        // Keybind handlers. `on<...>` only fires while the module is enabled (ON pill).
        on<InputEvent.Keyboard.Press> {
            if (MinecraftGui.screen != null) return@on

            when (keyEvent.key()) {
                toggleKey.value -> {
                    val next = !walkerEnabled
                    ConfigManager.update("${_key}.walkerEnabled", next)
                    Chat.info("Walker ${if (next) "<#A6E3A1>enabled" else "<#F38BA8>disabled"}")
                }

                addWaypointKey.value -> {
                    val player = client.player ?: return@on
                    val pos = player.blockPosition()
                    WaypointManagerModule.add(pos.x, pos.y, pos.z)
                }

                clearKey.value -> WaypointManagerModule.clear()
            }
        }

        var ticks = 0
        on<TickEvent.Client.End> {
            if (!walkerEnabled) return@on
            if (++ticks % 100 != 0) return@on

            // TODO: your walker logic goes here. This stub only logs the current settings.
            PathWalker.LOGGER.info(
                "[PathWalker] mode={} spacing={} loop={} avoid={} line={} width={} pathColor=#{} nodeColor=#{} waypoints={}",
                pathModes[pathMode], nodeSpacing, loopPath, avoid.map { avoidOptions[it] }, showPathLine, lineWidth,
                Integer.toHexString(pathColor), Integer.toHexString(nodeColor), WaypointManagerModule.waypoints.size
            )
        }
    }

    private fun resolvedName(): String = pathName
        .replace("{waypoints}", WaypointManagerModule.waypoints.size.toString())
        .replace("{mode}", pathModes.getOrElse(pathMode) { "?" })
        .replace("{name}", "Brian Client")

    private fun statusLines(): List<String> = listOf(
        "<#B4BEFE>Path Walker",
        "Waypoints: <white>${WaypointManagerModule.waypoints.size}",
        "Mode: <white>${pathModes.getOrElse(pathMode) { "?" }}",
        "Walker: ${if (walkerEnabled) "<#A6E3A1>ON" else "<#F38BA8>OFF"}",
    )

    private fun net.minecraft.client.gui.GuiGraphicsExtractor.lines(lines: List<String>) {
        val height = MinecraftFontMeasurer.constrain("A".parse()).second.toFloat() + 1f
        pose().pushMatrix()
        for (line in lines) {
            MinecraftFontRenderer.extract(this, line.parse())
            pose().translate(0f, height)
        }
        pose().popMatrix()
    }

    private fun size(lines: List<String>): Pair<Number, Number> {
        val sizes = lines.map { MinecraftFontMeasurer.constrain(it.parse()) }
        val height = sizes.first().second.toFloat() + 1f
        return sizes.maxOf { it.first.toFloat() } to height * lines.size
    }
}
