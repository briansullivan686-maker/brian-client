package com.pathwalker.mining;

import java.util.function.Predicate;
import net.minecraft.world.level.block.state.BlockState;

/**
 * One kind of block a walking miner can break, with its own switch in the module's menu (WalkMinerModule): wheat,
 * carrots. key: kept in the settings (WalkSettings.blocks); label and description: the switch; grown: broken only like
 * this (a crop when fully grown); growing: the same kind not ready yet, walked over and left.
 */
public record WalkKind(String key, String label, String description, boolean onByDefault, Predicate<BlockState> grown, Predicate<BlockState> growing) {
}
