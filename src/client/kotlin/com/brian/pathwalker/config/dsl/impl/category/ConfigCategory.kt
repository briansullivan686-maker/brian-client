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
 * Sidebar tabs in the config GUI, in this order: each lists the modules registered with it. Laid out like SkyBlock's
 * skills (the user, 2026-12-12): what the client is (General), getting about (Movement), a tab a skill (Mining, Farming,
 * Foraging, Combat), then the extras (Visuals, HUD, QOL). A tab with nothing in it yet says so. (There was an
 * Information landing page; the user had no use for it, 2026-12-11.)
 */
enum class ConfigCategory(val displayName: String) {
    GENERAL("General"),
    MOVEMENT("Movement"),
    MINING("Mining"),
    FARMING("Farming"),
    FORAGING("Foraging"),
    COMBAT("Combat"),
    VISUALS("Visuals"),
    HUD("HUD"),
    QOL("QOL")
    ;
}
