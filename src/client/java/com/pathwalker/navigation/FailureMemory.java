package com.pathwalker.navigation;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.world.phys.Vec3;

/**
 * exp/adaptive: what a trip learns from jumps that failed, and what it does about them.
 *
 * <p>Each failed jump is kept with what it was: where the player took off and how fast, the landing meant, the landing the
 * planner predicted, the path flown, where it hit something, where it came down, the movement it was made with. Then the
 * flight check (FlightCheck, the independent physics) judges it twice: the jump from its best approach, and the take-off
 * the player actually made. From those two the cause:
 * <ul>
 * <li>IMPOSSIBLE: no approach lands. The link is banned for good (this terrain, this movement), and the field is repaired
 * round it.</li>
 * <li>RUN_UP: the jump lands from a faster take-off than the one made: the run-up fell short.</li>
 * <li>EXECUTION: the take-off could have landed (the miss came in the air), or the player took off from somewhere other
 * than the link's take-off.</li>
 * <li>PREDICTION: the take-off was as fast and as placed as the check's working ones, yet the planner's prediction (or the
 * check's own, when the flight hit something the check flies past) was wrong about it.</li>
 * </ul>
 * A jump that failed once for any cause but IMPOSSIBLE may be tried once more, changed (a different take-off, speed or
 * heading: the signature differs); never twice the same way, and never a third time this trip. A failure under other
 * starting conditions is not taken for proof that the jump can't be made: only the physics check's "no approach lands" is.
 */
public final class FailureMemory {
	public enum Cause {
		EXECUTION, RUN_UP, PREDICTION, IMPOSSIBLE
	}

	public enum Decision {
		/** Not proved impossible, first failure: one more try, made differently. */
		RETRY_CHANGED,
		/** Failed twice (or the check can't be trusted here): not again this trip, but not proved impossible. */
		AVOID_FOR_TRIP,
		/** No approach lands: not again while the terrain and the movement are the same. */
		BAN
	}

	/** Where navigation stands for a destination, from the explorer's outcome and what the trip has avoided. */
	public enum Standing {
		/** A way, every jump on it flown by the flight check. */
		VERIFIED_WAY,
		/** A way with jumps not flown yet. */
		UNVERIFIED_WAY,
		/** No way yet: ground not loaded or not explored (the search's limits). Explore further. */
		UNEXPLORED,
		/** No way, but only because of moves the trip avoids after failures that weren't shown impossible: try them changed. */
		UNAVAILABLE,
		/** No way through the loaded ground, with nothing set aside but moves physics rules out. */
		UNREACHABLE
	}

	/** One attempt at a jump, as the walker saw it. */
	public record Attempt(Vec3 from, Vec3 to, Vec3 takeoff, Vec3 velocity, Vec3 predicted, List<Vec3> path, Vec3 hitAt, Vec3 landed, String capability,
		String environment, int tick) {
	}

	/** A failed attempt, judged. */
	public record Failure(Attempt attempt, long link, long signature, Cause cause, Decision decision, String why, FlightCheck.Result best, FlightCheck.Result fromTakeoff,
		int onLink, boolean unchanged) {
		public String summary() {
			Attempt a = attempt;
			return String.format(Locale.ROOT, "%s -> %s: %s, %s (%s); took off at %.2f %.2f %.2f moving %.3f b/t, came down at %.2f %.2f %.2f; best approach: %s; this take-off: %s%s",
				fmt(a.from()), fmt(a.to()), cause, decision, why, a.takeoff().x, a.takeoff().y, a.takeoff().z, Math.hypot(a.velocity().x, a.velocity().z),
				a.landed().x, a.landed().y, a.landed().z, best.summary(), fromTakeoff.summary(), unchanged ? "; THE SAME WAY AS A FAILED TRY" : "");
		}

		private static String fmt(Vec3 v) {
			return String.format(Locale.ROOT, "%.1f %.1f %.1f", v.x, v.y, v.z);
		}
	}

