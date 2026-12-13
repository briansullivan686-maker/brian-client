package com.pathwalker.hand.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Turns the view the way the recordings say this person does. Asked for a turn, it finds the recorded turns most like it
 * (about the same size, about the same way, the same kind), picks one of them, and plays that very movement, turned and
 * stretched just enough to end exactly where it was asked to. Nothing about the movement is invented: the wait before
 * setting off, the speeding up and slowing down, the bow in the path, the carrying past and coming back, the pause before
 * the click are all the person's own, from one real turn.
 *
 * The more recordings there are, the less any one has to be turned or stretched to fit. A turn the recordings have
 * nothing like (more than about three times bigger or smaller than the nearest, or a quite different direction) is made
 * up instead, as a plain smooth turn of the length the profile says a turn that size takes.
 */
public final class HandModel {
	/** A recorded turn isn't used again until this many others have been. */
	private static final int REMEMBERED = 6;
	/** Beyond this cost the nearest recording is too unlike the turn asked for to pass as it. */
	private static final double TOO_UNLIKE = 5.0;

	private record Pick(Shape shape, int flipYaw, int flipPitch, double cost) {
	}

	private final HandProfile profile;
	private final ArrayDeque<Shape> lately = new ArrayDeque<>();
	private int recorded;
	private int madeUp;

	public HandModel(HandProfile profile) {
		this.profile = profile;
	}

	public HandProfile profile() {
		return profile;
	}

	/** How many of the turns planned so far were a recorded turn played back. */
	public int recorded() {
		return recorded;
	}

	/** How many had nothing like them in the recordings and were made up. */
	public int madeUp() {
		return madeUp;
	}

	/**
	 * A turn of this many degrees of yaw and pitch from where the view is now. The motion includes the wait before the
	 * hand sets off and says when the click comes; at that moment the view is exactly the asked-for turn away.
	 * kind is "reaction" for a target that has just appeared, "chain" for one already in sight, or null for either.
	 */
	public Motion plan(double yaw, double pitch, String kind, Random random) {
		double degrees = Math.hypot(yaw, pitch);
		double direction = Math.toDegrees(Math.atan2(pitch, yaw));
		List<Pick> picks = new ArrayList<>();
		if (degrees >= 0.05) {
			for (Shape shape : profile.shapes) {
				if (shape.amplitude < Shape.MIN_DEGREES || shape.yaw.length < 2) {
					continue;
				}
				// Each step of 1 is 30% bigger or smaller.
				double size = Math.abs(Math.log(degrees / shape.amplitude)) / Math.log(1.3);
				if (size > 4.0) {
					continue;
				}
				double base = size + (kind != null && !kind.equals(shape.kind) ? 0.7 : 0.0) + (lately.contains(shape) ? 2.0 : 0.0);
				// A turn to the left isn't a mirrored turn to the right: a wrist doesn't work the same both ways. So a
				// mirrored recording is only used when nothing the right way round is close, and up for down sooner than left for right.
				for (int flipYaw = 1; flipYaw >= -1; flipYaw -= 2) {
					for (int flipPitch = 1; flipPitch >= -1; flipPitch -= 2) {
						double way = Math.toDegrees(Math.atan2(flipPitch * shape.endPitch, flipYaw * shape.endYaw));
						double apart = Math.abs(wrap(direction - way));
						picks.add(new Pick(shape, flipYaw, flipPitch, base + apart / 20.0 + (flipYaw < 0 ? 0.8 : 0.0) + (flipPitch < 0 ? 0.3 : 0.0)));
					}
				}
			}
		}
		picks.sort(Comparator.comparingDouble(Pick::cost));
		if (picks.isEmpty() || picks.get(0).cost() > TOO_UNLIKE) {
			madeUp++;
			double moveMs = profile.hasTurnTime() ? profile.turnMs(degrees) : SyntheticHand.BASE_MS + SyntheticHand.PER_DOUBLING_MS * Math.log(1.0 + degrees / HandProfile.FIT_DEGREES) / Math.log(2.0);
			double clickAfter = profile.turns > 0 ? Math.max(0.0, profile.clickDelay[1]) : 90.0;
			return SyntheticHand.plain(yaw, pitch, typicalStart(kind), moveMs, clickAfter, random);
		}
		// One of the few closest, so the same request doesn't always get the same recording.
		int close = 1;
		while (close < picks.size() && close < 5 && picks.get(close).cost() <= picks.get(0).cost() + 1.0) {
			close++;
		}
		Pick pick = picks.get(random.nextInt(close));
		Shape shape = pick.shape();
		lately.addLast(shape);
		if (lately.size() > REMEMBERED) {
			lately.removeFirst();
		}
		recorded++;

		// Turning and scaling in one: treat each point as a complex number and multiply by (asked for) / (recorded end).
		double endYaw = pick.flipYaw() * shape.endYaw;
		double endPitch = pick.flipPitch() * shape.endPitch;
		double squared = endYaw * endYaw + endPitch * endPitch;
		double real = (yaw * endYaw + pitch * endPitch) / squared;
		double imaginary = (pitch * endYaw - yaw * endPitch) / squared;
		int count = shape.yaw.length;
		double[] yaws = new double[count];
		double[] pitches = new double[count];
		for (int k = 0; k < count; k++) {
			double a = pick.flipYaw() * shape.yaw[k];
			double b = pick.flipPitch() * shape.pitch[k];
			yaws[k] = a * real - b * imaginary;
			pitches[k] = a * imaginary + b * real;
		}
		// A bigger turn takes longer, by as much as this hand's own turns say, and never by a lot: the recording is close in size.
		double stretch = profile.hasTurnTime() ? Math.clamp(profile.turnMs(degrees) / profile.turnMs(shape.amplitude), 0.7, 1.5) : 1.0;
		double start = kind == null || kind.equals(shape.kind) ? Math.max(0.0, shape.latencyMs) : typicalStart(kind);
		return new Sampled(start, Shape.STEP_MS * stretch, yaws, pitches, start + shape.clickAtMs * stretch);
	}

	/** How long this hand typically waits before setting off, for a turn of this kind. */
	public double typicalStart(String kind) {
		if ("chain".equals(kind)) {
			return profile.chainTurns > 0 ? Math.max(0.0, profile.chainStart[1]) : SyntheticHand.CHAIN_MS;
		}
		return profile.reactionTurns > 0 ? Math.max(0.0, profile.reactionStart[1]) : SyntheticHand.REACTION_MS;
	}

	private static double wrap(double degrees) {
		double wrapped = degrees % 360.0;
		if (wrapped >= 180.0) {
			wrapped -= 360.0;
		}
		if (wrapped < -180.0) {
			wrapped += 360.0;
		}
		return wrapped;
	}
}
