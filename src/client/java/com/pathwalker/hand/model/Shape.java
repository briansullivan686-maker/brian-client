package com.pathwalker.hand.model;

import java.util.Arrays;

/**
 * What one recorded turn was, measured: when the hand set off, how long it moved, when it clicked, how fast it got, whether
 * it carried past the mark; and the turn itself from the moment the hand set off, at even steps of time, starting from
 * nought. The measurements are what a profile's figures are made of; the path is what gets played back.
 *
 * Finding where a movement starts and stops is done by distance, not speed. A mouse reports whole counts, so at a high
 * frame rate a still hand and a slowly starting one both read as frames of no change with a count here and there, and a
 * speed threshold picks the wrong frame. Instead: the hand has left once the view is clear of where it rested (by a fifth
 * of a degree, or 3% of the turn if that is more), and the start is walked back from there to the first frame of that
 * same movement, allowing gaps of a few frames between counts. The stop is found the same way from the other end.
 *
 * Along a chain the turn before is often still arriving a tenth of a second before its click, which is inside the time
 * this turn is looked for in. The two are told apart by which way the view is going: toward the new target is this turn,
 * anything else is the one before.
 */
public final class Shape {
	/** The path is kept at this spacing, whatever frame rate it was recorded at. */
	public static final double STEP_MS = 4.0;
	/** A chain turn can set off before the click on the one before it: the hand is looked for from this long before. */
	private static final double EARLY_MS = 150.0;
	/** The path carries on this long after the click, to keep what the hand does as it clicks. */
	private static final double TAIL_MS = 120.0;
	/** Frames this far apart with no change between them are two movements, not one. */
	private static final double QUIET_MS = 30.0;
	private static final double MOVED_DEGREES = 0.01;
	/** A hand that moves sooner than this after a target appears isn't answering it. */
	private static final double FASTEST_REACTION_MS = 100.0;
	/** A turn smaller than this is the hand resting, not a turn. */
	static final double MIN_DEGREES = 0.5;

	public String kind;
	/** Degrees turned, from where the hand set off to where the view was at the click. */
	public double amplitude;
	/** Which way: 0 is right, 90 down, 180 left, -90 up. */
	public double direction;
	/** From the target becoming the one to click to the hand setting off. Chain turns can be before nought. */
	public double latencyMs;
	/** From setting off to being still. */
	public double moveMs;
	/** From being still to the click; nought when the click came while still moving. */
	public double clickDelayMs;
	/** Degrees a second at the fastest. */
	public double peakSpeed;
	/** How far through the movement the fastest moment was, 0 to 1. */
	public double peakAt;
	/** Degrees the view went past where it ended, along the line of the turn. */
	public double overshoot;
	/** Furthest the view strayed from the straight line, as a share of the turn; the sign is the side. */
	public double bend;
	/** Separate bursts of movement: one for a clean turn, more when it was corrected. */
	public int parts;
	public double radius;
	public double clickError;
	public double startPitch;
	/** Where the view was at the click, from where the hand set off. */
	public double endYaw;
	public double endPitch;
	/** When the click came, from the hand setting off. */
	public double clickAtMs;
	public double[] yaw = new double[0];
	public double[] pitch = new double[0];

	/**
	 * Measures a recorded turn. Null when it can't be used: clicked off the target first, too small, cut short, or made
	 * by a hand that was already moving when the target appeared.
	 */
	public static Shape of(Move move) {
		return of(move, null);
	}

