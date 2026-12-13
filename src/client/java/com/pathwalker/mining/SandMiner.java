package com.pathwalker.mining;

import com.pathwalker.PathWalkerConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.level.block.Blocks;

/**
 * Sand Miner: the walk-and-break engine (WalkBreakEngine) on sand, with a shovel. Dug sand is sandstone on the server
 * until it grows back; the desert's own sandstone is walked like dirt.
 */
public final class SandMiner extends WalkBreakEngine {
	public static final WalkBlocks SAND = new WalkBlocks("sand",
		state -> state.is(Blocks.SAND) || state.is(Blocks.RED_SAND),
		state -> state.is(Blocks.SANDSTONE) || state.is(Blocks.RED_SANDSTONE),
		null,
		item -> item.is(ItemTags.SHOVELS), "shovel");

	public SandMiner(Minecraft minecraft, PathWalkerConfig config) {
		super(minecraft, config, "Sand Miner", "sand", SAND, () -> config.sand);
	}
}
