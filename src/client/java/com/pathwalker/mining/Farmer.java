package com.pathwalker.mining;

import com.pathwalker.PathWalkerConfig;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Farming: the harvest engine (HarvestEngine) over a field of crops, with a hoe, as the user farms: a step, a sweep of the
 * view across the crops ahead, the next step. It walks the farmland (soul sand for nether wart) and breaks the crops
 * standing on it that are fully grown, each kind switched on or off in its menu.
 * A broken crop is a seedling until it has grown again (and air for a moment, before the server's seedling arrives).
 */
public final class Farmer extends HarvestEngine {
	public static final List<WalkKind> KINDS = List.of(
		crop("wheat", "Wheat", "The Hub's and the Barn's wheat.", Blocks.WHEAT),
		crop("carrots", "Carrots", "Carrots on farmland.", Blocks.CARROTS),
		crop("potatoes", "Potatoes", "Potatoes on farmland.", Blocks.POTATOES),
		crop("beetroot", "Beetroot", "Beetroot on farmland.", Blocks.BEETROOTS),
		new WalkKind("wart", "Nether wart", "Nether wart on soul sand.", false,
			state -> state.is(Blocks.NETHER_WART) && state.getValue(NetherWartBlock.AGE) >= NetherWartBlock.MAX_AGE,
			state -> state.is(Blocks.NETHER_WART) && state.getValue(NetherWartBlock.AGE) < NetherWartBlock.MAX_AGE));

	public Farmer(Minecraft minecraft, PathWalkerConfig config) {
		super(minecraft, config, "Farming", "farm", blocks(config), () -> config.farming);
	}

	private static WalkKind crop(String key, String label, String description, net.minecraft.world.level.block.Block block) {
		return new WalkKind(key, label, description, true,
			state -> state.is(block) && ((CropBlock) block).isMaxAge(state),
			state -> state.is(block) && !((CropBlock) block).isMaxAge(state));
	}

	private static WalkBlocks blocks(PathWalkerConfig config) {
		return new WalkBlocks("crops",
			state -> grown(config, state),
			state -> state.isAir() || KINDS.stream().anyMatch(kind -> kind.growing().test(state)),
			state -> state.is(Blocks.FARMLAND) || state.is(Blocks.SOUL_SAND),
			item -> item.is(ItemTags.HOES), "hoe");
	}

	private static boolean grown(PathWalkerConfig config, BlockState state) {
		for (WalkKind kind : KINDS) {
			if (kind.grown().test(state)) {
				return config.farming.mines(kind);
			}
		}
		return false;
	}

	/** The settings a new player starts with: the user's own farming (HarvestSettings). */
	public static HarvestSettings defaults() {
		return new HarvestSettings();
	}
}
