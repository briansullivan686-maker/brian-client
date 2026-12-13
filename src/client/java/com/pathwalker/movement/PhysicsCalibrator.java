package com.pathwalker.movement;

/**
 * Corrects the simulator's ground and air acceleration from what the player actually did. It only moves after several
 * ticks agree in the same direction, and only by a fraction of the error, so it can't chase noise or start oscillating.
 */
public final class PhysicsCalibrator {
	private static final double DEADBAND = 0.02;
	private static final int REQUIRED_STREAK = 4;
	private static final double GAIN = 0.25;
	private static final double MIN_ACCEL_SQUARED = 1.0E-6;
	private static final double MIN_SCALE = 0.2;
	private static final double MAX_SCALE = 5.0;

	private double groundScale = 1.0;
	private double airScale = 1.0;
	private int groundStreak;
	private int airStreak;
	private int updates;
	private int reversals;
	private int lastDirection;

	public void reset() {
		groundScale = 1.0;
		airScale = 1.0;
		groundStreak = 0;
		airStreak = 0;
		lastDirection = 0;
	}

	public void resetStats() {
		updates = 0;
		reversals = 0;
	}

	public double groundScale() {
		return groundScale;
	}

	public double airScale() {
		return airScale;
	}

	public int updates() {
		return updates;
	}

	/** Times a correction flipped direction. Staying low is the evidence that calibration isn't oscillating. */
	public int reversals() {
		return reversals;
	}

	/**
	 * Feeds in one clean tick. The residual is how far the player landed from the prediction, and the accel is what the
	 * simulator applied, so the ratio says how much bigger the true acceleration was than the modelled one.
	 */
	public void observe(boolean grounded, double accelX, double accelZ, double residualX, double residualZ) {
		double accelSquared = accelX * accelX + accelZ * accelZ;
		if (accelSquared < MIN_ACCEL_SQUARED) {
			return;
		}
		double error = (residualX * accelX + residualZ * accelZ) / accelSquared;
		if (grounded) {
			groundStreak = nextStreak(groundStreak, error);
			if (Math.abs(groundStreak) >= REQUIRED_STREAK) {
				groundScale = clamp(groundScale * (1.0 + GAIN * error));
				record(error);
			}
		} else {
			airStreak = nextStreak(airStreak, error);
			if (Math.abs(airStreak) >= REQUIRED_STREAK) {
				airScale = clamp(airScale * (1.0 + GAIN * error));
				record(error);
			}
		}
	}

	private static int nextStreak(int streak, double error) {
		if (Math.abs(error) <= DEADBAND) {
			return 0;
		}
		int direction = error > 0.0 ? 1 : -1;
		return Integer.signum(streak) == direction ? streak + direction : direction;
	}

	private void record(double error) {
		updates++;
		int direction = error > 0.0 ? 1 : -1;
		if (lastDirection != 0 && direction != lastDirection) {
			reversals++;
		}
		lastDirection = direction;
	}

	private static double clamp(double scale) {
		return Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
	}
}