	/** Take-off speed short of the slowest landing take-off by more than this: the run-up's fault. */
	private static final double RUN_UP_SHORT = 0.02;
	/** Further than this from the link's take-off column (beyond its block): taken off from somewhere else. */
	private static final double ELSEWHERE = 0.9;

	private final Long2ObjectOpenHashMap<List<Failure>> byLink = new Long2ObjectOpenHashMap<>();
	private final LongOpenHashSet avoided = new LongOpenHashSet();
	private final LongOpenHashSet impossible = new LongOpenHashSet();
	private final LongOpenHashSet signatures = new LongOpenHashSet();
	private final LongOpenHashSet retry = new LongOpenHashSet();
	private final List<Failure> failures = new ArrayList<>();
	private int repeatsOnLink, unchangedRepeats;

	/** Judges a failed attempt with the flight check, decides, and returns the failure (added to bans() unless it may be retried). */
	public Failure failed(Attempt a, FlightCheck flight) {
		long link = FieldExplorer.linkKey(a.from(), a.to());
		long sig = signature(link, a.takeoff(), a.velocity());
		List<Failure> before = byLink.get(link);
		int onLink = before == null ? 0 : before.size();
		boolean unchanged = signatures.contains(sig);
		FlightCheck.Result best = flight.jump(a.from(), a.to());
		FlightCheck.Result fromTakeoff = flight.fromState(a.takeoff(), a.velocity(), a.to());
		double speed = Math.hypot(a.velocity().x, a.velocity().z);
		double offTakeoff = Math.hypot(a.takeoff().x - a.from().x, a.takeoff().z - a.from().z);
		Cause cause;
		String why;
		if (!best.flyable()) {
			cause = Cause.IMPOSSIBLE;
			why = "no approach lands: " + best.why();
		} else if (fromTakeoff.flyable()) {
			if (a.hitAt() != null) {
				cause = Cause.PREDICTION;
				why = String.format(Locale.ROOT, "this take-off lands in the check, but the flight hit something at %.1f %.1f %.1f: the world isn't as the check reads it",
					a.hitAt().x, a.hitAt().y, a.hitAt().z);
			} else {
				cause = Cause.EXECUTION;
				why = "this take-off could land (" + (fromTakeoff.why().isEmpty() ? "holding forward" : fromTakeoff.why()) + "): the miss came in the air";
			}
		} else if (!Double.isNaN(best.takeoffSpeed()) && speed < best.takeoffSpeed() - RUN_UP_SHORT) {
			cause = Cause.RUN_UP;
			why = String.format(Locale.ROOT, "took off at %.3f b/t; the slowest take-off that lands goes %.3f", speed, best.takeoffSpeed());
		} else if (offTakeoff > ELSEWHERE) {
			cause = Cause.EXECUTION;
			why = String.format(Locale.ROOT, "took off %.1f from the link's take-off", offTakeoff);
		} else {
			cause = Cause.PREDICTION;
			why = "fast enough and from the take-off, yet this take-off can't land: the planner's prediction was wrong";
		}
		Decision decision;
		if (cause == Cause.IMPOSSIBLE) {
			decision = Decision.BAN;
		} else if (onLink > 0 || unchanged || cause == Cause.PREDICTION && fromTakeoff.flyable()) {
			// A second failure, the same try again, or a flight the check can't account for (it says this take-off lands, and
			// the flight hit something): not again this trip.
			decision = Decision.AVOID_FOR_TRIP;
		} else {
			decision = Decision.RETRY_CHANGED;
		}
		switch (decision) {
			case BAN -> {
				avoided.add(link);
				impossible.add(link);
				retry.remove(link);
			}
			case AVOID_FOR_TRIP -> {
				avoided.add(link);
				retry.remove(link);
			}
			case RETRY_CHANGED -> retry.add(link);
		}
		if (onLink > 0) {
			repeatsOnLink++;
		}
		if (unchanged) {
			unchangedRepeats++;
		}
		signatures.add(sig);
		Failure f = new Failure(a, link, sig, cause, decision, why, best, fromTakeoff, onLink + 1, unchanged);
		byLink.computeIfAbsent(link, k -> new ArrayList<>()).add(f);
		failures.add(f);
		return f;
	}

