package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module
import kotlin.math.roundToInt

/** The fire that covers the screen while you burn: lower and fainter, or not drawn at all. */
object FireOverlayModule : Module(
    "No Fire Overlay",
    "Shrinks the fire covering the screen when you burn, or hides it.",
    ConfigCategory.VISUALS
) {
    private val mode by config.selector("Fire", listOf("Lower", "Hidden"), 0)
        .description("Lower keeps a little fire at the bottom of the screen so you still know you are burning; Hidden draws none.")
    private val lower by config.slider("How much lower", 30, 0, 60, "%")
        .description("How far down the fire is pushed, out of the way of what you are looking at.")
    private val opacity by config.slider("Opacity", 60, 10, 100, "%")
        .description("How see-through the fire is: 100% is the game's own.")

    fun hidden(): Boolean = enabled && mode == 1

    /** Vanilla draws the fire 0.3 down; this pushes it further, up to another 0.6. */
    fun height(vanilla: Float): Float = if (enabled) vanilla - 0.6f * lower / 100f else vanilla

    fun color(vanilla: Int): Int {
        if (!enabled) return vanilla
        val alpha = ((vanilla ushr 24) * opacity / 100f).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (vanilla and 0xFFFFFF)
    }
}
