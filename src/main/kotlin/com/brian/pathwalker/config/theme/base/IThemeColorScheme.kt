/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.theme.base

import foo.starred.kontext.api.format.extension.color.alpha

interface IThemeColorScheme {
    val rgba: Int
    val argb: Int

    fun alpha(alpha: Float, rgba: Boolean = false): Int =
        if (rgba) this.rgba.alpha(alpha, rgba = true)
        else this.argb.alpha(alpha, rgba = false)
}
