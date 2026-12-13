package com.pathwalker.testing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * What the walker decided during one trip, event by event. The trace says what the player did each tick; this says why: every
 * route found or adopted, every replan asked for, put off or made, every recovery action and local repair, each jump made and
 * where it came down against where it was aimed, and the end. Around anything that looks wrong (an anomaly: braking hard, no
 * progress, a missed landing, a failure) it also keeps the blocks around the player and the movement planner's every option
 * over the two seconds before and the half second after, with its score or the safety check that ruled it out.
 *
 * Kept in memory for the current trip only and written beside the trace (<trace>.events.jsonl, one JSON object a line) when a
 * test run saves it. On only in test runs (PATHWALKER_TRACE_ALL, which the gate script sets, or PATHWALKER_EVENTS): in normal
 * play every call returns at once. tools/run-report.js reads these files.
 *
 * A failure in the walker's own movement went unseen twice for want of this: six replans in a row were put off while the
 * player bobbed on a vine and the leg gave up with "replans 0" in its result (galatea-757706 tour-04, fix15-god), and half of
 * all gap jumps braked on the approach for a reason only a dump of the planner's options could show.
 */
public final class TripLog {
	/** Test runs only; nothing is kept in normal play. */
	public static final boolean ENABLED = System.getenv("PATHWALKER_TRACE_ALL") != null || System.getenv("PATHWALKER_EVENTS") != null;
	/**
	 * The planner's options are formatted every tick for the ring below, which costs time; against the clock (-RealTime runs) that
	 * would change what the planner manages to try, so those runs keep events but not decisions.
	 */
	public static final boolean DECISIONS = ENABLED && System.getenv("PATHWALKER_REALTIME_PLANNING") == null;

	private static final int MAX_EVENTS = 60_000;
	/** Ticks of planner decisions kept, so an anomaly can show what led to it. */
	private static final int DECISION_TICKS = 40;
	/** Ticks of decisions after an anomaly that go out with it. */
	private static final int DECISION_AFTER_TICKS = 10;
	/** At most one dump of decisions in this many ticks, or a long struggle would fill the file with them. */
	private static final int DECISION_GAP_TICKS = 60;
	/** At most this many dumps of decisions a trip: each is a few hundred kilobytes. */
	private static final int MAX_DECISION_DUMPS = 8;
	/** Options kept a tick in a dump: the best scored ones... */
	private static final int KEEP_SCORED = 12;
	/** ...and one of each kind of unsafe (jump mode and reason), up to this many. */
	private static final int KEEP_UNSAFE = 8;
	/** A clock event this often, so every trace tick can be put on the wall clock (and the video's). */
	private static final int CLOCK_TICKS = 100;
	private static final java.util.regex.Pattern SCORE = java.util.regex.Pattern.compile(" score +(-?[0-9.]+)");
	private static final java.util.regex.Pattern UNSAFE = java.util.regex.Pattern.compile("^(\\S+?)/\\S+.* UNSAFE \\(([^)]*)\\)");
	private static final int SNAPSHOT_RADIUS = 4;
	private static final int SNAPSHOT_BELOW = 3;
	private static final int SNAPSHOT_ABOVE = 4;
	private static final String SYMBOLS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

	private record Decision(int tick, String chosen, List<String> options) {}

	private static final List<String> events = new ArrayList<>();
	private static final Decision[] decisions = new Decision[DECISION_TICKS];
	private static int tick;
	private static int dropped;
	private static int flushAt = -1;
	private static String flushWhy = "";
	private static int lastFlush = Integer.MIN_VALUE / 2;
	private static int anomalies;
	private static int dumps;

	private TripLog() {}

	/** A new trip: what the last one kept is dropped. */
	public static void newTrip(Object... details) {
		if (!ENABLED) {
			return;
		}
		events.clear();
		Arrays.fill(decisions, null);
		tick = 0;
		dropped = 0;
		flushAt = -1;
		lastFlush = Integer.MIN_VALUE / 2;
		anomalies = 0;
		dumps = 0;
		event("trip", details);
	}

	/** The trace's tick number, set by the movement controller as each trace line is made, so events and trace lines match up. */
	public static void tick(int traceTick) {
		if (!ENABLED) {
			return;
		}
		tick = traceTick;
		if (tick % CLOCK_TICKS == 0) {
			event("clock");
		}
		if (flushAt >= 0 && tick >= flushAt) {
			flushDecisions();
		}
		// A replay is judged on its first ticks, some of it on the planner's choices (regress.js maxKeptBelowBest), so those go
		// out whatever happens: a replay with nothing wrong in it left no decisions, and its commitment check had nothing to read.
		if (DECISIONS && Replay.active() != null && tick < REPLAY_DECISION_TICKS && (tick + 1) % DECISION_TICKS == 0) {
			writeDecisions("replay");
		}
	}

