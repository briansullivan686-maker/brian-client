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

data class ConfigInformationElementData(
    override val name: String = "Information",
    override val key: String,
    val text: String,
    override val parent: String? = null,
    override val description: String? = null
) : IConfigElementData {
    override fun with(key: String, parent: String?, description: String?): ConfigInformationElementData {
        return copy(key = key, parent = parent, description = description)
    }
}
