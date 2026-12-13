/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.modmenu

import com.terraformersmc.modmenu.api.ConfigScreenFactory
import com.terraformersmc.modmenu.api.ModMenuApi
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.module.base.Links
import net.minecraft.client.gui.screens.Screen

object ModMenuCompatibility : ModMenuApi {
    override fun getModConfigScreenFactory(): ConfigScreenFactory<*> {
        return ConfigScreenFactory { _: Screen? ->
            if (Links.pullAll()) ConfigUI.rebuild()
            ConfigUI
        }
    }
}
