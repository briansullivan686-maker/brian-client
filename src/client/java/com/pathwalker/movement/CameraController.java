package com.pathwalker.movement;

import net.minecraft.util.Mth;

/**
 * Critically damped rotation with limited angular acceleration: the camera eases into a turn and settles without overshoot
 * or wobble. It gets more responsive with speed, because at speed there's less time to turn. The optimizer simulates this
 * same controller, so plans account for exactly how fast the camera can really come round.
 *
 * It has two sets of figures, and which it uses depends on how far the view has to turn.
 *
 * Close to where it should point (within 20 degrees) it is deliberately gentle. The heading the camera chases moves in
 * small jumps: the look-ahead point shifts, and the planner switches between steering variants from tick to tick. Tuned
 * to close an error in two or three ticks (omega 0.55 to 0.85, up to 40 degrees a tick at a sprint), the camera passed
 * every one of those jumps straight into the view: it flicked from side to side about once a second. At the gentle
 * figures the same routes take the same time with fewer collisions and the view changes speed half as abruptly. Gentler
 * still was tried and costs too much at Speed VIII: Hub plaza to north village went from 20 s to 27 s.
 *
 * Far from it (50 degrees or more: a sharp corner, a route that doubles back) it turns promptly, at the old figures. Gentle
 * all the way, a right-angle corner took the view 11 ticks, and the walker can only go exactly where the view points:
 * for those 11 ticks it took the corner on the sideways keys, a key direction at a time, and arrived wherever that left
 * it. In the Hub's stairwell that was the rim of a one-block hole it was meant to drop down, which it then jumped clean
 * over. With the prompt figures the same corner takes 6 ticks, and a turn that size is a turn, not a flick. In between
 * the two sets blend, so nothing switches.
 */
public final class CameraController {
	/**
	 * Development aid: PATHWALKER_CAMERA overrides the yaw figures below in this order (leave one empty to keep it), for
	 * trying a tuning without rebuilding: omega, omegaPerSpeed, bonusLimit, accel, accelPerSpeed, slowMaxRate,
	 * maxRatePerSpeed; then the prompt set: omega, omegaPerSpeed, bonusLimit, accel, accelPerSpeed, extraMaxRate; then the
	 * two errors in degrees between which the sets blend.
	 */
	private static final double[] TUNING = tuning(System.getenv("PATHWALKER_CAMERA"),
		0.3, 0.2, 0.1, 6.0, 8.0, 14.0, 30.0,
		0.55, 0.6, 0.3, 14.0, 25.0, 6.0,
		20.0, 50.0);
	/**
	 * How fast the walking view may turn back the other way, as a share of the gentle acceleration (YAW_ACCEL and
	 * YAW_ACCEL_PER_SPEED): a turn one way is slowed to a stop and then begun the other way, never flipped from one tick to
	 * the next, as no hand on a mouse can. 2026-12-12: the user found the walking view "conflicted and buggy" in the forest,
	 * and ViewWatch showed why: on short legs weaving between trunks the prompt spring (its acceleration about 25 degrees a
	 * tick a tick at a run) turned the view 8-15 degrees a tick one way and as much back the very next tick. Planner and
	 * camera share this function, so every plan is made with it and walked as made. PATHWALKER_REVERSE_SHARE (0 for off).
	 */
	private static final double REVERSE_SHARE = reverseShare();

	private static double reverseShare() {
		try {
			String value = System.getenv("PATHWALKER_REVERSE_SHARE");
			return value == null || value.isBlank() ? 0.5 : Math.max(0.0, Double.parseDouble(value.trim()));
		} catch (NumberFormatException e) {
			return 0.5;
		}
	}

