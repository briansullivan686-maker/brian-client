/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.dsl.impl.category

/**
 * Sidebar tabs in the config GUI. [INFO] is the landing page (not a module
 * category); every other entry lists the modules registered with it.
 */
enum class ConfigCategory(val displayName: String) {
    INFO("Information"),
    GENERAL("General"),
    PATHING("Pathing"),
    RENDER("Render"),
    HUD("HUD")
    ;
}
