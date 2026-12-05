package com.brian.pathwalker.module

import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.PathWalkerModule
import com.brian.pathwalker.module.impl.ThemeModule
import com.brian.pathwalker.module.impl.WaypointManagerModule

/**
 * Explicit module registry. Add new modules to [all]; referencing a Kotlin
 * `object` here is what runs its initializer and registers its options.
 */
object Modules {
    val all: List<Module> by lazy {
        listOf(
            ThemeModule,
            PathWalkerModule,
            WaypointManagerModule,
        )
    }

    fun init() {
        all
    }
}
