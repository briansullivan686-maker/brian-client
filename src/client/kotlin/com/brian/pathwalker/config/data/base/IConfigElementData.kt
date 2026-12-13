/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.data.base

interface IConfigElementData {
    val name: String
    val key: String
    val parent: String?
    val description: String?

    fun with(key: String, parent: String?, description: String?): IConfigElementData
}