	private static final double YAW_OMEGA = TUNING[0];
	private static final double YAW_OMEGA_PER_SPEED = TUNING[1];
	/** Rotation is stepped once a tick, and a total rate near 1 per tick starts to oscillate, so this stays well short of that. */
	private static final double YAW_OMEGA_SPEED_BONUS_LIMIT = TUNING[2];
	private static final double YAW_ACCEL = TUNING[3];
	private static final double YAW_ACCEL_PER_SPEED = TUNING[4];
	private static final double SLOW_MAX_RATE = TUNING[5];
	private static final double MAX_RATE_PER_SPEED = TUNING[6];
	private static final double PROMPT_OMEGA = TUNING[7];
	private static final double PROMPT_OMEGA_PER_SPEED = TUNING[8];
	private static final double PROMPT_OMEGA_SPEED_BONUS_LIMIT = TUNING[9];
	private static final double PROMPT_ACCEL = TUNING[10];
	private static final double PROMPT_ACCEL_PER_SPEED = TUNING[11];
	/** How much faster than the gentle top rate a big turn may go, in degrees a tick. */
	private static final double PROMPT_EXTRA_MAX_RATE = TUNING[12];
	private static final double GENTLE_WITHIN_DEGREES = TUNING[13];
	private static final double PROMPT_BEYOND_DEGREES = TUNING[14];

	private static double[] tuning(String override, double... defaults) {
		double[] values = defaults.clone();
		if (override != null) {
			String[] parts = override.split(",", -1);
			for (int i = 0; i < parts.length && i < values.length; i++) {
				try {
					if (!parts[i].isBlank()) {
						values[i] = Double.parseDouble(parts[i].trim());
					}
				} catch (NumberFormatException ignored) {
					// Keep the default for a figure that doesn't parse.
				}
			}
		}
		return values;
	}
	private static final double PITCH_OMEGA = 0.25;
	private static final double PITCH_ACCEL = 2.5;
	private static final float PITCH_LIMIT = 35.0F;

	private CameraController() {
	}

	/** The turn speed setting's range (PathWalkerConfig.walkTurnSpeed): 1 is the camera as tuned above. */
	public static final double LEAST_TIMES = 0.5;
	public static final double MOST_TIMES = 2.0;

	/** H4, PathWalkerConfig.rotationStyle: the shape of a turn. */
	public static final int HUMAN = 0, BEZIER = 1, LINEAR = 2;
	/**
	 * The style in use, set each tick from the config (MovementController.apply, TrajectoryPlanner.next). It is read here and
	 * not passed in, so the planners, which simulate this camera, turn the way the walker will without each being told.
	 */
	public static volatile int style = HUMAN;
	/** A linear turn's steady rate, as a share of the eased camera's top rate. */
	private static final double LINEAR_SHARE = 0.6;

	/** PATHWALKER_ROTATION_STYLE (0, 1 or 2) sets the style for a test run, whatever the config says. */
	private static final int STYLE_SET = styleSet();

	private static int styleSet() {
		String value = System.getenv("PATHWALKER_ROTATION_STYLE");
		return "1".equals(value) ? BEZIER : "2".equals(value) ? LINEAR : "0".equals(value) ? HUMAN : -1;
	}

	public static int styleOf(int setting) {
		if (STYLE_SET >= 0) {
			return STYLE_SET;
		}
		return setting == BEZIER || setting == LINEAR ? setting : HUMAN;
	}

	/** Returns the turn rate for this tick, in degrees per tick, at the camera's own speed. */
	public static float nextYawRate(float yaw, float rate, float target, double speed, float maxRate) {
		return nextYawRate(yaw, rate, target, speed, maxRate, 1.0);
	}