	/** The same, and when the turn can not be used, why[0] is set to the reason in a few words. */
	public static Shape of(Move move, String[] why) {
		if (move == null || move.t == null || move.yaw == null || move.pitch == null) {
			return no(why, "nothing recorded");
		}
		double[] t = move.t;
		int n = t.length;
		if (move.missClicks > 0) {
			return no(why, "clicked off the target first");
		}
		if (n < 8 || move.yaw.length != n || move.pitch.length != n) {
			return no(why, "cut short");
		}
		double click = move.clickMs;
		if (!(click > t[0]) || click > t[n - 1] + 1.0E-6) {
			return no(why, "cut short");
		}
		boolean chain = "chain".equals(move.kind);
		// Where the view was when the target became the one to click, and where it was at the click.
		double restYaw = read(t, move.yaw, 0.0);
		double restPitch = read(t, move.pitch, 0.0);
		double clickYaw = read(t, move.yaw, click);
		double clickPitch = read(t, move.pitch, click);
		double whole = Math.hypot(clickYaw - restYaw, clickPitch - restPitch);
		if (whole < MIN_DEGREES) {
			return no(why, "too small to be a turn");
		}
		double slack = Math.max(0.2, 0.03 * whole);
		int zero = 0;
		while (zero < n - 1 && t[zero] < 0.0) {
			zero++;
		}
		// A chain turn may have set off before the click on the one before it; a turn to a target that only just
		// appeared can't have.
		int earliest = zero;
		while (chain && earliest > 0 && t[earliest - 1] >= -EARLY_MS) {
			earliest--;
		}
		int last = n - 1;
		while (last > 0 && t[last] > click) {
			last--;
		}
		if (last - zero < 3) {
			return no(why, "cut short");
		}

		// Setting off: the first frame clear of where the view was, then back to where that movement began.
		int clear = -1;
		for (int i = zero; i <= last; i++) {
			if (Math.hypot(move.yaw[i] - restYaw, move.pitch[i] - restPitch) > slack) {
				clear = i;
				break;
			}
		}
		if (clear < 0) {
			return no(why, "the view never left where it was");
		}
		double wayYaw = (clickYaw - restYaw) / whole;
		double wayPitch = (clickPitch - restPitch) / whole;
		int start = Math.max(earliest, clear - 1);
		for (int j = start; j > earliest; j--) {
			if (stepped(move, j)) {
				// Before the click, a step that isn't toward the new target is the end of the turn before, arriving:
				// a hand often clicks within a tenth of a second of getting there.
				if (j <= zero && (move.yaw[j] - move.yaw[j - 1]) * wayYaw + (move.pitch[j] - move.pitch[j - 1]) * wayPitch <= 0.0) {
					break;
				}
				start = j - 1;
			} else if (t[start] - t[j - 1] > QUIET_MS) {
				break;
			}
		}

		// Coming to rest: the last frame clear of where the view was at the click, then on to where that movement ended.
		int away = -1;
		for (int i = last; i >= start; i--) {
			if (Math.hypot(move.yaw[i] - clickYaw, move.pitch[i] - clickPitch) > slack) {
				away = i;
				break;
			}
		}
		int settle = away < 0 ? start : Math.min(last, away + 1);
		for (int j = settle; j < last; j++) {
			if (stepped(move, j + 1)) {
				settle = j + 1;
			} else if (t[j + 1] - t[settle] > QUIET_MS) {
				break;
			}
		}
		double startMs = t[start];
		double settleMs = Math.min(click, t[settle]);
		// Nobody answers something they have just seen in under a tenth of a second. A hand found moving that soon after a
		// target appeared was moving for some other reason (settling, re-centring, fidgeting while it waited), and what
		// it then did isn't a turn from rest to that target: neither its start nor its path can be read as one.
		if (!chain && startMs < FASTEST_REACTION_MS) {
			return no(why, "hand already moving when the target appeared");
		}

		Shape shape = new Shape();
		shape.kind = move.kind;
		shape.radius = move.radius;
		shape.clickError = move.clickError;
		shape.startPitch = move.startPitch + move.pitch[start];
		shape.latencyMs = startMs;
		shape.moveMs = settleMs - startMs;
		shape.clickDelayMs = click - settleMs;
		shape.clickAtMs = click - startMs;
		if (shape.moveMs < 16.0 || shape.moveMs > 5000.0) {
			return no(why, shape.moveMs < 16.0 ? "over in no time" : "took over five seconds");
		}

		// The path from setting off, at even steps, to a little past the click.
		double until = Math.min(t[n - 1], click + TAIL_MS);
		int count = Math.max(2, (int) Math.ceil((until - startMs) / STEP_MS) + 1);
		shape.yaw = new double[count];
		shape.pitch = new double[count];
		for (int k = 0; k < count; k++) {
			double at = startMs + k * STEP_MS;
			shape.yaw[k] = read(t, move.yaw, at) - move.yaw[start];
			shape.pitch[k] = read(t, move.pitch, at) - move.pitch[start];
		}
		// A thousandth of a degree is finer than any mouse; it keeps the profile file small.
		shape.yaw = Session.rounded(shape.yaw, 0.001);
		shape.pitch = Session.rounded(shape.pitch, 0.001);
		// Read back from the path itself, so playing the path to the click lands exactly here.
		Sampled path = new Sampled(0.0, STEP_MS, shape.yaw, shape.pitch, shape.clickAtMs);
		shape.endYaw = path.yawAt(shape.clickAtMs);
		shape.endPitch = path.pitchAt(shape.clickAtMs);
		shape.amplitude = Math.hypot(shape.endYaw, shape.endPitch);
		if (shape.amplitude < MIN_DEGREES) {
			return no(why, "too small to be a turn");
		}
		shape.direction = Math.toDegrees(Math.atan2(shape.endPitch, shape.endYaw));

		double alongYaw = shape.endYaw / shape.amplitude;
		double alongPitch = shape.endPitch / shape.amplitude;
		int moving = Math.min(count - 1, (int) Math.round(shape.moveMs / STEP_MS));
		int clicking = Math.min(count - 1, (int) Math.round(shape.clickAtMs / STEP_MS));
		double[] speed = new double[moving + 1];
		int fastest = 0;
		for (int k = 0; k <= moving; k++) {
			int lo = Math.max(0, k - 2);
			int hi = Math.min(count - 1, k + 2);
			speed[k] = Math.hypot(shape.yaw[hi] - shape.yaw[lo], shape.pitch[hi] - shape.pitch[lo]) / ((hi - lo) * STEP_MS) * 1000.0;
			if (speed[k] > speed[fastest]) {
				fastest = k;
			}
		}
		shape.peakSpeed = speed[fastest];
		shape.peakAt = Math.clamp(fastest * STEP_MS / Math.max(STEP_MS, shape.moveMs), 0.0, 1.0);
		double furthest = 0.0;
		double side = 0.0;
		for (int k = 0; k <= clicking; k++) {
			furthest = Math.max(furthest, shape.yaw[k] * alongYaw + shape.pitch[k] * alongPitch);
			double off = -shape.yaw[k] * alongPitch + shape.pitch[k] * alongYaw;
			if (Math.abs(off) > Math.abs(side)) {
				side = off;
			}
		}
		shape.overshoot = Math.max(0.0, furthest - shape.amplitude);
		shape.bend = side / shape.amplitude;
		// A burst begins when the speed passes a quarter of the fastest and ends when it drops under an eighth.
		boolean inBurst = false;
		for (double value : speed) {
			if (!inBurst && value > 0.25 * shape.peakSpeed) {
				inBurst = true;
				shape.parts++;
			} else if (inBurst && value < 0.12 * shape.peakSpeed) {
				inBurst = false;
			}
		}
		shape.parts = Math.max(1, shape.parts);
		return shape;
	}

	private static Shape no(String[] why, String reason) {
		if (why != null && why.length > 0) {
			why[0] = reason;
		}
		return null;
	}

	/** Whether the view changed between this frame and the one before. */
	private static boolean stepped(Move move, int index) {
		return Math.hypot(move.yaw[index] - move.yaw[index - 1], move.pitch[index] - move.pitch[index - 1]) > MOVED_DEGREES;
	}

	/** The value at a time, going straight from each recorded frame to the next. */
	static double read(double[] t, double[] values, double time) {
		int n = t.length;
		if (time <= t[0]) {
			return values[0];
		}
		if (time >= t[n - 1]) {
			return values[n - 1];
		}
		int hi = Arrays.binarySearch(t, time);
		if (hi >= 0) {
			return values[hi];
		}
		hi = -hi - 1;
		int lo = hi - 1;
		double span = t[hi] - t[lo];
		return span <= 0.0 ? values[hi] : values[lo] + (values[hi] - values[lo]) * (time - t[lo]) / span;
	}
}
