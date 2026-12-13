package com.brian.pathwalker.module.impl

import com.brian.pathwalker.module.base.WalkMinerModule
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerClient

/**
 * Sand Miner: PathWalker walks loops over the sand with the shovel on the ground ahead. The walk-and-break engine with
 * sand and a shovel (com.pathwalker.mining.SandMiner); its page is the one every walking miner has (WalkMinerModule).
 */
object SandMinerModule : WalkMinerModule(
    "Sand Miner",
    "PathWalker sprints big loops round the open sand with your shovel on the ground, clear of houses. No two alike.",
    howToUse = "Stand on flat sand, shovel in hotbar, press the toggle key.",
    toggleKeyDefault = InputConstants.KEY_K,
    what = "sand",
    settings = { it.sand },
    miner = { PathWalkerClient.sandMiner() },
)
