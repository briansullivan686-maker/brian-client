/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.event.dispatcher

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.event.core.on
import com.brian.pathwalker.event.impl.GuiEvent
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.event.impl.TickEvent
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents

/**
 * Bridges Fabric API callbacks onto the mod's event bus. Mixins post the
 * remaining events (HUD rendering in GuiMixin, raw key presses in KeyboardHandlerMixin).
 */
object EventDispatcher {
    fun init() {
        ClientTickEvents.START_CLIENT_TICK.register {
            TickEvent.Client.Start.post()
        }

        ClientTickEvents.END_CLIENT_TICK.register {
            TickEvent.Client.End.post()
        }

        ScreenEvents.BEFORE_INIT.register { _, screen, _, _ ->
            ScreenMouseEvents.allowMouseClick(screen).register { _, event ->
                !GuiEvent.Input.Mouse.Press(event).post()
            }

            ScreenMouseEvents.allowMouseRelease(screen).register { _, event ->
                !GuiEvent.Input.Mouse.Release(event).post()
            }

            ScreenMouseEvents.allowMouseScroll(screen).register { _, _, _, _, amount ->
                !GuiEvent.Input.Mouse.Scroll(amount).post()
            }

            ScreenKeyboardEvents.allowKeyPress(screen).register { _, event ->
                !GuiEvent.Input.Key.Press(event).post()
            }

            ScreenKeyboardEvents.allowKeyRelease(screen).register { _, event ->
                !GuiEvent.Input.Key.Release(event).post()
            }
        }

        // Open the config GUI with Right Shift while in-game (no other screen open).
        on<InputEvent.Keyboard.Press> {
            if (MinecraftGui.screen != null) return@on
            if (keyEvent.key() != PathWalker.OPEN_GUI_KEY) return@on
            client.execute { PathWalker.openGui() }
        }
    }
}
