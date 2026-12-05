/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.data.impl

import com.brian.pathwalker.config.data.base.IConfigElementData
import com.brian.pathwalker.config.dsl.impl.builders.config.ConfigMainBuilder
import com.brian.pathwalker.config.dsl.impl.builders.hud.ConfigHudBuilder
import com.brian.pathwalker.config.hud.data.element.HudElementCoordinateData

data class ConfigHudElementData(
    override val name: String,
    override val key: String,
    val default: Boolean,
    val coordinate: HudElementCoordinateData,
    val hud: ConfigHudBuilder,
    val config: ConfigMainBuilder,
    override val parent: String? = null,
    override val description: String? = null
) : IConfigElementData {
    override fun with(key: String, parent: String?, description: String?): ConfigHudElementData {
        return copy(key = key, parent = parent, description = description)
    }
}
