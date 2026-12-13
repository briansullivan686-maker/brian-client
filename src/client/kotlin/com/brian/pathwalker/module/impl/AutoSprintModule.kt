package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import com.mojang.blaze3d.platform.InputConstants
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * Sprints whenever you walk forward, as if the sprint key were held: the game's own rules still decide (not when
 * sneaking, too hungry, using an item or walking into a wall). While PathWalker or the Sand Miner walks, they hold
 * their own keys and this does nothing.
 */
object AutoSprintModule : Module(
    "Auto Sprint",
    "Sprints whenever you walk forward, so you never hold the sprint key.",
    ConfigCategory.MOVEMENT
) {
    private val notSneaking by config.switch("Not while sneaking", true)
        .description("Leaves sprint off while you hold sneak (the game would stop it anyway; this also keeps it from starting the moment you let go).")
    private val notInWater by config.switch("Not in water", false)
        .description("Leaves sprint off in water, so you swim at the normal speed.")

    /** Whether this module is the one holding the sprint key down. */
    private var holding = false

    init {
        com.brian.pathwalker.event.core.on<TickEvent.Client.Start> {
            val mc = client
            val player = mc.player
            val sprint = mc.options.keySprint
            val want = enabled && player != null && MinecraftGui.screen == null && mc.options.keyUp.isDown
                && !(notSneaking && mc.options.keyShift.isDown) && !(notInWater && player.isInWater)
            if (want && !sprint.isDown) {
                sprint.setDown(true)
                holding = true
            } else if (!want && holding) {
                holding = false
                // Back to what the key itself is doing, so a sprint key held by hand stays held.
                val key = InputConstants.getKey(sprint.saveString())
                sprint.setDown(key.type.name == "KEYSYM" && key.value >= 0 && InputConstants.isKeyDown(key.value))
            }
        }
    }

    /** For the GUI check: whether the sprint key is down because of this module. */
    val holdingNow: Boolean
        get() = holding
}
