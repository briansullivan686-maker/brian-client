package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.module.base.Module
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerClient
import com.pathwalker.mining.ForagingEngine
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * Foraging (com.pathwalker.mining.ForagingEngine): round your trees as you forage, chopping each from a couple of blocks
 * off; one break takes the whole tree with a Treecapitator. The trees are your Tree Overlay list for this place.
 */
object ForagingModule : Module(
    "Foraging",
    "Goes round the trees you marked green, in a loop that changes each time, chopping each one.",
    ConfigCategory.FORAGING,
    true
) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("How to use", "Mark trees green with the Tree Overlay, then press the toggle key.")
    private val toggleKey by config.keybind("Toggle key", InputConstants.KEY_G)
        .description("Starts foraging where you stand. Press it again to stop. The Stop key (M) stops it too.")
    private val turnSpeed by config.slider("Turn speed", 1.0, 0.5, 4.0, "x", double = true)
        .description("How fast it turns to each tree, times your own hand. 1 is as quick as you.")

    /** Called every tick (PathWalkerClient). */
    @JvmStatic
    /** The toggle key's name as the HUD shows it ("G"), or null when it is cleared. */
    fun keyName(): String? = toggleKey.takeIf { it != InputConstants.UNKNOWN }?.displayName?.string

    fun push() {
        ForagingEngine.settings(turnSpeed)
        PathWalkerClient.forager()?.let { if (it.isOn != enabled) it.setOn(enabled) }
    }

    init {
        com.brian.pathwalker.event.core.on<InputEvent.Keyboard.Press> {
            if (MinecraftGui.screen != null) return@on
            val key = toggleKey
            if (key == InputConstants.UNKNOWN || keyEvent.key() != key.value) return@on
            client.execute { toggle() }
        }
    }

    private fun toggle() {
        val forager = PathWalkerClient.forager() ?: return
        if (forager.isMining) {
            forager.stop("Stopped")
        } else {
            if (!enabled) observable.value = true
            forager.setOn(true)
            forager.start()
        }
    }
}
