package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module

/** The camera stays still when you take damage, instead of jolting. */
object HurtShakeModule : Module(
    "Hide Hurt Shake",
    "Stops the camera jolting when you take damage.",
    ConfigCategory.VISUALS
)
