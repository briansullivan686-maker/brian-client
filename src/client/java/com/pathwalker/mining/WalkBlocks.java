package com.pathwalker.mining;

import java.util.function.Predicate;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What a miner on the walk-and-break engine (WalkBreakEngine) breaks, and with what.
 *
 * what: the field's name in chat ("sand": "stand on sand to start"); breaks: the blocks it breaks (a crop only when
 * grown); placeholder: what a broken block turns into until it grows back (sandstone for sand, a seedling for a crop). The
 * same block laid there by nature is walked like dirt and never counted as broken; floor: for blocks that stand on the
 * ground (crops on farmland), the ground they stand on, which is what is walked. None (null) where the blocks broken are
 * the ground itself (sand); tool: the item it breaks with, picked from the hotbar; toolName: that item's name in chat
 * ("shovel": "put a shovel in your hotbar").
 */
public record WalkBlocks(String what, Predicate<BlockState> breaks, Predicate<BlockState> placeholder, Predicate<BlockState> floor,
	Predicate<ItemStack> tool, String toolName) {

	/** Whether what is broken stands on the ground (crops) rather than being the ground (sand). */
	public boolean raised() {
		return floor != null;
	}
}
