/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.event.impl

import com.brian.pathwalker.event.core.PathWalkerEvent
import foo.starred.kbus.data.event.traits.KBusCancellableTrait
import foo.starred.kontext.api.format.extension.string.stripped
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent

sealed class GuiEvent {
    sealed class Render {
        sealed class Any {
            data class Pre(
                val graphics: GuiGraphicsExtractor
            ) : PathWalkerEvent()

            data class Main(
                val graphics: GuiGraphicsExtractor
            ) : PathWalkerEvent()

            data class Post(
                val graphics: GuiGraphicsExtractor
            ) : PathWalkerEvent()
        }

        sealed class Screen {
            data class Pre(
                val graphics: GuiGraphicsExtractor
            ) : PathWalkerEvent(), KBusCancellableTrait

            data class Post(
                val graphics: GuiGraphicsExtractor
            ) : PathWalkerEvent()
        }
    }

    sealed class Open {
        data class Container(
            val screen: AbstractContainerScreen<*>
        ) : PathWalkerEvent() {
            val stripped = screen.title.stripped()
        }

        data class Any(
            val screen: Screen
        ) : PathWalkerEvent() {
            val stripped = screen.title.stripped()
        }
    }

    sealed class Close {
        data class Container(
            val screen: AbstractContainerScreen<*>
        ) : PathWalkerEvent() {
            val stripped = screen.title.stripped()
        }

        data class Any(
            val screen: Screen
        ) : PathWalkerEvent() {
            val stripped = screen.title.stripped()
        }
    }

    sealed class Input {
        sealed class Key {
            data class Press(
                val keyEvent: KeyEvent
            ) : PathWalkerEvent(), KBusCancellableTrait

            data class Release(
                val keyEvent: KeyEvent
            ) : PathWalkerEvent()
        }

        sealed class Mouse {
            data class Press(
                val keyEvent: MouseButtonEvent
            ) : PathWalkerEvent(), KBusCancellableTrait

            data class Release(
                val keyEvent: MouseButtonEvent
            ) : PathWalkerEvent()

            data class Scroll(
                val amount: Double
            ) : PathWalkerEvent(), KBusCancellableTrait
        }
    }
}
