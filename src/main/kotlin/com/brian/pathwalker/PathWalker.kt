@file:Suppress("ConstPropertyName")

/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker

import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.hud.impl.HudRenderer
import com.brian.pathwalker.config.hud.ui.HudElementEditorUI
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.event.dispatcher.EventDispatcher
import com.brian.pathwalker.module.Modules
import com.brian.pathwalker.module.impl.ThemeModule
import com.mojang.blaze3d.platform.InputConstants
import foo.starred.kbus.impl.KBus
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object PathWalker : ClientModInitializer {
    @JvmField
    val LOGGER: Logger = LoggerFactory.getLogger(Data.name)

    @JvmField
    val BUS: KBus = KBus()

    /** Key that opens the config GUI. Not shown in the GUI itself. */
    const val OPEN_GUI_KEY: Int = InputConstants.KEY_RSHIFT

    override fun onInitializeClient() {
        // Order matters: config values must be loaded before modules read them,
        // and modules must be registered before the GUI lists them.
        load(ConfigManager)
        load(HudRenderer)
        EventDispatcher.init()
        Modules.init()
        load(ConfigUI)
        load(HudElementEditorUI)
        ThemeModule.ready = true

        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            dispatcher.register(
                literal(Data.id)
                    .executes { openLater { ConfigUI.open() }; 1 }
                    .then(literal("config").executes { openLater { ConfigUI.open() }; 1 })
                    .then(literal("hud").executes { openLater { MinecraftGui.screen(HudElementEditorUI) }; 1 })
            )
        }

        ClientLifecycleEvents.CLIENT_STOPPING.register {
            ConfigManager.save(true)
        }

        LOGGER.info("{} {} loaded with {} modules", Data.name, Data.version, Modules.all.size)
    }

    /** Referencing a Kotlin object runs its initializer; this makes that explicit. */
    @Suppress("UNUSED_PARAMETER")
    private fun load(obj: Any) = Unit

    /**
     * Chat closes its own screen after running a command, which would close a
     * screen opened during the command. Defer to the next client tick instead.
     */
    private fun openLater(block: () -> Unit) {
        client.execute(block)
    }

    object Data {
        const val version: String = /*$ mod_version*/ "0.1.0"
        const val name: String = /*$ mod_name*/ "Brian Client"
        const val id: String = /*$ mod_id*/ "pathwalker"
    }
}
