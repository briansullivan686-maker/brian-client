package com.brian.pathwalker.module

import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.AutoSprintModule
import com.brian.pathwalker.module.impl.FailsafesModule
import com.brian.pathwalker.module.impl.PathfindingModule
import com.brian.pathwalker.module.impl.RotationsModule
import com.brian.pathwalker.module.impl.SandMinerModule
import com.brian.pathwalker.module.impl.FarmingModule
import com.brian.pathwalker.module.impl.MithrilMinerModule
import com.brian.pathwalker.module.impl.ThemeModule
import com.brian.pathwalker.module.impl.TreeOverlayModule
import com.brian.pathwalker.module.impl.ForagingModule
import com.brian.pathwalker.module.impl.GuiLabModule
import com.brian.pathwalker.module.impl.qol.*

/**
 * Explicit module registry. Add new modules to [all]; referencing a Kotlin
 * `object` here is what runs its initializer and registers its options.
 */
object Modules {
    val all: List<Module> by lazy {
        listOf(
            ThemeModule,
            PathfindingModule,
            RotationsModule,
            SandMinerModule,
            FarmingModule,
            MithrilMinerModule,
            ForagingModule,
            TreeOverlayModule,
            FailsafesModule,
            AutoSprintModule,
            FullbrightModule,
            ZoomModule,
            CoordinatesModule,
            FpsPingModule,
            HurtShakeModule,
            FireOverlayModule,
            ToggleSneakModule,
            InventorySearchModule,
            PickupLogModule,
            DurabilityWarningModule,
            ClockModule,
            GuiLabModule,
        )
    }

    fun init() {
        all
    }
}
