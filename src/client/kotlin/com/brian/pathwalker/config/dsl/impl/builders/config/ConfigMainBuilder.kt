/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.dsl.impl.builders.config

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.base.ConfigScope
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module
import foo.starred.kontext.api.data.Observable

class ConfigMainBuilder(
    val key: String,
    name: String,
    description: String,
    category: ConfigCategory,
    private val default: Boolean = false
) : ConfigScope {
    val feature = ConfigManager.feature(name, description, category, key, default)
    val state = Observable(default)

    override val builder: ConfigMainBuilder
        get() = this

    val value: Boolean
        get() = state.value

    var module: Module? = null
        internal set

    init {
        PathWalker.LOGGER.debug("Feature added for {}: {}", key, feature)

        ConfigManager.observe(key) {
            state.value = it as? Boolean ?: default
        }
    }
}