	/**
	 * Returns the turn rate for this tick, in degrees per tick, with every turn made times as fast (PathWalkerConfig
	 * walkTurnSpeed, 0.5 to 2). The spring is sped up as a whole, as if time ran that much faster for it: its rate
	 * constant by times, its acceleration limit by times squared and its top rate by times, so a turn keeps its shape
	 * and only its length changes. At 1 every figure is multiplied by exactly 1, which leaves the camera as it was. The
	 * hard cap (maxRate, PathWalkerConfig.maxTurnDegreesPerTick) is not scaled.
	 */
	public static float nextYawRate(float yaw, float rate, float target, double speed, float maxRate, double times) {
		double k = Mth.clamp(times, LEAST_TIMES, MOST_TIMES);
		double error = Mth.wrapDegrees(target - yaw);
		int shape = style;
		if (shape == LINEAR) {
			// One steady rate, straight to the heading, and stopped dead on it.
			float steady = Math.min(maxRate, (float) ((SLOW_MAX_RATE + speed * MAX_RATE_PER_SPEED) * LINEAR_SHARE * k));
			return Mth.clamp((float) error, -steady, steady);
		}
		if (shape == BEZIER) {
			// Eased in and out, as a Bezier timing curve is: the rate builds at a limited acceleration, and is brought down along
			// the curve that stops it exactly on the heading (rate squared = 2 x acceleration x what is left).
			double a = (YAW_ACCEL + speed * YAW_ACCEL_PER_SPEED) * (k * k);
			double top = Math.min(maxRate, (SLOW_MAX_RATE + speed * MAX_RATE_PER_SPEED) * k);
			double left = Math.abs(error);
			double wanted = Math.signum(error) * Math.min(top, Math.min(left, Math.sqrt(2.0 * a * left)));
			boolean slowing = Math.abs(wanted) < Math.abs(rate) || wanted * rate < 0.0;
			double next = rate + Mth.clamp(wanted - rate, slowing ? -2.0 * a : -a, slowing ? 2.0 * a : a);
			if (next * error > 0.0 && Math.abs(next) > left) {
				next = error;
			}
			return (float) Mth.clamp(next, -top, top);
		}
		// 0 for a small correction, 1 for a big turn, easing from one to the other.
		double big = Mth.clamp((Math.abs(error) - GENTLE_WITHIN_DEGREES) / Math.max(1.0E-6, PROMPT_BEYOND_DEGREES - GENTLE_WITHIN_DEGREES), 0.0, 1.0);
		big = big * big * (3.0 - 2.0 * big);
		double omega = Mth.lerp(big, YAW_OMEGA + Math.min(YAW_OMEGA_SPEED_BONUS_LIMIT, speed * YAW_OMEGA_PER_SPEED),
			PROMPT_OMEGA + Math.min(PROMPT_OMEGA_SPEED_BONUS_LIMIT, speed * PROMPT_OMEGA_PER_SPEED)) * k;
		double limit = Mth.lerp(big, YAW_ACCEL + speed * YAW_ACCEL_PER_SPEED, PROMPT_ACCEL + speed * PROMPT_ACCEL_PER_SPEED) * (k * k);
		// Stepped once a tick, the textbook damped spring (accel = w^2 e - 2 w rate) overshoots its own rate once w passes about
		// 0.5, and the turn rate then flips between high and low every tick: a visible shake. This is the exact per-tick form
		// instead, with both of its decay factors equal to p, which is positive, so the rate settles without ever alternating.
		double p = Math.exp(-omega);
		double wanted = (1.0 - p) * (1.0 - p) * error + p * p * rate;
		double accel = Mth.clamp(wanted - rate, -limit, limit);
		if (REVERSE_SHARE > 0.0 && rate * (rate + accel) < 0.0) {
			// Turning back the other way: the rate is brought down and through zero at the gentle pace, not flipped.
			double back = REVERSE_SHARE * (YAW_ACCEL + speed * YAW_ACCEL_PER_SPEED) * (k * k);
			accel = Mth.clamp(accel, -back, back);
		}
		// Barely moving, there's no hurry to come round, and a fast turn on the spot is what looks like the bot spinning.
		float allowed = Math.min(maxRate, (float) ((SLOW_MAX_RATE + speed * MAX_RATE_PER_SPEED + big * PROMPT_EXTRA_MAX_RATE) * k));
		return Mth.clamp((float) (rate + accel), -allowed, allowed);
	}

	/** Pitch doesn't affect walking, so it can settle gently and never needs to hurry. */
	public static float nextPitchRate(float pitch, float rate, float target) {
		return nextPitchRate(pitch, rate, target, 1.0);
	}

	/** Pitch at the walking turn speed too (times, as for yaw), so the view comes round as one movement. */
	public static float nextPitchRate(float pitch, float rate, float target, double times) {
		return nextPitchRate(pitch, rate, target, times, PITCH_LIMIT);
	}

	/** The same with another limit on how far up or down the view may be asked to go (a pitch held by a caller: MovementController.holdPitch). */
	public static float nextPitchRate(float pitch, float rate, float target, double times, double limit) {
		double k = Mth.clamp(times, LEAST_TIMES, MOST_TIMES);
		double omega = PITCH_OMEGA * k;
		double error = Mth.clamp(target, -limit, limit) - pitch;
		double accel = Mth.clamp(omega * omega * error - 2.0 * omega * rate, -PITCH_ACCEL * (k * k), PITCH_ACCEL * (k * k));
		return (float) (rate + accel);
	}
}
