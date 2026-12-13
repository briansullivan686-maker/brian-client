package com.pathwalker.hand.model;

/**
 * One recorded turn to a target, exactly as the hand made it: the view on every drawn frame from a little before the
 * target became the one to click until a little after the click that hit it. Times are milliseconds from that moment and
 * angles are degrees from where the view was at that moment, so every turn starts at nought.
 */
public final class Move {
	/** "reaction": the target appeared out of nowhere. "chain": it had been in sight while the one before was clicked. */
	public String kind = "reaction";
	/** Where the target's middle was, from the view. */
	public double targetYaw;
	public double targetPitch;
	/** How far from the middle still counted as a hit, in degrees. */
	public double radius;
	/** The view's own pitch at that moment: turns near straight up or down are a different movement. */
	public double startPitch;
	/** Chain: how long the target had already been in sight. */
	public double previewMs;
	/** The click that hit. */
	public double clickMs;
	/** How far from the middle the view was at that click, in degrees. */
	public double clickError;
	/** Clicks made off the target before the one that hit. */
	public int missClicks;
	/** "use" or "attack": which mouse button, by what it is bound to. */
	public String button = "use";
	public double[] t = new double[0];
	public double[] yaw = new double[0];
	public double[] pitch = new double[0];
}
