/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.data.impl

import com.mojang.blaze3d.platform.InputConstants
import com.brian.pathwalker.config.data.base.IConfigElementData

data class ConfigKeybindElementData(
    override val name: String,
    override val key: String,
    val default: InputConstants.Key,
    override val parent: String? = null,
    override val description: String? = null
) : IConfigElementData {
    override fun with(key: String, parent: String?, description: String?): ConfigKeybindElementData {
        return copy(key = key, parent = parent, description = description)
    }
}
