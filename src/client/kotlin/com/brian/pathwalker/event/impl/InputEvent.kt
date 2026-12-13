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
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonInfo

sealed class InputEvent {
    sealed class Keyboard {
        data class Press(
            val keyEvent: KeyEvent
        ) : PathWalkerEvent(), KBusCancellableTrait

        data class Release(
            val keyEvent: KeyEvent
        ) : PathWalkerEvent()
    }

    sealed class Mouse {
        data class Press(
            val buttonInfo: MouseButtonInfo
        ) : PathWalkerEvent(), KBusCancellableTrait

        data class Release(
            val buttonInfo: MouseButtonInfo
        ) : PathWalkerEvent()
    }
}
