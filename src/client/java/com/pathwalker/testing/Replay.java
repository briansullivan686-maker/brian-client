package com.pathwalker.testing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.MoveType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/**
 * One moment of a test run played again: PATHWALKER_REPLAY=<trace file>@<tick> (tools/aotv-gates.ps1 -Replay sets it, and runs
 * only that trace's gate and leg). The leg starts from the last tick at or before the one asked for on which the player was on
 * the ground: its spot, facing and speed, and the route the walker was following then, taken from the trip log beside the trace
 * (<trace>.events.jsonl), with no search. With the plan dump on (-PlanDump 0-40) the game's log shows the movement planner's
 * every option from that moment, and a change to the planner can be tried on just that moment in about a minute instead of a
 * whole tour.
 *
 * Not an exact copy. The planner's memory of the ticks before (its last plan, the calibration, how far the camera was turning)
 * starts fresh, a route still being tidied may have changed since it was last logged, and positions in the trace are rounded
 * to a hundredth of a block; so the replay drifts from the original after a while. tools/replay-check.js puts the two side by
 * side and says from which tick they part.
 */
public final class Replay {
	/** The replay asked for, or null: in every normal run. Moved back by {@link #stepBack} when its spot has nothing under it. */
	private static Replay active = load(System.getenv("PATHWALKER_REPLAY"));

	public static Replay active() {
		return active;
	}

	/**
	 * Starts the replay from the tick on the ground before its own, when its own spot has nothing under it. The game settles the
	 * player's height before moving them across, so the tick a jump is taken right at the edge has them on the ground with
	 * their spot already past it: placed there to start, the player falls (Gold Mine, a block's drop, tick 241). False when
	 * there is no earlier tick on the ground.
	 */
	public static boolean stepBack() {
		Replay from = active;
		if (from == null) {
			return false;
		}
		try {
			active = read(from.trace, from.events, from.tick - 1);
			PathWalkerClient.LOGGER.info("[replay] nothing under ({} {} {}) at tick {}: starting from tick {} at ({} {} {}) instead", from.position.x,
				from.position.y, from.position.z, from.tick, active.tick, active.position.x, active.position.y, active.position.z);
			return true;
		} catch (IOException | RuntimeException e) {
			PathWalkerClient.LOGGER.error("[replay] nothing under the start at tick {}, and no tick on the ground before it: {}", from.tick, e.toString());
			return false;
		}
	}

	private final Path trace;
	private final Path events;
	/**
	 * PATHWALKER_REPLAY_SEARCH=1: search for a route afresh from the replay's spot, standing, instead of following the one logged
	 * then. For trying a change to the route search on one place; the planner's state and the player's speed aren't carried over.
	 */
	public static final boolean SEARCH = "1".equals(System.getenv("PATHWALKER_REPLAY_SEARCH"));

	public final String routeId;
	/** The trace tick the replay starts from: the one asked for, or the last on the ground before it. */
	public final int tick;
	public final Vec3 position;
	public final Vec3 velocity;
	public final float yaw;
	public final boolean sprinting;
	/** The plan the trace had chosen the tick before (its label, no score), or null if it wasn't the movement planner's. */
	public final String planLabel;
	/** For how many ticks before that the same plan had been chosen. */
	public final int committedTicks;
	/** The camera's turn the tick before, degrees a tick. */
	public final float turnRate;
	/** The route from the section the player was on, to its end. */
	public final List<Vec3> points;
	public final List<MoveType> types;
	public final boolean complete;

	private Replay(Path trace, Path events, String routeId, int tick, Vec3 position, Vec3 velocity, float yaw, boolean sprinting, String planLabel,
		int committedTicks, float turnRate, List<Vec3> points, List<MoveType> types, boolean complete) {
		this.trace = trace;
		this.events = events;
		this.routeId = routeId;
		this.tick = tick;
		this.position = position;
		this.velocity = velocity;
		this.yaw = yaw;
		this.sprinting = sprinting;
		this.planLabel = planLabel;
		this.committedTicks = committedTicks;
		this.turnRate = turnRate;
		this.points = points;
		this.types = types;
		this.complete = complete;
	}

	public boolean isFor(String route) {
		return routeId.equals(route);
	}

	private static Replay load(String spec) {
		if (spec == null || spec.isBlank()) {
			return null;
		}
		try {
			int at = spec.lastIndexOf('@');
			if (at < 0) {
				throw new IllegalArgumentException("expected <trace file>@<tick>");
			}
			Path trace = Path.of(spec.substring(0, at).trim());
			if (trace.toString().endsWith(".events.jsonl")) {
				trace = trace.resolveSibling(trace.getFileName().toString().replace(".events.jsonl", ".log"));
			}
			int wanted = Integer.parseInt(spec.substring(at + 1).trim());
			Replay replay = read(trace, trace.resolveSibling(trace.getFileName().toString().replace(".log", ".events.jsonl")), wanted);
			PathWalkerClient.LOGGER.info("[replay] {} from tick {} (asked for {}): at ({} {} {}) moving ({} {} {}) facing {}, on a route of {} sections from there",
				replay.routeId, replay.tick, wanted, replay.position.x, replay.position.y, replay.position.z, replay.velocity.x, replay.velocity.y,
				replay.velocity.z, replay.yaw, replay.types.size());
			return replay;
		} catch (IOException | RuntimeException e) {
			PathWalkerClient.LOGGER.error("[replay] can't replay {}: {}", spec, e.toString());
			return null;
		}
	}