	/**
	 * A jump that landed. A link that failed keeps being flown the changed way for the rest of the trip: the plain way is
	 * the one that failed, and taking it again would be repeating it.
	 */
	public void landed(Vec3 from, Vec3 to) {
		landings++;
	}

	private int landings;

	/** Links the explorer must not take now: banned and avoided for the trip. */
	public LongSet bans() {
		return avoided;
	}

	/** The part of bans() physics rules out (no approach lands). */
	public LongSet impossible() {
		return impossible;
	}

	/** Whether this link failed before and (not banned) is to be flown the changed way. */
	public boolean retryChanged(long link) {
		return retry.contains(link);
	}

	/** Whether this attempt (link, take-off cell, speed, heading) is the same as one that failed. */
	public boolean failedBefore(Vec3 from, Vec3 to, Vec3 takeoff, Vec3 velocity) {
		return signatures.contains(signature(FieldExplorer.linkKey(from, to), takeoff, velocity));
	}

	/**
	 * Lifts the trip's avoidances that physics didn't rule out (the UNAVAILABLE standing): each may be tried once more,
	 * changed. Returns how many were lifted.
	 */
	public int liftAvoided() {
		int n = 0;
		LongOpenHashSet keep = new LongOpenHashSet(impossible);
		for (long k : avoided) {
			if (!impossible.contains(k)) {
				retry.add(k);
				n++;
			}
		}
		avoided.clear();
		avoided.addAll(keep);
		return n;
	}

	public List<Failure> failures() {
		return failures;
	}

	/** Failures on a link that had failed before. */
	public int repeatsOnLink() {
		return repeatsOnLink;
	}

	/** Failures made the same way as an earlier failure (should stay 0). */
	public int unchangedRepeats() {
		return unchangedRepeats;
	}

	public int count(Cause cause) {
		int n = 0;
		for (Failure f : failures) {
			if (f.cause() == cause) {
				n++;
			}
		}
		return n;
	}

	/**
	 * Where navigation stands. refused: the banned links the explorer's search had to refuse (FieldExplorer.refusedBans);
	 * verified: whether every jump on the way found has been flown.
	 */
	public Standing standing(FieldExplorer.Outcome outcome, LongSet refused, boolean verified) {
		if (outcome == null) {
			return Standing.UNEXPLORED;
		}
		switch (outcome) {
			case REACHED:
				return verified ? Standing.VERIFIED_WAY : Standing.UNVERIFIED_WAY;
			case UNKNOWN:
			case BUDGET:
				return Standing.UNEXPLORED;
			default:
				break;
		}
		for (long k : refused) {
			if (avoided.contains(k) && !impossible.contains(k)) {
				return Standing.UNAVAILABLE;
			}
		}
		return Standing.UNREACHABLE;
	}

	/** The same attempt: link, take-off block, speed in 0.05 b/t steps, heading in 15 degree steps. */
	static long signature(long link, Vec3 takeoff, Vec3 velocity) {
		long cell = ((long) Math.floor(takeoff.x) & 0xFFFFF) << 20 | ((long) Math.floor(takeoff.z) & 0xFFFFF);
		long speed = Math.round(Math.hypot(velocity.x, velocity.z) / 0.05);
		long heading = Math.round(Math.toDegrees(Math.atan2(velocity.z, velocity.x)) / 15.0) & 0x1F;
		long h = link * 0x9E3779B97F4A7C15L;
		h ^= cell * 0xC2B2AE3D27D4EB4FL;
		h ^= (speed << 5 | heading) * 0x165667B19E3779F9L;
		return h;
	}
}
