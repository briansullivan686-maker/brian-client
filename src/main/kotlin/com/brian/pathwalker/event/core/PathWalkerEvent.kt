/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.event.core

import com.brian.pathwalker.PathWalker
import foo.starred.kbus.data.event.base.KBusEvent

abstract class PathWalkerEvent : KBusEvent() {
    @Suppress("NOTHING_TO_INLINE")
    inline fun post(): Boolean {
        return post(PathWalker.BUS)
    }
}
