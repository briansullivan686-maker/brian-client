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

sealed class TickEvent {
    sealed class Client {
        data object Start : PathWalkerEvent()
        data object End : PathWalkerEvent()
    }
}