	/** A replay's decisions go out for this many ticks from its start. */
	private static final int REPLAY_DECISION_TICKS = 2 * DECISION_TICKS;

	public static int currentTick() {
		return tick;
	}

	public static int anomalies() {
		return anomalies;
	}

	/** One event: its type and pairs of name and value (numbers, text, true/false, Vec3, BlockPos, lists, arrays, JSON). */
	public static void event(String type, Object... details) {
		if (!ENABLED) {
			return;
		}
		if (events.size() >= MAX_EVENTS) {
			dropped++;
			return;
		}
		JsonObject o = new JsonObject();
		o.addProperty("t", tick);
		o.addProperty("ms", System.currentTimeMillis());
		o.addProperty("type", type);
		for (int i = 0; i + 1 < details.length; i += 2) {
			// A detail can't take the place of the event's own tick, time or type (a "type" detail once made a jump's event a "WALK").
			String key = String.valueOf(details[i]);
			o.add(key.equals("t") || key.equals("ms") || key.equals("type") ? key + "_" : key, json(details[i + 1]));
		}
		events.add(o.toString());
	}

	/**
	 * Something looks wrong. Notes it with the blocks around the player, and has the planner's options from the last
	 * DECISION_TICKS and the next DECISION_AFTER_TICKS written out (unless a dump went out just before).
	 */
	public static void anomaly(String kind, Level level, Vec3 at, Object... details) {
		if (!ENABLED) {
			return;
		}
		anomalies++;
		Object[] all = new Object[details.length + 4];
		all[0] = "kind";
		all[1] = kind;
		all[2] = "at";
		all[3] = at;
		System.arraycopy(details, 0, all, 4, details.length);
		event("anomaly", all);
		if (level != null && at != null) {
			blocks(level, at, kind);
		}
		if (DECISIONS && flushAt < 0 && tick - lastFlush >= DECISION_GAP_TICKS && dumps < MAX_DECISION_DUMPS) {
			flushAt = tick + DECISION_AFTER_TICKS;
			flushWhy = kind;
		}
	}

	/** Whether the movement planner should list every option it weighs this tick (see decision). */
	public static boolean wantsDecisions() {
		return DECISIONS;
	}

	/** This tick's planner options, one line each, kept for DECISION_TICKS in case an anomaly needs them. */
	public static void decision(int traceTick, String chosen, List<String> options) {
		if (!DECISIONS) {
			return;
		}
		decisions[Math.floorMod(traceTick, DECISION_TICKS)] = new Decision(traceTick, chosen, options);
	}

