package com.pathwalker.hand.model;

import java.util.Random;

/**
 * A turn as it reaches the game from a mouse: in lumps, and in whole mouse counts.
 *
 * A hand's movement doesn't arrive smoothly. The mouse reports it every so often, the game takes whatever has arrived
 * once a frame, and the two don't keep step, so one frame gets a little more than its share of a turn and the next a
 * little less. The recordings show it plainly: while the view is moving fast, a frame's movement is typically a tenth
 * off the average of the frames around it, and a short one is followed by a long one. A view read straight off a
 * smooth path at every frame has none of that. It is smoother than any hand is through a mouse, and that is something
 * that can be seen in it.
 *
 * So the smooth turn is handed over the way a mouse hands a hand's movement over: at moments a little apart (arrivals,
 * no two gaps the same), and between two of them the view stays where the last one put it. Whenever the game looks, it
 * sees the turn as it stood at the last arrival, which is a little behind by an amount that differs from frame to
 * frame, and that is the lumpiness. How far apart the arrivals are is set in training to what makes the frames as
 * uneven as the recorded ones (TurnModel.lumpMs). Every arrival is a whole number of mouse counts from where the turn
 * started, since that is all a mouse can say.
 */
final class Lumpy implements Motion {
	private final Motion smooth;
	private final double[] at;
	private final double[] yaw;
	private final double[] pitch;
	private final double restYaw;
	private final double restPitch;

	/** spacingMs is how far apart the arrivals are on average; countDegrees what one mouse count turns the view (nought for no rounding). */
	Lumpy(Motion smooth, double spacingMs, double countDegrees, Random random) {
		this.smooth = smooth;
		double start = smooth.startMs();
		double click = Math.max(start, smooth.clickMs());
		double spacing = Math.max(0.5, spacingMs);
		double[] times = new double[(int) ((click - start) / (0.5 * spacing)) + 4];
		int n = 0;
		double next = start + random.nextDouble() * spacing;
		// The last arrival is the click itself: the turn ends where it was meant to, not a moment short of it.
		while (next < click - 0.25 * spacing && n < times.length - 1) {
			times[n++] = next;
			next += spacing * (0.5 + random.nextDouble());
		}
		times[n++] = click;
		at = java.util.Arrays.copyOf(times, n);
		yaw = new double[n];
		pitch = new double[n];
		for (int i = 0; i < n; i++) {
			yaw[i] = whole(smooth.yawAt(at[i]), countDegrees);
			pitch[i] = whole(smooth.pitchAt(at[i]), countDegrees);
		}
		restYaw = whole(smooth.yawAt(start), countDegrees);
		restPitch = whole(smooth.pitchAt(start), countDegrees);
	}

	private static double whole(double degrees, double countDegrees) {
		return countDegrees > 0.0 ? Math.round(degrees / countDegrees) * countDegrees : degrees;
	}

	/** The last arrival at or before this moment, or -1 before the first. */
	private int arrived(double ms) {
		if (ms < at[0]) {
			return -1;
		}
		int low = 0;
		int high = at.length - 1;
		while (low < high) {
			int middle = (low + high + 1) >>> 1;
			if (at[middle] <= ms) {
				low = middle;
			} else {
				high = middle - 1;
			}
		}
		return low;
	}

	@Override
	public double yawAt(double ms) {
		int index = arrived(ms);
		return index < 0 ? restYaw : yaw[index];
	}

	@Override
	public double pitchAt(double ms) {
		int index = arrived(ms);
		return index < 0 ? restPitch : pitch[index];
	}

	@Override
	public double startMs() {
		return smooth.startMs();
	}

	@Override
	public double clickMs() {
		return smooth.clickMs();
	}

	@Override
	public double endMs() {
		return smooth.endMs();
	}
}
