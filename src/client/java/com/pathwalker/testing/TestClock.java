package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.AStarPathfinder;
import java.lang.reflect.Field;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Util;

/**
 * Test mode only (the deterministic gate runs: AStarPathfinder.isDeterministic()). There the game waits for the planner
 * where it is due (the first route search, a trajectory search, the warm-up plans), so every run gives the same ticks on
 * any machine. While it waits nothing is drawn, and afterwards the client's timer replays the ticks it missed, up to 10 in
 * one frame: on the recordings the player freezes, then jumps ahead (q4-tours: 101 frames over 50 ms, 31 over a second).
 * After a client tick that took longer than LONG_TICK_MS, the timer is set to now, so the missed ticks are dropped rather
 * than replayed: the game pauses and goes on at its normal pace, and the recording's frozen stretch can be cut (cutleg.js).
 * Trip times are counted in ticks (arrivalTicks / 20), so no result changes. Real-time play is never touched.
 * PATHWALKER_TEST_CATCH_UP=1 keeps the old catch-up.
 */
public final class TestClock {
	private static final boolean KEEP_CATCH_UP = "1".equals(System.getenv("PATHWALKER_TEST_CATCH_UP"));
	private static final long LONG_TICK_MS = 60L;
	private static Field lastMs;
	private static boolean looked;
	private static int dropped;
	private static long droppedMs;

	private TestClock() {
	}

	/** At the end of each client tick: startNanos is when its START_CLIENT_TICK handlers began. */
	public static void afterTick(Minecraft client, long startNanos) {
		if (KEEP_CATCH_UP || !AStarPathfinder.isDeterministic()) {
			return;
		}
		long took = (System.nanoTime() - startNanos) / 1_000_000L;
		if (took < LONG_TICK_MS) {
			return;
		}
		DeltaTracker tracker = client.getDeltaTracker();
		Field field = field(tracker);
		if (field == null) {
			return;
		}
		try {
			field.setLong(tracker, Util.getMillis());
			dropped++;
			droppedMs += took;
		} catch (IllegalAccessException e) {
			lastMs = null;
		}
	}

	/** How many long ticks had their catch-up dropped, and their time, since the last call; then resets. */
	public static String summaryAndReset() {
		String s = dropped + " long ticks (" + droppedMs + " ms) not replayed";
		dropped = 0;
		droppedMs = 0L;
		return s;
	}

	private static Field field(DeltaTracker tracker) {
		if (!looked) {
			looked = true;
			try {
				Field f = tracker.getClass().getDeclaredField("lastMs");
				f.setAccessible(true);
				lastMs = f;
			} catch (ReflectiveOperationException | RuntimeException e) {
				// Not the development names (a release build): the timer is left as the game has it.
				PathWalkerClient.LOGGER.info("[test-clock] timer field not found ({}); missed ticks are replayed as usual", e.toString());
			}
		}
		return lastMs;
	}
}
