package com.brian.pathwalker.module.impl

import com.brian.pathwalker.module.base.MinerModule
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerClient
import com.pathwalker.mining.MithrilMiner

/**
 * Mithril Miner: stands where it is started and mines the mithril (and titanium) in reach, turning to each block with
 * your own hand. The mining engine with the Dwarven Mines' blocks (com.pathwalker.mining.MithrilMiner); its page is the
 * one every miner has (MinerModule).
 */
object MithrilMinerModule : MinerModule(
    "Mithril Miner",
    "Stands still and mines the mithril in reach, turning to each block with your own hand. Waits for it to grow back.",
    howToUse = "Stand by mithril, drill in hand, press the toggle key.",
    toggleKeyDefault = InputConstants.KEY_J,
    kinds = MithrilMiner.KINDS,
    settings = { it.mithril },
    miner = { PathWalkerClient.mithrilMiner() },
)
