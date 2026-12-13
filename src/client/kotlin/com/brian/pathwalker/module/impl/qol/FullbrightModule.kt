package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module

/** Full brightness in caves and at night, the way night vision lights the world, without the potion. */
object FullbrightModule : Module(
    "Fullbright",
    "Lights up caves and nights as if you had night vision.",
    ConfigCategory.VISUALS
) {
    private val brightness by config.slider("Brightness", 100, 10, 100, "%")
        .description("How strongly to light things: 100% is as bright as night vision.")

    fun strength(): Float = if (enabled) brightness.toFloat() / 100f else 0f
}
