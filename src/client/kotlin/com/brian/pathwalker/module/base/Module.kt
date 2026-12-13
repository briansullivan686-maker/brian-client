@file:Suppress("PropertyName")

/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.module.base

import com.brian.pathwalker.config.dsl.impl.builders.config.ConfigMainBuilder
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.core.PathWalkerEvent
import foo.starred.kbus.data.node.KBusNode
import foo.starred.kbus.extensions.runWhen
import foo.starred.kontext.api.data.Observable
import foo.starred.kontext.api.format.extension.string.camelCased

/**
 * Base class for every module shown in the config GUI.
 *
 * `name` becomes the module's config key (camelCased), `category` decides which
 * sidebar tab it appears under and `default` is whether it starts enabled.
 * Event handlers registered with [on] only fire while the module is enabled.
 */
open class Module(
    name: String,
    description: String,
    category: ConfigCategory,
    default: Boolean = false
) {
    val _key: String = name.camelCased()
    val config: ConfigMainBuilder = ConfigMainBuilder(_key, name, description, category, default).also { it.module = this }
    val observable: Observable<Boolean> = config.state

    val enabled: Boolean
        get() = observable.value

    protected inline fun <reified T : PathWalkerEvent> on(priority: Int = 0, noinline handler: T.() -> Unit): KBusNode<*> {
        return com.brian.pathwalker.event.core.on<T>(priority, handler).runWhen(observable)
    }
}
