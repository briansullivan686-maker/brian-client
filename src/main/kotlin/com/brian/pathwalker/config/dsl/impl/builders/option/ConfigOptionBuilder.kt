/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.dsl.impl.builders.option

import com.mojang.blaze3d.platform.InputConstants
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.data.base.IConfigElementData
import com.brian.pathwalker.config.dsl.base.ElementBuilder
import com.brian.pathwalker.config.dsl.impl.builders.config.ConfigMainBuilder
import foo.starred.kontext.api.data.Observable
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

class ConfigOptionBuilder<T>(
    val builder: ConfigMainBuilder,
    private val default: T,
    private val data: IConfigElementData,
    parent: String? = null
) : ElementBuilder<ConfigOptionBuilder<T>>(parent), ReadOnlyProperty<Any?, T> {
    private val calls = mutableListOf<(ConfigOptionBuilder<T>) -> Unit>()
    private var bool = false

    val state = Observable(default)

    val value: T
        get() = state.value

    lateinit var key: String
        private set

    fun unique(key: String): ConfigOptionBuilder<T> {
        this.key = "${builder.key}.$key"
        fn()
        return this
    }

    fun resolve(block: (ConfigOptionBuilder<T>) -> Unit) = apply {
        calls += block
    }

    operator fun provideDelegate(thisRef: Any?, property: KProperty<*>): ReadOnlyProperty<Any?, T> {
        if (!::key.isInitialized) key = "${builder.key}.${property.name}"
        fn()
        return this
    }

    override fun getValue(thisRef: Any?, property: KProperty<*>): T {
        return state.value
    }

    private fun fn() {
        if (bool) return

        bool = true
        builder.feature.option(data.with(key, parent, description))

        ConfigManager.observe(key) {
            @Suppress("UNCHECKED_CAST")
            state.value = when (default) {
                is Int -> (it as? Number)?.toInt()
                is Double -> (it as? Number)?.toDouble()
                is Float -> (it as? Number)?.toFloat()
                is Long -> (it as? Number)?.toLong()
                is InputConstants.Key -> when (it) {
                    is InputConstants.Key -> it
                    is String -> runCatching { InputConstants.getKey(it) }.getOrNull()
                    else -> null
                }
                else -> it
            } as? T ?: default
        }

        for (c in calls) c(this)
    }
}
