package com.pathwalker.hand.model;

/**
 * A stretch of following a moving target: where the target was and where the view was on every drawn frame. Times are
 * milliseconds from the start and angles are degrees from where the view was at the start. This is what a walk looks
 * like to the hand: a heading that drifts, and now and then jumps to a new one.
 */
public final class Track {
	public double[] t = new double[0];
	public double[] yaw = new double[0];
	public double[] pitch = new double[0];
	public double[] targetYaw = new double[0];
	public double[] targetPitch = new double[0];
	/** When the target jumped, rather than drifted, to somewhere new. */
	public double[] jumps = new double[0];
}
