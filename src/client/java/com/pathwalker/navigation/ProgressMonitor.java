package com.pathwalker.navigation;

/**
 * exp/quality: says when the way being followed has stopped working, sooner than the stuck timer and on evidence the stuck
 * timer doesn't look at.
 *
 * The stuck timer (RecoveryController) counts ticks without progress along the route: 16 to a jump, 40 to a replan, whatever
 * the player is doing meanwhile. On ng4-long's Galatea long-13 the player spent ten seconds in a vine shaft running into its
 * walls (60 ticks against them in a 17 s leg), the pushes lifting it up the vine at 0.118 a tick and the recovery jumps
 * lifting it further, and the trip gave up; nothing acted on the collisions. Here a second without real progress (half a
 * block along the route) is enough when the player is meanwhile running into things or climbing the wrong way: that is a
 * way that isn't working, not one that is slow. The caller abandons it and steers the next way clear of it.
 *
 * Progress is the stuck timer's own measure (distance along the route plus the drop come down). Falling counts for nothing
 * either way.
 */
final class ProgressMonitor {
	/** The window collisions and wrong-way climbing are counted over, in ticks. */
	static final int WINDOW = 30;
	/** Progress that counts: this much past the best so far, in blocks. */
	static final double REAL_PROGRESS = 0.5;
	/** Ticks without real progress before collisions or wrong-way climbing can say the way isn't working. */
	static final int NO_PROGRESS_TICKS = 20;
	/** In the window: ticks against something, or ticks climbing up where the way goes down, that say so. */
	static final int COLLISION_TICKS = 8;
	static final int WRONG_CLIMB_TICKS = 5;
	/** A new route is followed this long before it can be judged. */
	static final int SETTLE_TICKS = 10;

	private final boolean[] collided = new boolean[WINDOW];
	private final boolean[] wrongClimb = new boolean[WINDOW];
	private int at;
	private int collisions;
	private int wrongClimbs;
	private double best = Double.NEGATIVE_INFINITY;
	private int sinceProgress;
	private int followed;
	private String reason;

	/** A new route (or a fresh start on one): nothing counted against it yet. */
	void reset() {
		java.util.Arrays.fill(collided, false);
		java.util.Arrays.fill(wrongClimb, false);
		collisions = 0;
		wrongClimbs = 0;
		best = Double.NEGATIVE_INFINITY;
		sinceProgress = 0;
		followed = 0;
		reason = null;
	}

	/**
	 * One tick of following. True when the way isn't working (reason() says why); the monitor resets itself then, so the
	 * caller's new way starts clean.
	 */
	boolean tick(double progress, boolean falling, boolean collision, boolean climbingWrongWay) {
		followed++;
		if (collided[at]) {
			collisions--;
		}
		if (wrongClimb[at]) {
			wrongClimbs--;
		}
		collided[at] = collision;
		wrongClimb[at] = climbingWrongWay;
		if (collision) {
			collisions++;
		}
		if (climbingWrongWay) {
			wrongClimbs++;
		}
		at = (at + 1) % WINDOW;
		if (!falling) {
			if (progress > best + REAL_PROGRESS || best == Double.NEGATIVE_INFINITY) {
				best = Math.max(best, progress);
				sinceProgress = 0;
			} else {
				sinceProgress++;
			}
		}
		if (followed < SETTLE_TICKS || sinceProgress < NO_PROGRESS_TICKS) {
			return false;
		}
		if (wrongClimbs >= WRONG_CLIMB_TICKS) {
			reason = String.format(java.util.Locale.ROOT, "climbing the wrong way %d of %d ticks, no progress for %d", wrongClimbs, WINDOW, sinceProgress);
		} else if (collisions >= COLLISION_TICKS) {
			reason = String.format(java.util.Locale.ROOT, "against something %d of %d ticks, no progress for %d", collisions, WINDOW, sinceProgress);
		} else {
			return false;
		}
		String why = reason;
		reset();
		reason = why;
		return true;
	}

	String reason() {
		return reason;
	}
}
