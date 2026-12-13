package com.pathwalker.view;

import com.pathwalker.PathWalkerClient;
import java.util.LinkedHashSet;
import java.util.Set;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;

/**
 * Watches who turns the view, tick by tick, to catch two of them fighting over it (2026-12-12: the user saw the view
 * conflicted and buggy while foraging). Everything that turns the view says so here (note): the hand model ("hand"),
 * PathWalker's walking camera ("walk"), the farming swings ("harvest"). Once a tick (END_CLIENT_TICK) it looks at how
 * the view moved and who moved it, and logs, as "[view]" lines in the game log:
 *
 * <ul>
 *   <li>conflict: two of them turned the view in the same tick;
 *   <li>jerk: the view turned more than JERK degrees one way and then back the other way the next tick, or more than
 *       SNAP degrees in one tick;
 *   <li>unowned: while one of ours is running (InputLock), the view moved and none of ours said it moved it.
 * </ul>
 *
 * Counts are kept for a test run's RESULT line and the engines' stop lines (summary); reset() starts them afresh.
 */
public final class ViewWatch {
	/** Degrees a tick, each way, for a back-and-forth to count as a jerk. */
	private static final float JERK = 3.0F;
	/** Degrees in one tick that count as a snap whoever made it. */
	private static final float SNAP = 40.0F;
	/** Ticks between log lines of one kind, so a long fight is one line now and then, not a flood. */
	private static final int QUIET = 10;

	private static final Set<String> writers = new LinkedHashSet<>();
	/** What the engine running was doing this tick (context), and the tick before: put on every line, to find where a fault comes from. */
	private static String context = "", lastContext = "";
	private static String lastWriters = "";
	private static float lastYaw = Float.NaN, lastPitch;
	private static float lastDYaw, lastDPitch;
	private static long tick;
	private static int conflicts, jerks, snaps, unowned, handovers;
	private static long conflictLogged = -QUIET, jerkLogged = -QUIET, unownedLogged = -QUIET;

	private ViewWatch() {
	}

	/** Said by whatever turns the view, each time it does. */
	public static void note(String who) {
		writers.add(who);
	}

	/** Said once a tick by an engine running: what it is doing, e.g. "forager CHOP 3". */
	public static void context(String what) {
		context = what;
	}

	/** Who turned the view in the last tick ("" for nobody), e.g. "hand+walk". For test sheets. */
	public static String owners() {
		return lastWriters;
	}

	public static void reset() {
		conflicts = jerks = snaps = unowned = handovers = 0;
	}

	public static int conflicts() {
		return conflicts;
	}

	public static int jerks() {
		return jerks + snaps;
	}

	public static String summary() {
		return "view: " + conflicts + " conflicts, " + jerks + " jerks, " + snaps + " snaps, " + unowned + " unowned turns, " + handovers + " hand-overs";
	}

	/** Once a tick, at its end. */
	public static void tick(LocalPlayer player) {
		tick++;
		String who = String.join("+", writers);
		writers.clear();
		String doing = context.isEmpty() ? "" : " [" + (context.equals(lastContext) ? context : lastContext + " -> " + context) + "]";
		lastContext = context;
		context = "";
		if (player == null) {
			lastYaw = Float.NaN;
			lastWriters = "";
			return;
		}
		float yaw = player.getYRot(), pitch = player.getXRot();
		if (Float.isNaN(lastYaw)) {
			lastYaw = yaw;
			lastPitch = pitch;
			lastWriters = who;
			return;
		}
		float dYaw = Mth.wrapDegrees(yaw - lastYaw), dPitch = pitch - lastPitch;
		boolean ours = com.pathwalker.movement.InputLock.running();
		if (who.contains("+") && !lastWriters.contains("+")) {
			// One stopped and the next began within the tick (the hand let go, the walk took over): a hand-over, not a fight.
			// Counted apart; a hand-over that jolts the view shows as a jerk or snap all the same.
			handovers++;
		} else if (who.contains("+")) {
			conflicts++;
			if (tick - conflictLogged >= QUIET) {
				conflictLogged = tick;
				PathWalkerClient.LOGGER.info("[view] conflict: {} turned the view in the same tick (yaw {} pitch {}), {} so far{}", who, f(dYaw), f(dPitch), conflicts, doing);
			}
		}
		boolean back = Math.abs(lastDYaw) > JERK && Math.abs(dYaw) > JERK && Math.signum(lastDYaw) != Math.signum(dYaw)
			|| Math.abs(lastDPitch) > JERK && Math.abs(dPitch) > JERK && Math.signum(lastDPitch) != Math.signum(dPitch);
		boolean snap = Math.abs(dYaw) > SNAP || Math.abs(dPitch) > SNAP;
		if ((back || snap) && (ours || !who.isEmpty())) {
			if (snap) {
				snaps++;
			} else {
				jerks++;
			}
			if (tick - jerkLogged >= QUIET) {
				jerkLogged = tick;
				PathWalkerClient.LOGGER.info("[view] {}: yaw {} then {}, pitch {} then {}, by {} (before: {}){}", snap ? "snap" : "jerk", f(lastDYaw), f(dYaw), f(lastDPitch),
					f(dPitch), who.isEmpty() ? "nobody" : who, lastWriters.isEmpty() ? "nobody" : lastWriters, doing);
			}
		}
		if (ours && who.isEmpty() && (Math.abs(dYaw) > 0.5F || Math.abs(dPitch) > 0.5F)) {
			unowned++;
			if (tick - unownedLogged >= QUIET * 10) {
				unownedLogged = tick;
				PathWalkerClient.LOGGER.info("[view] unowned: the view turned (yaw {} pitch {}) with none of ours turning it, {} so far{}", f(dYaw), f(dPitch), unowned, doing);
			}
		}
		lastDYaw = dYaw;
		lastDPitch = dPitch;
		lastYaw = yaw;
		lastPitch = pitch;
		lastWriters = who;
	}

	private static String f(float degrees) {
		return String.format(java.util.Locale.ROOT, "%+.1f", degrees);
	}
}
