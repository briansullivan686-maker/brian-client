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
import foo.starred.kbus.data.node.KBusNode
import foo.starred.kbus.extensions.on

inline fun <reified T : KBusEvent> on(priority: Int = 0, noinline handler: T.() -> Unit): KBusNode<T> {
    return PathWalker.BUS.on(priority, handler)
}
