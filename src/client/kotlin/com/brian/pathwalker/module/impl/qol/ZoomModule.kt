package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import com.mojang.blaze3d.platform.InputConstants
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui
import kotlin.math.exp
import kotlin.math.pow

/**
 * Hold a key to zoom in like a spyglass. The scroll wheel zooms further in or out while the key is held (the hotbar stays
 * where it is), and the mouse slows down to match, so aiming at a distant block is as easy as at a near one.
 */
object ZoomModule : Module(
    "Zoom",
    "Hold a key to zoom in like a spyglass; scroll to zoom further.",
    ConfigCategory.VISUALS
) {
    private val key by config.keybind("Zoom key", InputConstants.KEY_C)
        .description("Hold it to zoom; let go to zoom back out. A keyboard key.")
    private val amount by config.slider("Zoom", 4.0, 1.5, 10.0, "x", double = true)
        .description("How far in it zooms when you press the key.")
    private val scroll by config.switch("Scroll to adjust", true)
        .description("While zoomed, the scroll wheel zooms in and out instead of changing the hotbar slot. Each zoom starts again from the setting above.")
    private val smooth by config.switch("Smooth", true)
        .description("Glides in and out instead of snapping.")
    private val slowMouse by config.switch("Slower mouse", true)
        .description("Turns the view slower the further in you are, so the aim doesn't jump about.")

    private var held = false
    /** The zoom wanted now, and the one shown, which glides to it. */
    private var target = 1.0
    private var shown = 1.0
    private var last = System.nanoTime()

    init {
        com.brian.pathwalker.event.core.on<TickEvent.Client.Start> {
            val now = enabled && client.player != null && MinecraftGui.screen == null && isDown()
            if (now && !held) target = amount
            held = now
        }
    }

    /** For the checks: the zoom key taken as held. */
    var forceHeld = false

    private fun isDown(): Boolean {
        if (forceHeld) return true
        val k = key
        if (k == InputConstants.UNKNOWN || k.value < 0) return false
        return k.type.name == "KEYSYM" && InputConstants.isKeyDown(k.value)
    }

    /** What the field of view is divided by this frame. */
    fun factor(): Double {
        val wanted = if (held) target else 1.0
        val t = System.nanoTime()
        val dt = ((t - last) / 1.0E9).coerceIn(0.0, 0.1)
        last = t
        shown = if (!smooth) wanted else shown + (wanted - shown) * (1.0 - exp(-dt * 14.0))
        if (kotlin.math.abs(shown - wanted) < 0.002) shown = wanted
        return shown
    }

    fun scrolled(amount: Double): Boolean {
        if (!enabled || !held || !scroll || amount == 0.0 || MinecraftGui.screen != null) return false
        target = (target * 1.25.pow(if (amount > 0) 1.0 else -1.0)).coerceIn(1.25, 30.0)
        return true
    }

    fun mouseScale(): Double = if (enabled && slowMouse && shown > 1.0) 1.0 / shown else 1.0

    /** For the checks: whether the zoom key is taken as held. */
    val zooming: Boolean
        get() = held
}
