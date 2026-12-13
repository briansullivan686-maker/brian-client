/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.dsl.impl.builders.group

import com.brian.pathwalker.config.data.impl.ConfigGroupElementData
import com.brian.pathwalker.config.dsl.base.ConfigScope
import com.brian.pathwalker.config.dsl.base.ElementBuilder
import com.brian.pathwalker.config.dsl.impl.builders.config.ConfigMainBuilder
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

class ConfigGroupBuilder(
    override val builder: ConfigMainBuilder,
    private val name: String,
    private val collapsed: Boolean = true,
    parent0: String? = null
) : ElementBuilder<ConfigGroupBuilder>(parent0), ConfigScope, ReadOnlyProperty<Any?, ConfigGroupBuilder> {
    override val parent: String
        get() = key

    lateinit var key: String
        private set

    operator fun provideDelegate(thisRef: Any?, property: KProperty<*>): ReadOnlyProperty<Any?, ConfigGroupBuilder> {
        key = "${builder.key}.expandable_${property.name}"

        val data = ConfigGroupElementData(name, key, collapsed, super<ElementBuilder>.parent, description)
        builder.feature.option(data)

        return this
    }

    override fun getValue(thisRef: Any?, property: KProperty<*>): ConfigGroupBuilder {
        return this
    }
}
