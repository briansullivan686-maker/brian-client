package com.pathwalker.mining;

/**
 * One walking miner's settings, kept in PathWalkerConfig (config/pathwalker.json) and shown in its module's menu page
 * (WalkMinerModule). Every miner on the walk-and-break engine has the same ones.
 */
public final class WalkSettings {
	/** The smallest and largest loop it walks, as a radius in blocks. Each loop is some size between. */
	public double loopMin = 12.0;
	public double loopMax = 30.0;
	/** Long loops across the field to blocks not dug lately, rather than circles where it is. */
	public boolean roam = true;
	/** How unsteady the view is, in degrees: yaw and pitch wander about this much either side (0 for a steady view). */
	public double viewWobble = 2.0;
	/** How far down it looks, in degrees (it wanders a little about this). */
	public double pitch = 41.0;
	/** Now and then a loop goes round the other way. */
	public boolean reverse = true;
	/** Dug blocks (the placeholder until they come back) outlined in red, while the module is on. */
	public boolean showMined = true;
	/** The outline of the field it mapped out, drawn in the world while it digs. */
	public boolean showArea = true;
	/** How far ahead of the player it keeps its route laid out, in blocks. */
	public double ahead = 50.0;
	/** Where it digs: 0 the level it starts on, 1 the level a block below (it walks down to it first), 2 both (a step up now and then). */
	public int area = 0;
}
