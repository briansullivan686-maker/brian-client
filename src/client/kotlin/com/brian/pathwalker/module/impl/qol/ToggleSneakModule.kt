package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.qol.QolPanel.Row
import com.brian.pathwalker.module.impl.qol.QolPanel.startAt
import com.mojang.blaze3d.platform.InputConstants
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * Press sneak once to start sneaking and again to stop, instead of holding it. The sneak key stays held for you until the
 * next press; dying, leaving the world or switching the module off lets go of it.
 */
object ToggleSneakModule : Module(
    "Toggle Sneak",
    "Press sneak once to sneak, again to stop, instead of holding it.",
    ConfigCategory.MOVEMENT
) {
    private val hud by config.hud("Sneaking box") {
        preview { QolPanel.draw(this, listOf(Row("Sneaking", "toggled", Theme.Lavender.argb)), least = 0f) }
        constrain { QolPanel.size(listOf(Row("Sneaking", "toggled")), least = 0f) }
        render { if (toggled && client.player != null) QolPanel.draw(this, listOf(Row("Sneaking", "toggled", Theme.Lavender.argb)), least = 0f) }
    }.description("A small box while sneak is toggled on, so you know why you are slow.")

    private var toggled = false
    private var holding = false

    init {
        hud.startAt(440f, 400f)
        com.brian.pathwalker.event.core.on<InputEvent.Keyboard.Press> {
            if (!enabled || MinecraftGui.screen != null || client.player == null) return@on
            if (!client.options.keyShift.matches(keyEvent)) return@on
            client.execute { toggled = !toggled }
        }
        com.brian.pathwalker.event.core.on<TickEvent.Client.Start> {
            val player = client.player
            if (!enabled || player == null || !player.isAlive) toggled = false
            val want = toggled && MinecraftGui.screen == null
            val shift = client.options.keyShift
            if (want) {
                if (!shift.isDown) shift.setDown(true)
                holding = true
            } else if (holding) {
                holding = false
                val key = InputConstants.getKey(shift.saveString())
                shift.setDown(key.type.name == "KEYSYM" && key.value >= 0 && InputConstants.isKeyDown(key.value))
            }
        }
    }

    /** For the checks. */
    val sneakToggled: Boolean
        get() = toggled
}
