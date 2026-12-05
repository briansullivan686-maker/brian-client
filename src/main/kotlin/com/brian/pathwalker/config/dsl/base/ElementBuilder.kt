/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.dsl.base

@Suppress("UNCHECKED_CAST")
abstract class ElementBuilder<T : ElementBuilder<T>>(
    open val parent: String? = null
) {
    var description: String? = null

    fun description(description: String): T = apply {
        this.description = description
    } as T
}
