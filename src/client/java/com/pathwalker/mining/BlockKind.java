package com.pathwalker.mining;

import java.util.Set;

/**
 * A kind of block a miner on the mining engine (MiningEngine) mines: one switch in its module's "Blocks to mine".
 *
 * key: kept in its settings and the menu (a short word, never changed once released); label and description: the switch
 * in the menu; blocks: the blocks' names (minecraft:..., without "minecraft:"); guessedTicks: how long it is taken to
 * break, in ticks, until the engine has seen it break with the tool in hand (only the first few are timed by it);
 * onByDefault: whether its switch starts on.
 */
public record BlockKind(String key, String label, String description, Set<String> blocks, int guessedTicks, boolean onByDefault) {
	public BlockKind {
		blocks = Set.copyOf(blocks);
	}

	/** A kind whose switch starts on. */
	public static BlockKind of(String key, String label, String description, int guessedTicks, String... blocks) {
		return new BlockKind(key, label, description, Set.of(blocks), guessedTicks, true);
	}
}
