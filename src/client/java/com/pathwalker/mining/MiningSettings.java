package com.pathwalker.mining;

import java.util.HashMap;
import java.util.Map;

/**
 * One miner's settings, kept in PathWalkerConfig (config/pathwalker.json) and shown in its module's menu page
 * (MinerModule). Every miner on the mining engine has the same ones.
 */
public final class MiningSettings {
	/** Which kinds of block it mines, by BlockKind.key; a kind not here is as its onByDefault. */
	public Map<String, Boolean> blocks = new HashMap<>();
	/** How fast the hand turns between blocks, times the player's own hand (0.5 to 4; past 2 the hand's quickest turn played faster). */
	public double turnSpeed = 1.0;
	/** Turn to the next block as the one being mined breaks on the server, not once it is seen broken. */
	public boolean pingGlide = true;
	/** Small quick flicks of the view while a block breaks, as the player's own recording has them. Off: the view holds still. */
	public boolean flicks = false;
	/** Blocks that break quickest are mined first. Off: the nearest turn, whatever the kind. */
	public boolean quickFirst = true;
	/** The block next to the one just mined is preferred, so it works along the vein. */
	public boolean followVein = true;
	/** Stops when the player is moved away from where it started (a teleport, a knockback). */
	public boolean stopIfMoved = true;
	/** Outlines the block being mined, filling as it breaks. */
	public boolean showTarget = true;

	public boolean mines(BlockKind kind) {
		Boolean on = blocks == null ? null : blocks.get(kind.key());
		return on == null ? kind.onByDefault() : on;
	}

	public void mines(BlockKind kind, boolean on) {
		if (blocks == null) {
			blocks = new HashMap<>();
		}
		blocks.put(kind.key(), on);
	}
}
