package com.pathwalker.hand.model;

/**
 * How unevenly turns are shared out among the frames they were seen in. While the view is moving fast (over half the
 * turn's top speed, and before the click), each frame's speed is set against the average of itself and the two frames
 * either side: a frame of a perfectly smooth turn is level with its neighbours, a frame of a hand's turn through a
 * mouse is not. Turns add up into one figure, since one turn has too few fast frames to say much.
 *
 * It works from the frames as recorded, with their own times, so a recording and a made turn put through the same
 * frames are measured alike.
 */
public final class Unevenness {
	/** A turn slower than this at its fastest has no fast part worth the name, in degrees a second. */
	private static final double SLOWEST = 150.0;

	private double sum;
	private double square;
	private double cross;
	private int frames;
	private int pairs;

	public void add(Move move) {
		if (move == null || move.t == null || move.t.length < 8) {
			return;
		}
		int n = move.t.length;
		double[] speed = new double[n];
		for (int f = 1; f < n; f++) {
			double ms = Math.max(0.5, move.t[f] - move.t[f - 1]);
			speed[f] = Math.hypot(move.yaw[f] - move.yaw[f - 1], move.pitch[f] - move.pitch[f - 1]) / ms;
		}
		double[] around = new double[n];
		double top = 0.0;
		for (int f = 3; f + 2 < n; f++) {
			around[f] = (speed[f - 2] + speed[f - 1] + speed[f] + speed[f + 1] + speed[f + 2]) / 5.0;
			top = Math.max(top, around[f]);
		}
		if (top * 1000.0 < SLOWEST) {
			return;
		}
		double before = Double.NaN;
		for (int f = 3; f + 2 < n; f++) {
			if (move.t[f] > move.clickMs || around[f] < 0.5 * top) {
				before = Double.NaN;
				continue;
			}
			double off = speed[f] / around[f] - 1.0;
			sum += off;
			square += off * off;
			frames++;
			if (!Double.isNaN(before)) {
				cross += off * before;
				pairs++;
			}
			before = off;
		}
	}

	/** How many fast frames went into the figures. */
	public int frames() {
		return frames;
	}

	/** How far a frame's speed typically is from its neighbours' average, as a share of it: 0.1 is a tenth. */
	public double spread() {
		if (frames < 2) {
			return 0.0;
		}
		double mean = sum / frames;
		return Math.sqrt(Math.max(0.0, square / frames - mean * mean));
	}

	/** Whether a frame and the one after go the same way: -1 a short one is always followed by a long one, 0 no pattern, 1 they go together. */
	public double together() {
		double spread = spread();
		return pairs < 2 || spread < 1.0E-9 ? 0.0 : cross / pairs / (spread * spread);
	}
}
