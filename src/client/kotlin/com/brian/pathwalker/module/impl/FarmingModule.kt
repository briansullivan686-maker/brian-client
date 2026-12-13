package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.HarvestModule
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerClient
import com.pathwalker.mining.Farmer

/**
 * Farming: as you farm. A step, then the view swept across the crops ahead with your hoe, breaking the grown ones and
 * leaving the growing ones, the next step. The harvest engine on crops (com.pathwalker.mining.Farmer), with a switch per
 * crop; the rest of its page is the one every harvest module has (HarvestModule).
 */
object FarmingModule : HarvestModule(
    "Farming",
    "Steps through the field and sweeps your hoe across the crops ahead, breaking the grown ones, the way you farm.",
    howToUse = "Stand in a crop field, hoe in hotbar, press the toggle key.",
    toggleKeyDefault = InputConstants.KEY_O,
    what = "crops",
    settings = { it.farming },
    miner = { PathWalkerClient.farmer() },
    kinds = Farmer.KINDS,
    category = ConfigCategory.FARMING,
)