	private static Replay read(Path trace, Path events, int wanted) throws IOException {
		List<String> lines = Files.readAllLines(trace, StandardCharsets.UTF_8);
		String[] head = lines.get(0).split(" ");
		if (head.length < 2 || !head[0].equals("route")) {
			throw new IllegalArgumentException("not a trace: " + trace);
		}
		String routeId = head[1];
		// The last tick at or before the one wanted with the player on the ground: a replay begins from standing on something.
		String[] row = null;
		int segment = -1;
		int routeSize = -1;
		// The plan chosen on each tick so far, and for how many ticks in a row: kept for the tick before the start.
		String lastLabel = null;
		int lastRun = 0;
		float lastRate = 0.0F;
		String startLabel = null;
		int startRun = 0;
		float startRate = 0.0F;
		for (String line : lines) {
			String[] parts = line.split("\\|");
			if (parts.length < 4) {
				continue;
			}
			String[] a = parts[0].trim().split("\\s+");
			if (a.length < 13 || !a[0].matches("\\d+")) {
				continue;
			}
			int tick = Integer.parseInt(a[0]);
			if (tick > wanted) {
				break;
			}
			java.util.regex.Matcher seg = java.util.regex.Pattern.compile("seg (\\d+)/(\\d+)").matcher(parts[parts.length - 1]);
			if (a[10].equals("G") && seg.find()) {
				row = a;
				segment = Integer.parseInt(seg.group(1));
				routeSize = Integer.parseInt(seg.group(2));
				startLabel = lastLabel;
				startRun = lastRun;
				startRate = lastRate;
			}
			String label = planLabel(parts[1]);
			lastRun = label != null && label.equals(lastLabel) ? lastRun + 1 : 1;
			lastLabel = label;
			lastRate = Float.parseFloat(a[8]);
		}
		if (row == null) {
			throw new IllegalArgumentException("no tick on the ground at or before " + wanted + " in " + trace);
		}
		int tick = Integer.parseInt(row[0]);
		Vec3 position = new Vec3(Double.parseDouble(row[1]), Double.parseDouble(row[2]), Double.parseDouble(row[3]));
		Vec3 velocity = new Vec3(Double.parseDouble(row[4]), Double.parseDouble(row[5]), Double.parseDouble(row[6]));
		float yaw = Float.parseFloat(row[7]);
		boolean sprinting = row[9].contains("R");

		// The route as last logged at or before that tick.
		JsonObject route = null;
		for (String line : Files.readAllLines(events, StandardCharsets.UTF_8)) {
			if (line.isBlank() || !line.contains("\"type\":\"route\"")) {
				continue;
			}
			JsonObject o = JsonParser.parseString(line).getAsJsonObject();
			if (o.get("t").getAsInt() <= tick) {
				route = o;
			}
		}
		if (route == null) {
			throw new IllegalArgumentException("the trip log has no route logged by tick " + tick);
		}
		List<Vec3> points = new ArrayList<>();
		for (JsonElement e : route.getAsJsonArray("points")) {
			JsonArray p = e.getAsJsonArray();
			points.add(new Vec3(p.get(0).getAsDouble(), p.get(1).getAsDouble(), p.get(2).getAsDouble()));
		}
		List<MoveType> types = new ArrayList<>();
		for (JsonElement e : route.getAsJsonArray("types")) {
			types.add(MoveType.valueOf(e.getAsString()));
		}
		// From the section the player was on. The trace names it, if the route logged is the one it was on (same size);
		// otherwise the section nearest the spot.
		int from = routeSize == points.size() && segment < types.size() ? segment : nearestSection(points, position);
		return new Replay(trace, events, routeId, tick, position, velocity, yaw, sprinting, startLabel, Math.max(0, startRun - 1), startRate, new ArrayList<>(points.subList(from, points.size())),
			new ArrayList<>(types.subList(from, types.size())), route.get("complete").getAsBoolean());
	}

	/** A trace's plan column ("NEVER/FORWARD +6 x1.5 101.32 [jumps ...]") as the plan's label, or null for climbing, swimming and the like. */
	private static String planLabel(String column) {
		String plan = column.trim();
		int bracket = plan.indexOf(" [");
		if (bracket >= 0) {
			plan = plan.substring(0, bracket);
		}
		int space = plan.lastIndexOf(' ');
		if (!plan.contains("/") || space < 0 || !plan.substring(space + 1).matches("-?[0-9.]+")) {
			return null;
		}
		return plan.substring(0, space);
	}

	private static int nearestSection(List<Vec3> points, Vec3 at) {
		int best = 0;
		double bestDistance = Double.POSITIVE_INFINITY;
		for (int i = 0; i + 1 < points.size(); i++) {
			Vec3 a = points.get(i);
			Vec3 ab = points.get(i + 1).subtract(a);
			double length = ab.lengthSqr();
			double t = length < 1.0E-9 ? 0.0 : Math.max(0.0, Math.min(1.0, at.subtract(a).dot(ab) / length));
			double distance = a.add(ab.scale(t)).distanceTo(at);
			if (distance < bestDistance - 1.0E-6) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}
}
