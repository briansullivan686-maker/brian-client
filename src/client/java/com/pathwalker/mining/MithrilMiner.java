package com.pathwalker.mining;

import com.pathwalker.PathWalkerConfig;
import java.util.List;
import net.minecraft.client.Minecraft;

/**
 * The Mithril Miner: the mining engine (MiningEngine) with the Dwarven Mines' mithril and titanium. Its blocks are as
 * SkyBlockLab's mining.json and the Dwarven Mines have them; break times are guessed from their strength at gray's 26
 * ticks (a mithril drill) until it has seen each break.
 */
public final class MithrilMiner extends MiningEngine {
	public static final List<BlockKind> KINDS = List.of(
		BlockKind.of("gray", "Gray mithril", "Gray wool and cyan terracotta: the quickest to break.", 26, "gray_wool", "cyan_terracotta"),
		BlockKind.of("green", "Green mithril", "Prismarine, dark prismarine and prismarine bricks.", 42, "prismarine", "dark_prismarine", "prismarine_bricks"),
		BlockKind.of("blue", "Blue mithril", "Light blue wool: the slowest to break and worth the most.", 78, "light_blue_wool"),
		BlockKind.of("titanium", "Titanium", "Polished diorite. Needs a tool with enough breaking power.", 104, "polished_diorite"));

	public MithrilMiner(Minecraft minecraft, PathWalkerConfig config) {
		super(minecraft, "Mithril Miner", "mithril", KINDS, () -> config.mithril);
	}
}
