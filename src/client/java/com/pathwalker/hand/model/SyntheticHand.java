package com.pathwalker.hand.model;

import java.util.Random;

/**
 * A made-up hand, for two jobs. It is the pretend person in the self-tests, whose timings are known exactly, so the
 * analysis can be checked against them. And it is what playback falls back on for a turn the recordings have nothing
 * like, shaped by the profile's own figures.
 *
 * The movement is the textbook one: a single smooth reach, fastest a little before the middle, sometimes carrying past
 * and coming back in a second, smaller reach, and bowed slightly to one side.
 */
public final class SyntheticHand {
	/** The pretend person's turn time: BASE_MS + PER_DOUBLING_MS x log2(1 + degrees / 8). The self-check expects to find these again. */
	public static final double BASE_MS = 80.0;
	public static final double PER_DOUBLING_MS = 85.0;
	public static final double REACTION_MS = 215.0;
	public static final double CHAIN_MS = 60.0;
	public static final double CARRIES_PAST = 0.25;

	/** Exactly what a made-up turn was built from, for checking what the analysis finds. */
	public record Truth(double startMs, double moveMs, double clickMs, boolean carriedPast) {
	}

	/** A turn with its truth attached. */
	public record Made(Motion motion, Truth truth) {
	}

	private SyntheticHand() {
	}

	/** The pretend person turning this far: their own start, time, click and habits, varied turn to turn. */
	public static Made person(double yaw, double pitch, String kind, Random random) {
		double degrees = Math.hypot(yaw, pitch);
		double start = "chain".equals(kind) ? Math.max(0.0, CHAIN_MS + random.nextGaussian() * 25.0) : Math.max(120.0, REACTION_MS + random.nextGaussian() * 35.0);
		double reach = (BASE_MS + PER_DOUBLING_MS * Math.log(1.0 + degrees / HandProfile.FIT_DEGREES) / Math.log(2.0)) * Math.exp(random.nextGaussian() * 0.08);
		double past = degrees > 10.0 && random.nextDouble() < CARRIES_PAST ? 0.04 + random.nextDouble() * 0.05 : 0.0;
		double bend = (random.nextDouble() - 0.5) * 0.08;
		double clickAfter = 60.0 + random.nextDouble() * 100.0;
		return make(yaw, pitch, start, reach, past, bend, clickAfter, random);
	}

	/** A plain turn of a given length that starts after a given wait: what playback uses when it has no recording to play. */
	public static Motion plain(double yaw, double pitch, double startMs, double moveMs, double clickAfterMs, Random random) {
		return make(yaw, pitch, startMs, moveMs, 0.0, (random.nextDouble() - 0.5) * 0.05, clickAfterMs, random).motion();
	}

	private static Made make(double yaw, double pitch, double startMs, double reachMs, double past, double bend, double clickAfterMs, Random random) {
		double step = Shape.STEP_MS;
		double pauseMs = past > 0.0 ? 30.0 + random.nextDouble() * 40.0 : 0.0;
		double backMs = past > 0.0 ? 90.0 + random.nextDouble() * 50.0 : 0.0;
		double moveMs = reachMs + pauseMs + backMs;
		double clickMs = startMs + moveMs + clickAfterMs;
		int count = (int) Math.ceil((moveMs + clickAfterMs + 150.0) / step) + 1;
		double[] yaws = new double[count];
		double[] pitches = new double[count];
		double degrees = Math.hypot(yaw, pitch);
		// Unit vectors along the turn and across it.
		double alongYaw = degrees < 1.0E-9 ? 1.0 : yaw / degrees;
		double alongPitch = degrees < 1.0E-9 ? 0.0 : pitch / degrees;
		for (int k = 0; k < count; k++) {
			double at = k * step;
			double along;
			double across = 0.0;
			if (at < reachMs) {
				double u = at / reachMs;
				// Fastest a little before the middle, as a hand is.
				along = (1.0 + past) * smooth(Math.pow(u, 0.9));
				across = bend * Math.sin(Math.PI * u);
			} else if (at < reachMs + pauseMs || past == 0.0) {
				along = 1.0 + past;
			} else {
				double u = Math.min(1.0, (at - reachMs - pauseMs) / backMs);
				along = 1.0 + past * (1.0 - smooth(u));
			}
			yaws[k] = degrees * (along * alongYaw - across * alongPitch);
			pitches[k] = degrees * (along * alongPitch + across * alongYaw);
		}
		Motion motion = new Sampled(startMs, step, yaws, pitches, clickMs);
		return new Made(motion, new Truth(startMs, moveMs, clickMs, past > 0.0));
	}

	/** Nought to one with no speed or acceleration at either end: the smoothest way between two points at rest. */
	private static double smooth(double u) {
		return u * u * u * (10.0 + u * (-15.0 + 6.0 * u));
	}
}
