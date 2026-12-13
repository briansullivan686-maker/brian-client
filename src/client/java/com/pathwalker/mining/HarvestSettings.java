package com.pathwalker.mining;

import java.util.HashMap;
import java.util.Map;

/**
 * The settings of a miner on the harvest engine (HarvestEngine), kept in PathWalkerConfig and set on its module's page.
 * The defaults are the user's own farming (their second recording, 2026-12-12, the Hub's wheat): a step of a block or so,
 * then the view swept across the crops ahead, some 50 degrees either side, looking about 17 degrees down.
 */
public final class HarvestSettings {
	/** How far down it looks, in degrees (each sweep lands a few degrees about this). */
	public double pitch = 17.0;
	/** How far each sweep goes either side of the way it is heading, in degrees. */
	public double sweep = 50.0;
	/** How fast the hand sweeps, times the user's own hand (0.5 to 2). */
	public double turnSpeed = 1.0;
	/** How far each step goes, in blocks. */
	public double step = 1.3;
	/** The field's edge drawn as a low wall while it farms. */
	public boolean showField = true;
	/** The crops each sweep is aimed at outlined in gold, and a ring where the next step lands. */
	public boolean showTargets = true;
	/** Broken blocks (until they grow back) outlined in red, while the module is on. */
	public boolean showMined = false;
	/** Which kinds it breaks, by WalkKind.key; a kind not here is as its onByDefault. */
	public Map<String, Boolean> blocks = new HashMap<>();

	public boolean mines(WalkKind kind) {
		Boolean on = blocks == null ? null : blocks.get(kind.key());
		return on == null ? kind.onByDefault() : on;
	}

	public void mines(WalkKind kind, boolean on) {
		if (blocks == null) {
			blocks = new HashMap<>();
		}
		blocks.put(kind.key(), on);
	}
}