	/** The blocks in a box round a spot, as a palette and one symbol a block (y, then z, then x, from the low corner). */
	public static void blocks(Level level, Vec3 at, String why) {
		if (!ENABLED) {
			return;
		}
		BlockPos centre = BlockPos.containing(at);
		int x0 = centre.getX() - SNAPSHOT_RADIUS;
		int y0 = centre.getY() - SNAPSHOT_BELOW;
		int z0 = centre.getZ() - SNAPSHOT_RADIUS;
		int width = SNAPSHOT_RADIUS * 2 + 1;
		int height = SNAPSHOT_BELOW + SNAPSHOT_ABOVE + 1;
		List<String> palette = new ArrayList<>();
		Map<String, Integer> index = new HashMap<>();
		StringBuilder data = new StringBuilder(width * width * height);
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int y = 0; y < height; y++) {
			for (int z = 0; z < width; z++) {
				for (int x = 0; x < width; x++) {
					BlockState state = level.getBlockState(pos.set(x0 + x, y0 + y, z0 + z));
					String name = state.getBlock().getDescriptionId().replace("block.minecraft.", "");
					int i = index.computeIfAbsent(name, n -> {
						palette.add(n);
						return palette.size() - 1;
					});
					data.append(i < SYMBOLS.length() ? SYMBOLS.charAt(i) : '?');
				}
			}
		}
		event("blocks", "why", why, "origin", new int[] {x0, y0, z0}, "size", new int[] {width, height, width}, "order", "y,z,x", "palette", palette, "data", data.toString());
	}

	/** The trip is over (or its trace is being saved): any decisions waiting for their last ticks go out now. */
	public static void flushPending() {
		if (ENABLED && flushAt >= 0) {
			flushDecisions();
		}
	}

	/** Writes this trip's events, one JSON object a line. */
	public static void save(Path file) {
		if (!ENABLED) {
			return;
		}
		flushPending();
		List<String> lines = new ArrayList<>(events);
		if (dropped > 0) {
			JsonObject o = new JsonObject();
			o.addProperty("t", tick);
			o.addProperty("type", "dropped");
			o.addProperty("count", dropped);
			lines.add(o.toString());
		}
		try {
			Files.write(file, lines, StandardCharsets.UTF_8);
		} catch (IOException e) {
			com.pathwalker.PathWalkerClient.LOGGER.warn("Could not save trip events to {}", file, e);
		}
	}

	private static void flushDecisions() {
		lastFlush = tick;
		flushAt = -1;
		dumps++;
		writeDecisions(flushWhy);
	}

	/** Writes the decisions kept for the last DECISION_TICKS ticks, as events. */
	private static void writeDecisions(String why) {
		int newest = tick;
		for (int i = 0; i < DECISION_TICKS; i++) {
			Decision d = decisions[Math.floorMod(newest + 1 + i, DECISION_TICKS)];
			if (d == null || d.tick() > newest || d.tick() <= newest - DECISION_TICKS) {
				continue;
			}
			JsonArray options = new JsonArray();
			for (String option : best(d.options())) {
				options.add(option);
			}
			event("decisions", "why", why, "at", d.tick(), "chosen", d.chosen(), "tried", d.options().size(), "options", options);
		}
	}

	/** The options worth reading: the KEEP_SCORED best scored, best first, then one of each kind of unsafe. */
	private static List<String> best(List<String> options) {
		List<String> scored = new ArrayList<>();
		List<String> unsafe = new ArrayList<>();
		java.util.Set<String> kinds = new java.util.HashSet<>();
		for (String option : options) {
			if (SCORE.matcher(option).find()) {
				scored.add(option);
			} else {
				java.util.regex.Matcher m = UNSAFE.matcher(option);
				if (unsafe.size() < KEEP_UNSAFE && (!m.find() || kinds.add(m.group(1) + " " + m.group(2)))) {
					unsafe.add(option);
				}
			}
		}
		scored.sort(java.util.Comparator.comparingDouble(TripLog::scoreOf).reversed());
		List<String> kept = new ArrayList<>(scored.subList(0, Math.min(KEEP_SCORED, scored.size())));
		kept.addAll(unsafe);
		return kept;
	}

	private static double scoreOf(String option) {
		java.util.regex.Matcher m = SCORE.matcher(option);
		return m.find() ? Double.parseDouble(m.group(1)) : Double.NEGATIVE_INFINITY;
	}

	private static JsonElement json(Object value) {
		if (value == null) {
			return JsonNull.INSTANCE;
		}
		if (value instanceof JsonElement element) {
			return element;
		}
		if (value instanceof Double d) {
			return number(d);
		}
		if (value instanceof Float f) {
			return number(f);
		}
		if (value instanceof Number n) {
			return new com.google.gson.JsonPrimitive(n);
		}
		if (value instanceof Boolean b) {
			return new com.google.gson.JsonPrimitive(b);
		}
		if (value instanceof Vec3 v) {
			JsonArray a = new JsonArray();
			a.add(number(v.x));
			a.add(number(v.y));
			a.add(number(v.z));
			return a;
		}
		if (value instanceof BlockPos p) {
			JsonArray a = new JsonArray();
			a.add(p.getX());
			a.add(p.getY());
			a.add(p.getZ());
			return a;
		}
		if (value instanceof int[] ints) {
			JsonArray a = new JsonArray();
			for (int i : ints) {
				a.add(i);
			}
			return a;
		}
		if (value instanceof double[] doubles) {
			JsonArray a = new JsonArray();
			for (double d : doubles) {
				a.add(number(d));
			}
			return a;
		}
		if (value instanceof Iterable<?> items) {
			JsonArray a = new JsonArray();
			for (Object item : items) {
				a.add(json(item));
			}
			return a;
		}
		if (value instanceof Enum<?> e) {
			return new com.google.gson.JsonPrimitive(e.name());
		}
		return new com.google.gson.JsonPrimitive(String.valueOf(value));
	}

	/** Three decimals is a millimetre: plenty, and it keeps the file small. Not a number becomes null (JSON has no NaN). */
	private static JsonElement number(double d) {
		if (Double.isNaN(d) || Double.isInfinite(d)) {
			return JsonNull.INSTANCE;
		}
		return new com.google.gson.JsonPrimitive(Math.round(d * 1000.0) / 1000.0);
	}
}
