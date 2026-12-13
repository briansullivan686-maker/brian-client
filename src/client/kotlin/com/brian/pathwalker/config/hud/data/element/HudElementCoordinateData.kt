/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.hud.data.element

data class HudElementCoordinateData(
    var x: Float = 20f,
    var y: Float = 20f,
    var width: Float = 0f,
    var height: Float = 0f,
    var scale: Float = 1f
) {
    val x1: Float
        get() = x + width

    val y1: Float
        get() = y + height
}
