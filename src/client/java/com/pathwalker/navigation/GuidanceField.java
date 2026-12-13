package com.pathwalker.navigation;

import com.pathwalker.movement.MovementProfile;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * The guidance field (exp/guidance, PATHWALKER_GUIDANCE=1): ticks from any place a player can stand to the destination, over
 * the ground round a route, by the moves physics allows rather than by the route's sections.
 *
 * <p>The nodes are the places a player can stand: a floor with room for the body above it, in every column within WIDTH of
 * the route found by the block search, at each level the route passes that column at (DOWN under to UP over). The links
 * are moves, priced in ticks by the movement profile's own physics (the one the route search uses):
 * <ul>
 * <li>walking to a column beside, up or down a step;</li>
 * <li>dropping off an edge to a column beside, as far down as a fall is safe;</li>
 * <li>climbing a ladder or vine up or down a block;</li>
 * <li>jumping, up to the jump's apex and down to the safe fall, to any floor the jump reaches from the run-up the ground
 *     behind the take-off allows, with the arc clear of blocks. Short jumps (two columns) are tried everywhere; longer ones
 *     only where they would get there sooner than the ways already known (LONG_GAIN), so the arc is checked where it
 *     matters.</li>
 * </ul>
 * A jump with Jump Boost IV is a full jump whatever its height: up one block costs 20 ticks in the air, up four 12. The
 * field therefore prices a climb by its flights, not its steps, and a flight that passes three steps costs what one does.
 * That is what the block search can't express: its jump-ups reach the next column only, so a staircase is one flight a
 * step (route-quality.md: 811 of the islands' 1,747 lost ticks are planned jumps the line doesn't need).
 *
 * <p>Built once a route, off the game thread, by Dijkstra backwards from the destination; read by the trajectory search
 * (field goals: a plan is charged the field's ticks on from where it ends), by navigation (how much is left, which way is
 * on, the route the field would take from wherever the player is) and by the renderer. It is an estimate of the time on,
 * not a bound: momentum it leaves out (a jump is priced as taken at the speed its run-up allows), and the arc is checked
 * along its line, not for the body's width. The trajectory search plays exact physics within it.
 */
public final class GuidanceField implements com.pathwalker.movement.TimeField {
	/** P7: arcClear looks at the arc's own low (not raised to the landing's height) and at the body's leading edge. */
	/** exp/adaptive: how a jump up meets the landing's column (Moves.entersLanding); PATHWALKER_FIELD_LANDING_ENTRY=0 turns it off. */
	public static boolean LANDING_ENTRY = !"0".equals(System.getenv("PATHWALKER_FIELD_LANDING_ENTRY"));
	public static boolean ARC_LOW = !"0".equals(System.getenv("PATHWALKER_FIELD_ARC_LOW"));
	/** A jump down falls the rest of the way inside the landing column: that column has to be open down to the landing (fallsInto). */
	public static boolean FALL_COLUMN = !"0".equals(System.getenv("PATHWALKER_FIELD_FALL_COLUMN"));
	/** P7: a jump's reach without its landing tick's sideways travel (fieldReach). */
	public static boolean LANDING_TICK = !"0".equals(System.getenv("PATHWALKER_FIELD_LANDING_TICK"));

	public static final byte NONE = 0;
	public static final byte WALK = 1;
	public static final byte DROP = 2;
	public static final byte JUMP = 3;
	public static final byte CLIMB = 4;

	/** Columns this far either side of the route's line are in the field, in blocks. */
	public static final double WIDTH = envDouble("PATHWALKER_GUIDANCE_WIDTH", 8.0);
	/** A column is open from this far under the lowest the route passes beside it to UP over the highest, per level. */
	private static final int DOWN = 6;
	private static final int UP = 6;
	/** Jumps are tried as far as this many blocks across (the longest God Potion jump carries 9.9 falling 2.5). */
	private static final int JUMP_REACH = 10;
	/** A long jump is linked only when it gets there this many ticks sooner than the ways already known. */
	private static final double LONG_GAIN = 2.0;
	/** A jump must land this much inside its reach (the old rule, PATHWALKER_GUIDANCE_EDGE_REACH=0). */
	private static final double REACH_MARGIN = 0.4;
	/**
	 * NG1: a jump is measured as the route search measures it (AStarPathfinder.addGapJumps): the gap between the two blocks'
	 * edges along the jump's line, less the body's width (it leaves with its back edge still over the take-off block and
	 * lands with its front edge over the landing block), plus the route search's safety margin. The old rule (centre to
	 * centre less 0.6, plus 0.4) asked a block more of every jump and 1.4 more of a diagonal one: the lab's fresh islands
	 * found the field calling a world unreachable whose 7-block diagonal jump the route search, and the walker, make.
	 * PATHWALKER_GUIDANCE_EDGE_REACH=0 brings the old rule back.
	 */
	static final boolean EDGE_REACH = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_EDGE_REACH"));
	/** PathWalkerConfig.safetyMargin's default: what the route search adds to a gap. */
	static final double EDGE_MARGIN = 0.2;

	/**
	 * The reach a jump to a column (dx, dz) away needs, across blocks centre to centre. Along a line at any angle the two
	 * blocks' edges are across / max(|dx|, |dz|) closer than their centres together.
	 */
	static double reachNeeded(int dx, int dz, double across, double bodyWidth) {
		if (!EDGE_REACH) {
			return across - 0.6 + REACH_MARGIN;
		}
		int cheb = Math.max(Math.abs(dx), Math.abs(dz));
		double gap = cheb == 0 ? 0.0 : across - across / cheb;
		return Math.max(0.0, gap - bodyWidth + EDGE_MARGIN);
	}
	/** A jump up must stay this far under the apex. */
	private static final double APEX_MARGIN = 0.15;
	/** Ticks a take-off costs beyond the flight (setting up, the tick on the ground). */
	private static final double TAKEOFF_TICKS = 1.0;
	/** Ticks for coming to a place beside a hazard: AStarPathfinder.hazardPenalty's 6. PATHWALKER_GUIDANCE_HAZARD_TICKS. */
	private static final double HAZARD_NEAR_TICKS = envDouble("PATHWALKER_GUIDANCE_HAZARD_TICKS", 6.0);
	/** Walking is priced this much slower than the top speed: turns, starts (the cost check: WALK walked 1.50 a block, top 1.37). */
	private static final double WALK_FACTOR = 1.08;
	/** Ladders and vines, blocks a tick up and down. */
	private static final double CLIMB_UP_SPEED = 0.118;
	private static final double CLIMB_DOWN_SPEED = 0.15;
	/** exp/quality: the game's speed across a climbable cell, an axis (LivingEntity.handleOnClimbable clamps it). */
	private static final double CLIMB_ACROSS_SPEED = 0.15;
	/** R8, PATHWALKER_FIELD_SLIPPERY_EDGE (on; 0 off): no way onto slippery ground beside an unsafe fall (Moves.slipperyEdge). */
	static final boolean SLIPPERY_EDGE = !"0".equals(System.getenv("PATHWALKER_FIELD_SLIPPERY_EDGE"));
	/** Ground that keeps more of the speed than this a tick is slippery: ice, packed ice and blue ice keep 0.98 or more, slime 0.8, the rest 0.6. */
	static final float SLIPPERY = 0.9F;

	/** R7, PATHWALKER_FIELD_CORNER_SUPPORT (on; 0 off): a diagonal walking step needs ground beside it (Moves.cornerSupported). */
	static final boolean CORNER_SUPPORT = !"0".equals(System.getenv("PATHWALKER_FIELD_CORNER_SUPPORT"));

	/** exp/quality: PATHWALKER_QUALITY_COSTS=0 prices climbable cells and closed-in places as before (for comparing). */
	static final boolean QUALITY_COSTS = !"0".equals(System.getenv("PATHWALKER_QUALITY_COSTS"));
	/**
	 * NG1: the route search's two jump rules, in the field too (PATHWALKER_GUIDANCE_JUMP_RULES=0 leaves them out): a jump's fall
	 * from its apex within the safe fall, and across a gap no higher than GAP_APEX_FRACTION of the apex.
	 */
	/** Room over the feet's rise and the body a jump up under a ceiling needs (AStarPathfinder.JUMP_UP_HEADROOM). */
	private static final double LOW_CEILING_HEADROOM = 0.05;
	static final boolean JUMP_RULES = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_JUMP_RULES"));
	private static final double GAP_APEX_FRACTION = 0.85;
	/** AStarPathfinder.HIGH_FALL_LIMIT: from this safe fall up, routes plan a block short of it. */
	private static final double HIGH_FALL = 5.0;
	/** Climbing out of water or off a ladder's top: up to this rise, for this many ticks beyond the swim or step (NG1). */
	private static final double CLIMB_OUT = 1.0;
	private static final double CLIMB_OUT_TICKS = 8.0;
	/** Swimming at the surface, blocks a tick. */
	private static final double SWIM_SPEED = 0.2;
	/** How far round a node the corridor's width is measured, in columns. */
	private static final int WIDTH_CAP = 4;
	private static final float UNREACHED = Float.POSITIVE_INFINITY;

	private final int x0, z0, nx, nz;
	private final int[] columnStart;
	private final int[] nodeX, nodeZ;
	private final double[] floor;
	private final boolean[] water, climbable;
	private final float[] ticks;
	private final int[] next;
	private final byte[] kind;
	private final float[] width;
	private final Vec3 goal;
	public final int nodes;
	public final int reached;
	public final int longLinks;
	public final double millis;
	/**
	 * G1f: how far above a floor of the field a place still belongs to it (the safe fall and a step). Higher, it is off the
	 * field: g1e-smoke's caverns-descent stood on a floor the field didn't have, 22 blocks over the spiral's next turn, was
	 * priced as standing on that turn, and spent 6 s jumping about up there before the walker replanned.
	 */
	private final double reach;
	private final MovementProfile profile;

	/** A field from a filled-in builder (FieldExplorer lays its places out the way the band build does). */
	static GuidanceField of(Builder b, double millis) {
		return new GuidanceField(b, millis);
	}

	private GuidanceField(Builder b, double millis) {
		this.x0 = b.x0;
		this.z0 = b.z0;
		this.nx = b.nx;
		this.nz = b.nz;
		this.columnStart = b.columnStart;
		this.nodeX = b.nodeX;
		this.nodeZ = b.nodeZ;
		this.floor = b.floor;
		this.water = b.water;
		this.climbable = b.climbable;
		this.ticks = b.ticks;
		this.next = b.next;
		this.kind = b.kind;
		this.width = b.width;
		this.goal = b.goal;
		this.nodes = b.count;
		int r = 0;
		for (float t : b.ticks) {
			if (t != UNREACHED) {
				r++;
			}
		}
		this.reached = r;
		this.longLinks = b.longLinks;
		this.millis = millis;
		this.reach = b.maxFall + 0.6;
		this.profile = b.profile;
	}

	/**
	 * The field round a route's points (its line, in order) to goal. maxFall is the deepest safe fall (as the route search
	 * has it), minY and maxY the world's build limits.
	 */
	private static final int GOAL_BACK_POINTS = 24;

	public static GuidanceField build(WorldScanner scanner, MovementProfile profile, List<Vec3> route, Vec3 goal, double width,
		double maxFall, int minY, int maxY) {
		long began = System.nanoTime();
		Builder b = new Builder(scanner, profile, maxFall);
		b.region(route, goal, width, minY, maxY);
		b.nodes();
		b.goal = goal;
		IntArrayList goals = b.goalNodes(goal);
		// F4: a route that ends at the edge of the loaded world can have no place of the field within reach of its end. The
		// field then leads to the last of the route's points that has one (the last few are tried). And a field with no
		// goal at all is built unreached: its arrays were left as allocated, every place at 0 ticks with place 0 as its next,
		// which read as a field that had arrived everywhere (f3-far6-tours-rt, 366a64e: six ways of 4001 places in three legs).
		for (int i = route.size() - 2; goals.isEmpty() && i >= 0 && i >= route.size() - 1 - GOAL_BACK_POINTS; i--) {
			goals = b.goalNodes(route.get(i));
			if (!goals.isEmpty()) {
				b.goal = route.get(i);
			}
		}
		b.dijkstra(goals);
		if (!goals.isEmpty()) {
			b.longJumps();
			if (b.longLinks > 0) {
				b.dijkstra(goals);
			}
		}
		b.widths();
		return new GuidanceField(b, (System.nanoTime() - began) / 1.0E6);
	}

	/** The destination the field leads to. */
	public Vec3 goal() {
		return goal;
	}

	/**
	 * Ticks on from (x, y, z): standing (within 0.6 of a floor) between the floors' centres across on that level; higher
	 * (in the air, or on a floor the field doesn't have), the fall to the floor below within a safe fall and its ticks; NaN
	 * outside the field, higher than a safe fall over it, or where it never reached.
	 */
	@Override
	public double ticks(double x, double y, double z) {
		int n = nodeAt(x, y, z);
		if (n < 0 || ticks[n] == UNREACHED) {
			return Double.NaN;
		}
		if (Math.abs(floor[n] - y) > 0.6) {
			return ticks[n] + profile.fallTicks(Math.max(0.0, y - floor[n]));
		}
		double fx = x - 0.5, fz = z - 0.5;
		int i0 = Mth.floor(fx), k0 = Mth.floor(fz);
		double tx = fx - i0, tz = fz - k0;
		float a = levelTicks(i0, k0, floor[n]), b = levelTicks(i0 + 1, k0, floor[n]);
		float c = levelTicks(i0, k0 + 1, floor[n]), d = levelTicks(i0 + 1, k0 + 1, floor[n]);
		if (a == UNREACHED || b == UNREACHED || c == UNREACHED || d == UNREACHED) {
			return ticks[n];
		}
		return (a * (1 - tx) + b * tx) * (1 - tz) + (c * (1 - tx) + d * tx) * tz;
	}

	/** The way on from (x, y, z), as a unit (x, z): toward the next place on the field's way; null where there is none. */
	@Override
	public double[] downhill(double x, double y, double z) {
		int n = nodeAt(x, y, z);
		if (n < 0 || next[n] < 0) {
			return null;
		}
		int m = next[n];
		double dx = nodeX[m] - nodeX[n], dz = nodeZ[m] - nodeZ[n];
		double length = Math.hypot(dx, dz);
		return length < 1.0E-9 ? null : new double[] {dx / length, dz / length};
	}

	@Override
	public double floorBelow(double x, double y, double z) {
		int n = nodeAt(x, y, z);
		return n < 0 ? Double.NaN : floor[n];
	}

	/** How wide the open ground is round (x, y, z), in blocks either side; 0 outside the field. */
	public double width(double x, double y, double z) {
		int n = nodeAt(x, y, z);
		return n < 0 ? 0.0 : width[n];
	}

	/**
	 * The field's way from (x, y, z) to the destination: where the player would stand along it, the move into each, and
	 * the ticks on from each. Empty where the field has no way from here. At most maxPoints places.
	 */
	public Way way(double x, double y, double z, int maxPoints) {
		List<Vec3> points = new ArrayList<>();
		List<MoveType> types = new ArrayList<>();
		List<Float> left = new ArrayList<>();
		int n = nodeAt(x, y, z);
		if (n < 0 || ticks[n] == UNREACHED) {
			return new Way(points, types, left);
		}
		points.add(center(n));
		left.add(ticks[n]);
		int guard = 0;
		while (next[n] >= 0 && guard++ < maxPoints) {
			int m = next[n];
			types.add(moveType(n, m));
			points.add(center(m));
			left.add(ticks[m]);
			n = m;
		}
		if (next[n] >= 0) {
			// F3: the way did not end at the destination within maxPoints places, which no real way needs: it goes round on
			// itself. f2-far6-long-rt (c6acf59), Galatea long 02 at tick 188: 4001 places between two 8.6 blocks apart became
			// the route, the player stood at its end, and the search from there took 249 ticks. No way is the true answer.
			invalidWays.incrementAndGet();
			lastInvalidWay = String.format(java.util.Locale.ROOT, "from %.1f %.1f %.1f: %d places without an end, last %s ticks %.2f, before it %s ticks %.2f",
				x, y, z, points.size(), center(n), ticks[n], points.get(points.size() - 2), left.get(left.size() - 2));
			return new Way(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
		}
		return new Way(points, types, left);
	}

	/** Ways asked for that went round on themselves (F3), and the last one, for the trip log. */
	public static final java.util.concurrent.atomic.AtomicInteger invalidWays = new java.util.concurrent.atomic.AtomicInteger();
	public static volatile String lastInvalidWay;

	/** A way along the field: places to stand, the move into each (one fewer), and the ticks left at each. */
	public record Way(List<Vec3> points, List<MoveType> types, List<Float> ticksLeft) {
		public boolean isEmpty() {
			return points.size() < 2;
		}

		/** The ticks the field gives the whole way. */
		public double ticks() {
			return ticksLeft.isEmpty() ? Double.NaN : ticksLeft.get(0) - ticksLeft.get(ticksLeft.size() - 1);
		}

		public int jumps() {
			int count = 0;
			for (MoveType t : types) {
				if (t.needsJump()) {
					count++;
				}
			}
			return count;
		}

		public double length() {
			double sum = 0.0;
			for (int i = 1; i < points.size(); i++) {
				sum += points.get(i).distanceTo(points.get(i - 1));
			}
			return sum;
		}
	}

	/**
	 * A route priced by the field's own model, section by section: walking at the field's walking pace, each jump its
	 * flight, each drop its fall, swimming and climbing at their speeds. Set beside the field's ticks from the same start, it
	 * says how much sooner the field's way is by the same reckoning: a measure of the route, not of the walking.
	 */
	public static double priceRoute(FollowPath route, MovementProfile profile) {
		double walk = WALK_FACTOR / Math.max(0.05, profile.steadyMovePerTick());
		double sum = 0.0;
		for (int i = 0; i + 1 < route.size(); i++) {
			Vec3 a = route.point(i), b = route.point(i + 1);
			double across = Math.hypot(b.x - a.x, b.z - a.z);
			double rise = b.y - a.y;
			switch (route.segmentType(i)) {
				case JUMP_UP, GAP_JUMP -> sum += profile.airTicks(rise) + TAKEOFF_TICKS;
				case DROP -> sum += Math.max(across * walk, profile.fallTicks(Math.max(0.0, -rise))) + 0.5;
				case SWIM -> sum += Math.hypot(across, rise) / SWIM_SPEED;
				case CLIMB -> sum += Math.abs(rise) / (rise > 0 ? CLIMB_UP_SPEED : CLIMB_DOWN_SPEED) + across * walk;
				default -> sum += Math.hypot(across, Math.min(Math.abs(rise), 0.6)) * walk;
			}
		}
		return sum;
	}

	private MoveType moveType(int n, int m) {
		double rise = floor[m] - floor[n];
		switch (kind[n]) {
			case DROP:
				return MoveType.DROP;
			case CLIMB:
				return MoveType.CLIMB;
			case JUMP: {
				double across = Math.hypot(nodeX[m] - nodeX[n], nodeZ[m] - nodeZ[n]);
				return rise > 0.6 && across < 1.5 ? MoveType.JUMP_UP : MoveType.GAP_JUMP;
			}
			default:
				return water[m] ? MoveType.SWIM : MoveType.WALK;
		}
	}

	private Vec3 center(int n) {
		return new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5);
	}

	/**
	 * The node a player at (x, y, z) stands on: in their column within 0.6 of their feet, or the highest floor below within
	 * a safe fall (reach); -1 where there is none.
	 */
	private int nodeAt(double x, double y, double z) {
		int n = nodeInColumn(Mth.floor(x), Mth.floor(z), y);
		if (n >= 0 && y - floor[n] <= reach && ticks[n] != UNREACHED) {
			return n;
		}
		// Q6 (F024): nothing the field reached under the centre within a safe fall (the centre over a deep drop), but the feet
		// on a ledge in another column the body is over (FieldExplorer.placeAt). Only here, so the planner's costs elsewhere
		// are as before.
		int best = -1;
		double bestD = Double.POSITIVE_INFINITY;
		for (double ox : new double[] {-FieldExplorer.BODY_EDGE, FieldExplorer.BODY_EDGE}) {
			for (double oz : new double[] {-FieldExplorer.BODY_EDGE, FieldExplorer.BODY_EDGE}) {
				int cx = Mth.floor(x + ox), cz = Mth.floor(z + oz);
				if (cx == Mth.floor(x) && cz == Mth.floor(z)) {
					continue;
				}
				int m = nodeInColumn(cx, cz, y);
				if (m >= 0 && y - floor[m] <= 0.6 && ticks[m] != UNREACHED) {
					double d = Math.hypot(cx + 0.5 - x, cz + 0.5 - z);
					if (d < bestD) {
						bestD = d;
						best = m;
					}
				}
			}
		}
		if (best >= 0) {
			return best;
		}
		return n >= 0 && y - floor[n] > reach ? -1 : n;
	}

	/** The highest floor of column (x, z) at or below y + 0.6, or -1. */
	private int nodeInColumn(int x, int z, double y) {
		int i = x - x0, k = z - z0;
		if (i < 0 || k < 0 || i >= nx || k >= nz) {
			return -1;
		}
		int c = i * nz + k;
		int best = -1;
		for (int n = columnStart[c]; n < columnStart[c + 1]; n++) {
			if (floor[n] <= y + 0.6) {
				best = n;
			}
		}
		return best;
	}

	/** Ticks at the floor of column (i, k) on the level of the given floor height (within a step), or UNREACHED. */
	private float levelTicks(int x, int z, double level) {
		int i = x - x0, k = z - z0;
		if (i < 0 || k < 0 || i >= nx || k >= nz) {
			return UNREACHED;
		}
		int c = i * nz + k;
		for (int n = columnStart[c]; n < columnStart[c + 1]; n++) {
			if (Math.abs(floor[n] - level) <= 0.6) {
				return ticks[n];
			}
		}
		return UNREACHED;
	}

	private static double envDouble(String name, double fallback) {
		String value = System.getenv(name);
		if (value == null) {
			return fallback;
		}
		try {
			return Double.parseDouble(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	/**
	 * The moves between places to stand, priced by the movement profile's physics: walking, dropping, climbing and jumping
	 * (see the class comment). Shared by the band built round a route (Builder) and the field explored from the destination
	 * (FieldExplorer, NG1), so the two price every move alike. The nodes are the subclass's: arrays indexed by node, and
	 * levelNode to find the floor on a level in another column.
	 */
	abstract static class Moves {
		final WorldScanner scanner;
		final MovementProfile profile;
		final double maxFall;
		final double height;
		final double walkTicks;
		int[] nodeX, nodeZ;
		double[] floor;
		boolean[] water, climbable;
		/** A hazard (lava, fire, magma...) in a block round the place, at feet height or a block above or below. */
		boolean[] nearHazard;
		/** exp/quality: how closed in the place is at head height (WorldScanner.closedIn), 0 to 1. */
		float[] confine;
		/** exp/quality: ticks added at places where a way failed this trip (NavigationController.avoidAhead); null for none. */
		it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap avoided;
		byte lastKind;
		final RouteVariety variety = RouteVariety.current();

		Moves(WorldScanner scanner, MovementProfile profile, double maxFall) {
			this.scanner = scanner;
			this.profile = profile;
			this.maxFall = maxFall;
			this.height = scanner.playerHeight();
			this.walkTicks = WALK_FACTOR / Math.max(0.05, profile.steadyMovePerTick());
		}

		/** The node in column (x, z) on the level of the given floor height (within 0.6), or -1. */
		abstract int levelNode(int x, int z, double level);

		/**
		 * Ticks added for coming to a place beside a hazard, as the route search adds them (AStarPathfinder.hazardPenalty):
		 * the movement planner keeps a margin from hazards and refuses moves inside it, so a way that hugs lava is a way it
		 * won't walk (g1b-smoke, caverns-up-l6-to-l5: "nothing safe: hazard 114" for 12 ticks on a route made from the field).
		 */
		double hazardTicks(int n) {
			double t = nearHazard[n] ? HAZARD_NEAR_TICKS : 0.0;
			if (avoided != null && !avoided.isEmpty()) {
				t += avoided.get(net.minecraft.core.BlockPos.asLong(nodeX[n], Mth.floor(floor[n] + 0.01), nodeZ[n]));
			}
			return QUALITY_COSTS && confine != null && n < confine.length ? t + WorldScanner.CONFINE_TICKS * confine[n] : t;
		}

		/** Ticks for the move from m to n (two columns or fewer apart), or NaN where there is none; its kind in lastKind. */
		double link(int m, int n) {
			int dx = nodeX[n] - nodeX[m], dz = nodeZ[n] - nodeZ[m];
			int cheb = Math.max(Math.abs(dx), Math.abs(dz));
			double rise = floor[n] - floor[m];
			double across = Math.hypot(dx, dz);
			if (cheb == 0) {
				// Up or down a ladder in its own column.
				if (climbable[m] && climbable[n] && Math.abs(rise) <= 1.01) {
					lastKind = CLIMB;
					return WorldScanner.CLIMB_FACTOR * Math.abs(rise) / (rise > 0 ? CLIMB_UP_SPEED : CLIMB_DOWN_SPEED);
				}
				return Double.NaN;
			}
			if (SLIPPERY_EDGE && slipperyEdge(n)) {
				return Double.NaN;
			}
			if (cheb == 1) {
				if (Math.abs(rise) <= profile.stepHeight + 0.01) {
					if (dx != 0 && dz != 0 && !cornerClear(m, dx, dz, Math.max(floor[m], floor[n]))) {
						return Double.NaN;
					}
					if (CORNER_SUPPORT && dx != 0 && dz != 0 && !cornerSupported(m, dx, dz, Math.min(floor[m], floor[n]))) {
						return Double.NaN;
					}
					lastKind = WALK;
					if (QUALITY_COSTS && (climbable[n] || climbable[m]) && !water[n] && !water[m]) {
						// Half the move in each column: in a climbable one the game holds the body to 0.15 a tick an axis.
						double inVine = (climbable[m] ? 0.5 : 0.0) + (climbable[n] ? 0.5 : 0.0);
						return across * ((1.0 - inVine) * walkTicks + inVine * WorldScanner.CLIMB_FACTOR * Math.max(walkTicks, 1.0 / CLIMB_ACROSS_SPEED));
					}
					if (water[n] || water[m]) {
						return across / SWIM_SPEED;
					}
					// H7: with route variety the trip's own patches of cheaper ground count here as they do in the route search,
					// so the way bends through them and is not the same ruled line every time.
					return across * walkTicks * (variety == null ? 1.0 : variety.walkCostFactor(nodeX[n], nodeZ[n]));
				}
				if (rise < 0.0 && -rise <= maxFall + 0.01) {
					// Off the edge: the body falls through n's column from m's level.
					if (!scanner.clear(nodeX[n], nodeZ[n], floor[n], floor[m] - floor[n] + height)) {
						return Double.NaN;
					}
					if (dx != 0 && dz != 0 && !cornerClear(m, dx, dz, floor[m])) {
						return Double.NaN;
					}
					lastKind = DROP;
					if (QUALITY_COSTS) {
						// A climbable cell in the fall catches it: the game holds a body in one to 0.15 a tick down. Priced as a
						// fall through the open part and a climb down the rest (the route search's way: it never falls past a vine).
						int vines = scanner.climbableCells(nodeX[n], nodeZ[n], floor[n], floor[m]);
						if (vines > 0) {
							double free = Math.max(0.0, -rise - vines);
							return Math.max(across * walkTicks, free > 0.0 ? profile.fallTicks(free) : 0.0) + WorldScanner.CLIMB_FACTOR * vines / CLIMB_DOWN_SPEED + 0.5;
						}
					}
					return Math.max(across * walkTicks, profile.fallTicks(-rise)) + 0.5;
				}
				if ((water[m] || climbable[m]) && !water[n] && !climbable[n] && rise > 0.0 && rise <= CLIMB_OUT + 0.01 && dx * dz == 0) {
					// NG1: out of the water or off the top of a ladder onto ground up to a block higher. A swimmer against a bank
					// is lifted over it (the game's jump out of water), a climber steps off at the top. The lab found both
					// missing: water a block under its banks and ladders ending at the floor were dead ends to the field.
					if (!scanner.fits(nodeX[n], nodeZ[n], floor[n]) || !scanner.clear(nodeX[m], nodeZ[m], floor[m], rise + height)) {
						return Double.NaN;
					}
					lastKind = JUMP;
					return (water[m] ? 1.0 / SWIM_SPEED : walkTicks) + CLIMB_OUT_TICKS;
				}
			}
			double jumped = jump(m, n, dx, dz, rise, across);
			if (Double.isNaN(jumped) && cheb == 1) {
				return lowCeilingJumpUp(m, n, dx, dz, rise);
			}
			return jumped;
		}

		/**
		 * NG1: a jump up onto the next column under a low ceiling. The whole arc doesn't fit, but the game stops the rise when
		 * the head meets the ceiling, and the feet only have to clear the step: room over the take-off for the rise, the body
		 * and a hair (the route search's JUMP_UP_HEADROOM). The lab's tunnels found the field without it: every step up in a
		 * tunnel three high was a dead end to the field, though the route search climbs them. Priced by the jump cut off at
		 * the ceiling.
		 */
		double lowCeilingJumpUp(int m, int n, int dx, int dz, double rise) {
			if (water[m] || climbable[m] || rise <= profile.stepHeight || rise > profile.jumpApex() - APEX_MARGIN) {
				return Double.NaN;
			}
			if (!scanner.clear(nodeX[m], nodeZ[m], floor[m], rise + height + LOW_CEILING_HEADROOM)) {
				return Double.NaN;
			}
			if (dx != 0 && dz != 0 && !cornerClear(m, dx, dz, floor[n])) {
				return Double.NaN;
			}
			double cap = rise + LOW_CEILING_HEADROOM;
			while (cap + 0.25 <= profile.jumpApex() && scanner.clear(nodeX[m], nodeZ[m], floor[m], cap + 0.25 + height)) {
				cap += 0.25;
			}
			int ticks = profile.cappedAirTicks(rise, cap);
			if (ticks < 0) {
				return Double.NaN;
			}
			lastKind = JUMP;
			return ticks + TAKEOFF_TICKS;
		}

		/** A jump from m to n, or NaN: within the apex and the safe fall, within reach of m's run-up, the arc clear. */
		/** Why jump(m, n) is or isn't a move, in words: for the lab's diagnosis of a way the model doesn't have. */
		String explainJump(int m, int n) {
			int dx = nodeX[n] - nodeX[m], dz = nodeZ[n] - nodeZ[m];
			double rise = floor[n] - floor[m], across = Math.hypot(dx, dz);
			if (water[m] || climbable[m]) {
				return "take-off in water or on a ladder";
			}
			if (rise > profile.jumpApex() - APEX_MARGIN) {
				return String.format(java.util.Locale.ROOT, "rise %.2f over the apex %.2f less %.2f", rise, profile.jumpApex(), APEX_MARGIN);
			}
			if (-rise > maxFall + 0.01) {
				return String.format(java.util.Locale.ROOT, "fall %.2f over the safe %.2f", -rise, maxFall);
			}
			if (JUMP_RULES && profile.jumpApex() - rise > jumpFall() + 0.01 && !water[n]) {
				return String.format(java.util.Locale.ROOT, "fall from the apex %.2f over the safe %.2f", profile.jumpApex() - rise, jumpFall());
			}
			if (JUMP_RULES && rise > profile.jumpApex() * GAP_APEX_FRACTION && across > 1.5 && overGap(m, n)) {
				return String.format(java.util.Locale.ROOT, "rise %.2f over a gap, above %.2f of the apex", rise, GAP_APEX_FRACTION);
			}
			int run = runUp(m, dx, dz);
			double startMove = profile.moveAfterRunUp(run);
			double reach = profile.jumpReach(rise, startMove);
			double need = reachNeeded(dx, dz, across, profile.width);
			if (Double.isNaN(reach) || need > reach) {
				return String.format(java.util.Locale.ROOT, "across %.2f: needs reach %.2f, run-up %d blocks gives %.2f", across, need, run, reach);
			}
			if (!arcClear(m, n, dx, dz, rise, across, startMove)) {
				return "arc blocked";
			}
			return String.format(java.util.Locale.ROOT, "a jump: %d ticks, run-up %d, reach %.2f for %.2f", profile.airTicks(rise) + (int) TAKEOFF_TICKS, run, reach, across);
		}

		double jump(int m, int n, int dx, int dz, double rise, double across) {
			if (water[m] || climbable[m] || rise > profile.jumpApex() - APEX_MARGIN || -rise > maxFall + 0.01) {
				return Double.NaN;
			}
			if (SLIPPERY_EDGE && slipperyEdge(n)) {
				return Double.NaN;
			}
			if (!JUMP_RULES) {
				return jumpReachable(m, n, dx, dz, rise, across);
			}
			// A jump falls from the top of its arc: the apex and the drop together must be a safe fall (the route search's
			// jumpFallLimit; the movement planner refuses more). Water takes any fall.
			if (profile.jumpApex() - rise > jumpFall() + 0.01 && !water[n]) {
				return Double.NaN;
			}
			// Across a gap, a landing near the top of the arc has to be hit almost exactly (the route search's GAP_APEX_FRACTION,
			// from misses on the Barn); over steps a short jump only lands lower, so a climbing flight keeps the full height.
			if (rise > profile.jumpApex() * GAP_APEX_FRACTION && across > 1.5 && overGap(m, n)) {
				return Double.NaN;
			}
			return jumpReachable(m, n, dx, dz, rise, across);
		}

		/** The deepest a jump may fall from its apex: the safe fall the route search allows (maxFall was set a block under it). */
		double jumpFall() {
			return maxFall >= HIGH_FALL - 1.0 ? maxFall + 1.0 : maxFall;
		}

		/**
		 * Whether the line from m to n passes over a column with no floor between a block under the lower end and the higher
		 * end: a jump that falls short there falls.
		 */
		boolean overGap(int m, int n) {
			int dx = nodeX[n] - nodeX[m], dz = nodeZ[n] - nodeZ[m];
			double across = Math.hypot(dx, dz);
			double lo = Math.min(floor[m], floor[n]) - 1.0, hi = Math.max(floor[m], floor[n]);
			for (double a = 0.75; a < across - 0.5; a += 0.5) {
				int cx = Mth.floor(nodeX[m] + 0.5 + dx / across * a), cz = Mth.floor(nodeZ[m] + 0.5 + dz / across * a);
				if (cx == nodeX[m] && cz == nodeZ[m] || cx == nodeX[n] && cz == nodeZ[n]) {
					continue;
				}
				boolean any = false;
				for (int y = Mth.floor(lo); y <= Mth.floor(hi) + 1 && !any; y++) {
					double h = scanner.standHeight(cx, y, cz);
					any = !Double.isNaN(h) && h >= lo - 0.01 && h <= hi + 0.01;
				}
				if (!any) {
					return true;
				}
			}
			return false;
		}

		private double jumpReachable(int m, int n, int dx, int dz, double rise, double across) {
			double startMove = profile.moveAfterRunUp(runUp(m, dx, dz));
			double reach = fieldReach(rise, startMove);
			if (Double.isNaN(reach) || reachNeeded(dx, dz, across, profile.width) > reach) {
				return Double.NaN;
			}
			if (!arcClear(m, n, dx, dz, rise, across, startMove)) {
				return Double.NaN;
			}
			lastKind = JUMP;
			return jumpTicks(rise, across, reach);
		}

		/**
		 * A jump's price: the flight, the take-off, and under EDGE_REACH the ground the flight doesn't cover between the two
		 * blocks' centres, run (to the take-off block's edge, on from where it lands). Without it a jump spanning more than it
		 * flies was free ground, and hopping across open ground came out faster than running.
		 */
		double jumpTicks(double rise, double across, double reach) {
			double ground = EDGE_REACH ? Math.max(0.0, across - reach) * walkTicks : 0.0;
			return profile.airTicks(rise) + TAKEOFF_TICKS + ground;
		}

		/** Blocks of level ground straight behind m, away from (dx, dz), up to 4: the run-up a jump from m can have. */
		int runUp(int m, int dx, int dz) {
			double length = Math.hypot(dx, dz);
			int sx = (int) Math.round(-dx / length), sz = (int) Math.round(-dz / length);
			int blocks = 0;
			for (int step = 1; step <= 4; step++) {
				if (levelNode(nodeX[m] + sx * step, nodeZ[m] + sz * step, floor[m]) < 0) {
					break;
				}
				blocks = step;
			}
			return blocks;
		}

		/**
		 * Whether a jump's arc from m to n meets no block: sampled every half block along its line, the body from the arc's
		 * lowest to its highest over each half block, in the column under the sample (the body's width is left to the
		 * trajectory search, which plays the exact physics).
		 */
		/**
		 * P7: the reach a jump counts on. The game moves a body down before across, so the landing tick's sideways travel
		 * comes after it has passed the landing's top: the body must be over the landing block when that tick begins. The
		 * profile's jumpReach counts that tick; under LANDING_TICK it is taken off (the flight check: level jumps at the
		 * reach rule's limit came down a tick short).
		 */
		double fieldReach(double rise, double startMove) {
			double reach = profile.jumpReach(rise, startMove);
			if (!LANDING_TICK || Double.isNaN(reach)) {
				return reach;
			}
			double last = profile.landingMove(rise, startMove);
			return Double.isNaN(last) ? reach : reach - last;
		}

		boolean arcClear(int m, int n, int dx, int dz, double rise, double across, double startMove) {
			double ux = dx / across, uz = dz / across;
			double fromX = nodeX[m] + 0.5, fromZ = nodeZ[m] + 0.5;
			// Straight up first: a jump up needs the room over the take-off.
			if (!scanner.clear(nodeX[m], nodeZ[m], floor[m], Math.min(profile.jumpApex(), Math.max(rise, 0.0) + 0.5) + height)) {
				return false;
			}
			// NG1: measured from where the body takes off. Under EDGE_REACH a jump that carries less than the distance between the
			// blocks' centres leaves from further along, up to its back edge over the take-off block's edge, and may come down
			// short of the landing block's centre; from the centre the arc came down before the samples ended and read as blocked.
			double start = 0.0;
			if (EDGE_REACH) {
				double reach = fieldReach(rise, startMove);
				int cheb = Math.max(Math.abs(dx), Math.abs(dz));
				double lastTakeOff = 0.5 * across / cheb + profile.width / 2.0 - EDGE_MARGIN;
				if (!Double.isNaN(reach)) {
					start = Math.min(Math.max(0.0, across - reach), Math.max(0.0, lastTakeOff));
				}
			}
			for (double a = 0.0; start + a < across - 0.25; a += 0.5) {
				double b = Math.min(across - start, a + 0.5);
				double[] band = profile.arcHeightBetween(a, b, startMove, Math.min(0.0, rise));
				if (band == null) {
					if (EDGE_REACH && a > 0.0) {
						// Down short of the landing block's centre, on it: the reach rule allowed for that.
						break;
					}
					return false;
				}
				double mid = start + (a + b) / 2.0;
				int cx = Mth.floor(fromX + ux * mid), cz = Mth.floor(fromZ + uz * mid);
				// P7: the arc's own low everywhere but over the landing block. Raised to the landing's height on every sample,
				// a jump up never looked below that: the steps of a staircase a +4 jump crosses went unseen (the flight check:
				// multilevel and stairs ways with jumps that stop against the third step; ng1-islands, Spider's Den, 24 replans).
				boolean overLanding = cx == nodeX[n] && cz == nodeZ[n];
				double low = ARC_LOW && !overLanding ? band[0] : Math.max(band[0], rise);
				if (!scanner.clear(cx, cz, floor[m] + low, Math.max(0.0, band[1] - low) + height)) {
					return false;
				}
				if (ARC_LOW) {
					// The body's leading edge is half its width ahead of the line: the column there meets the arc first.
					double front = mid + profile.width / 2.0 * (Math.abs(ux) + Math.abs(uz));
					int fx = Mth.floor(fromX + ux * front), fz = Mth.floor(fromZ + uz * front);
					boolean frontLanding = fx == nodeX[n] && fz == nodeZ[n];
					double frontLow = frontLanding ? Math.max(band[0], rise) : band[0];
					if ((fx != cx || fz != cz) && start + b < across && !scanner.clear(fx, fz, floor[m] + frontLow, Math.max(0.0, band[1] - frontLow) + height)) {
						return false;
					}
				}
			}
			return (!LANDING_ENTRY || rise <= profile.stepHeight || entersLanding(m, n, ux, uz, rise, start, startMove))
				&& (!FALL_COLUMN || rise >= -profile.stepHeight || fallsInto(m, n, ux, uz, rise, start, startMove));
		}

		/**
		 * A jump down meets the landing block's column high above the landing and falls the rest of the way inside it, a part of
		 * the flight the samples above never look at (they stop at the landing column, the arc still near take-off height). The
		 * column has to be open from where the body comes into it down to the landing. Without this a landing on a lower floor
		 * under a roof was reached through the roof: SkyBlockLab's Dwarven Mines, 2026-12-12, king to forge, a 34-block jump
		 * into the Forge through the 12 blocks of rock over it, and 9 s of hopping on that rock before a new route.
		 */
		boolean fallsInto(int m, int n, double ux, double uz, double rise, double start, double startMove) {
			double half = profile.width / 2.0;
			double fromX = nodeX[m] + 0.5, fromZ = nodeZ[m] + 0.5;
			double tx = enters(fromX, ux, nodeX[n], half), tz = enters(fromZ, uz, nodeZ[n], half);
			if (Double.isNaN(tx) || Double.isNaN(tz)) {
				return false;
			}
			double e = Math.max(0.0, Math.max(tx, tz) - start);
			double at = profile.arcHeightAt(e, startMove);
			if (at <= rise + 1.0E-3) {
				return true;
			}
			return scanner.clear(nodeX[n], nodeZ[n], floor[n], at - rise + height);
		}

		/**
		 * exp/adaptive, LANDING_ENTRY: a jump up meets the landing block's column before it is over its top. The samples
		 * above look over the landing column only above the landing's height (where the body comes down), so a body that
		 * reaches that column lower went unseen. Where it meets it: from above the top, fine. Lower, against a block in its
		 * way (the landing block or the wall under it), it is stopped at that face and goes on only straight up: fine if the
		 * arc still rises over the top from there. Lower, with nothing in its way, it goes in under the landing (an upper
		 * level's floor seen from below) and can't come up through it (the flight check: multilevel jumps of +4 that came
		 * down under the floor they aimed for, and whose bans only moved the jump a block along, round after round).
		 */
		boolean entersLanding(int m, int n, double ux, double uz, double rise, double start, double startMove) {
			double half = profile.width / 2.0;
			double fromX = nodeX[m] + 0.5, fromZ = nodeZ[m] + 0.5;
			double tx = enters(fromX, ux, nodeX[n], half), tz = enters(fromZ, uz, nodeZ[n], half);
			if (Double.isNaN(tx) || Double.isNaN(tz)) {
				return false;
			}
			double e = Math.max(0.0, Math.max(tx, tz) - start);
			double at = profile.arcHeightAt(e, startMove);
			if (at >= rise - 1.0E-3) {
				return true;
			}
			boolean face = !scanner.clear(nodeX[n], nodeZ[n], floor[m] + Math.max(0.0, at), height);
			return face && profile.arcPeakFrom(e, startMove) >= rise + 1.0E-3;
		}

		/** Along a line from c at u a block, where a box half wide first overlaps block column b: -inf if from the start, NaN never. */
		private static double enters(double c, double u, int b, double half) {
			if (Math.abs(u) < 1.0E-9) {
				return c > b - half && c < b + 1 + half ? Double.NEGATIVE_INFINITY : Double.NaN;
			}
			double t = u > 0.0 ? (b - half - c) / u : (b + 1 + half - c) / u;
			return t;
		}

		/**
		 * R8: whether n stands on slippery ground (ice: the game keeps 98% of the speed a tick there, against 60% on
		 * ordinary ground, so the body cannot stop or turn in a block) beside a column that is open to a fall past a safe
		 * one. No way walks onto such a place or lands a jump on it. v-random-try and f-random-try, the Park, random leg 4:
		 * a diagonal ledge of ice over the void; the walker slid off its second block and fell out of the world. No planner
		 * here took ice into account before.
		 */
		boolean slipperyEdge(int n) {
			if (water[n] || climbable[n]) {
				return false;
			}
			int x = nodeX[n], z = nodeZ[n];
			double y = floor[n];
			WorldScanner.Cell under = scanner.cell(x, (int) Math.floor(y - 0.01), z);
			if (!under.loaded() || under.empty() || under.friction() <= SLIPPERY) {
				return false;
			}
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if ((dx != 0 || dz != 0) && scanner.fits(x + dx, z + dz, y) && !standsWithin(x + dx, z + dz, y)) {
						return true;
					}
				}
			}
			return false;
		}

		/**
		 * R7: whether either of the two columns beside a diagonal step from m has somewhere to stand within a safe fall of
		 * this height. Two blocks that touch only at a corner, with nothing under either side, are a beam 0.4 wide where
		 * they meet: half a block off the line the body is over neither (the Park, random leg 4: over the void). Such a
		 * step is left to the jump links, which fly it.
		 */
		boolean cornerSupported(int m, int dx, int dz, double y) {
			return standsWithin(nodeX[m] + dx, nodeZ[m], y) || standsWithin(nodeX[m], nodeZ[m] + dz, y);
		}

		private boolean standsWithin(int x, int z, double y) {
			int top = (int) Math.floor(y) + 1, bottom = (int) Math.floor(y - maxFall);
			for (int by = top; by >= bottom; by--) {
				if (!Double.isNaN(scanner.standHeight(x, by, z))) {
					return true;
				}
			}
			return false;
		}

		/** Whether the two columns beside a diagonal step from m let the body by at this height. */
		boolean cornerClear(int m, int dx, int dz, double y) {
			return scanner.fits(nodeX[m] + dx, nodeZ[m], y) || scanner.fits(nodeX[m], nodeZ[m] + dz, y);
		}

	}

	/** Everything the band build needs, confined to the thread that builds. */
	static final class Builder extends Moves {
		int x0, z0, nx, nz, minY, maxY;
		/** Per column, up to BANDS level bands [lo, hi] of feet block heights. */
		static final int BANDS = 4;
		int[] bandCount;
		int[] bandLo;
		int[] bandHi;
		int[] columnStart;
		int count;
		float[] ticks;
		int[] next;
		byte[] kind;
		float[] width;
		Vec3 goal;
		int longLinks;
		/** Long jumps found, as forward links from a take-off: per landing node, its take-offs and their costs. */
		IntArrayList[] longFrom;
		it.unimi.dsi.fastutil.floats.FloatArrayList[] longCost;

		Builder(WorldScanner scanner, MovementProfile profile, double maxFall) {
			super(scanner, profile, maxFall);
		}

		void region(List<Vec3> route, Vec3 goal, double w, int minY, int maxY) {
			this.minY = minY;
			this.maxY = maxY;
			double minX = goal.x, maxX = goal.x, minZ = goal.z, maxZ = goal.z;
			for (Vec3 p : route) {
				minX = Math.min(minX, p.x);
				maxX = Math.max(maxX, p.x);
				minZ = Math.min(minZ, p.z);
				maxZ = Math.max(maxZ, p.z);
			}
			int margin = Mth.ceil(w) + 2;
			x0 = Mth.floor(minX) - margin;
			z0 = Mth.floor(minZ) - margin;
			nx = Mth.floor(maxX) + margin - x0 + 1;
			nz = Mth.floor(maxZ) + margin - z0 + 1;
			bandCount = new int[nx * nz];
			bandLo = new int[nx * nz * BANDS];
			bandHi = new int[nx * nz * BANDS];
			List<Vec3> line = new ArrayList<>(route);
			if (line.isEmpty() || line.get(line.size() - 1).distanceToSqr(goal) > 1.0E-6) {
				line.add(goal);
			}
			if (line.size() == 1) {
				line.add(goal);
			}
			for (int s = 0; s + 1 < line.size(); s++) {
				Vec3 a = line.get(s), b = line.get(s + 1);
				int lo = Mth.floor(Math.min(a.y, b.y)) - DOWN, hi = Mth.floor(Math.max(a.y, b.y)) + UP;
				int i1 = Mth.floor(Math.min(a.x, b.x) - w) - x0, i2 = Mth.floor(Math.max(a.x, b.x) + w) - x0;
				int k1 = Mth.floor(Math.min(a.z, b.z) - w) - z0, k2 = Mth.floor(Math.max(a.z, b.z) + w) - z0;
				for (int i = Math.max(0, i1); i <= Math.min(nx - 1, i2); i++) {
					for (int k = Math.max(0, k1); k <= Math.min(nz - 1, k2); k++) {
						if (segmentDistance(x0 + i + 0.5, z0 + k + 0.5, a, b) <= w) {
							addBand(i * nz + k, Math.max(minY, lo), Math.min(maxY - 2, hi));
						}
					}
				}
			}
		}

		private static double segmentDistance(double x, double z, Vec3 a, Vec3 b) {
			double dx = b.x - a.x, dz = b.z - a.z;
			double length2 = dx * dx + dz * dz;
			double t = length2 < 1.0E-9 ? 0.0 : Mth.clamp(((x - a.x) * dx + (z - a.z) * dz) / length2, 0.0, 1.0);
			return Math.hypot(x - (a.x + t * dx), z - (a.z + t * dz));
		}

		private void addBand(int c, int lo, int hi) {
			if (lo > hi) {
				return;
			}
			int base = c * BANDS;
			for (int n = 0; n < bandCount[c]; n++) {
				if (lo <= bandHi[base + n] + 1 && hi >= bandLo[base + n] - 1) {
					bandLo[base + n] = Math.min(bandLo[base + n], lo);
					bandHi[base + n] = Math.max(bandHi[base + n], hi);
					// A widened band may now touch another: merge them.
					for (int m = 0; m < bandCount[c]; m++) {
						if (m != n && bandLo[base + n] <= bandHi[base + m] + 1 && bandHi[base + n] >= bandLo[base + m] - 1) {
							bandLo[base + n] = Math.min(bandLo[base + n], bandLo[base + m]);
							bandHi[base + n] = Math.max(bandHi[base + n], bandHi[base + m]);
							bandLo[base + m] = bandLo[base + bandCount[c] - 1];
							bandHi[base + m] = bandHi[base + bandCount[c] - 1];
							bandCount[c]--;
							break;
						}
					}
					return;
				}
			}
			if (bandCount[c] < BANDS) {
				bandLo[base + bandCount[c]] = lo;
				bandHi[base + bandCount[c]] = hi;
				bandCount[c]++;
			} else {
				// Too many levels: widen the nearest band to take this one in.
				int nearest = 0;
				for (int n = 1; n < BANDS; n++) {
					if (Math.abs(bandLo[base + n] - lo) < Math.abs(bandLo[base + nearest] - lo)) {
						nearest = n;
					}
				}
				bandLo[base + nearest] = Math.min(bandLo[base + nearest], lo);
				bandHi[base + nearest] = Math.max(bandHi[base + nearest], hi);
			}
		}

		void nodes() {
			IntArrayList xs = new IntArrayList(), zs = new IntArrayList();
			it.unimi.dsi.fastutil.doubles.DoubleArrayList floors = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
			it.unimi.dsi.fastutil.booleans.BooleanArrayList wet = new it.unimi.dsi.fastutil.booleans.BooleanArrayList();
			it.unimi.dsi.fastutil.booleans.BooleanArrayList ladder = new it.unimi.dsi.fastutil.booleans.BooleanArrayList();
			it.unimi.dsi.fastutil.booleans.BooleanArrayList hazards = new it.unimi.dsi.fastutil.booleans.BooleanArrayList();
			it.unimi.dsi.fastutil.floats.FloatArrayList closedIn = new it.unimi.dsi.fastutil.floats.FloatArrayList();
			columnStart = new int[nx * nz + 1];
			for (int c = 0; c < nx * nz; c++) {
				columnStart[c] = xs.size();
				int bands = bandCount[c];
				if (bands == 0) {
					continue;
				}
				int x = x0 + c / nz, z = z0 + c % nz;
				if (!scanner.isLoaded(x, z)) {
					continue;
				}
				// Bands in rising order, so each column's floors come out lowest first.
				int base = c * BANDS;
				int[] order = new int[bands];
				for (int n = 0; n < bands; n++) {
					order[n] = n;
				}
				for (int a = 1; a < bands; a++) {
					for (int b2 = a; b2 > 0 && bandLo[base + order[b2]] < bandLo[base + order[b2 - 1]]; b2--) {
						int t = order[b2];
						order[b2] = order[b2 - 1];
						order[b2 - 1] = t;
					}
				}
				double last = Double.NEGATIVE_INFINITY;
				for (int n = 0; n < bands; n++) {
					for (int y = bandLo[base + order[n]]; y <= bandHi[base + order[n]]; y++) {
						double h = scanner.standHeight(x, y, z);
						if (Double.isNaN(h) || h <= last + 0.01 || !scanner.fits(x, z, h)) {
							continue;
						}
						WorldScanner.Cell here = scanner.cell(x, y, z);
						xs.add(x);
						zs.add(z);
						floors.add(h);
						wet.add(here.water());
						ladder.add(here.climbable());
						hazards.add(scanner.hazardNear(x, y, z));
						closedIn.add(QUALITY_COSTS ? scanner.hemmedIn(x, z, h) : 0.0F);
						last = h;
					}
				}
			}
			columnStart[nx * nz] = xs.size();
			count = xs.size();
			nodeX = xs.toIntArray();
			nodeZ = zs.toIntArray();
			floor = floors.toDoubleArray();
			water = wet.toBooleanArray();
			climbable = ladder.toBooleanArray();
			nearHazard = hazards.toBooleanArray();
			confine = closedIn.toFloatArray();
			ticks = new float[count];
			next = new int[count];
			kind = new byte[count];
			width = new float[count];
		}

		IntArrayList goalNodes(Vec3 goal) {
			IntArrayList goals = new IntArrayList();
			int best = -1;
			double bestDistance = 9.0;
			for (int dx = -2; dx <= 2; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					int c = column(Mth.floor(goal.x) + dx, Mth.floor(goal.z) + dz);
					if (c < 0) {
						continue;
					}
					for (int n = columnStart[c]; n < columnStart[c + 1]; n++) {
						double across = Math.hypot(nodeX[n] + 0.5 - goal.x, nodeZ[n] + 0.5 - goal.z);
						double up = Math.abs(floor[n] - goal.y);
						if (across <= 1.0 && up <= 1.0) {
							goals.add(n);
						}
						double d = across * across + up * up;
						if (d < bestDistance) {
							bestDistance = d;
							best = n;
						}
					}
				}
			}
			if (goals.isEmpty() && best >= 0) {
				goals.add(best);
			}
			return goals;
		}

		int column(int x, int z) {
			int i = x - x0, k = z - z0;
			return i < 0 || k < 0 || i >= nx || k >= nz ? -1 : i * nz + k;
		}

		void dijkstra(IntArrayList goals) {
			Arrays.fill(ticks, UNREACHED);
			Arrays.fill(next, -1);
			Arrays.fill(kind, NONE);
			LongHeapPriorityQueue open = new LongHeapPriorityQueue();
			for (int g : goals) {
				ticks[g] = 0.0F;
				open.enqueue(key(0.0F, g));
			}
			while (!open.isEmpty()) {
				long top = open.dequeueLong();
				int n = (int) top;
				float t = Float.intBitsToFloat((int) (top >>> 32));
				if (t > ticks[n]) {
					continue;
				}
				// Every m with a move m -> n: two columns round n, and the long jumps found onto n.
				for (int dx = -2; dx <= 2; dx++) {
					for (int dz = -2; dz <= 2; dz++) {
						int c = column(nodeX[n] + dx, nodeZ[n] + dz);
						if (c < 0) {
							continue;
						}
						for (int m = columnStart[c]; m < columnStart[c + 1]; m++) {
							if (m == n) {
								continue;
							}
							double cost = link(m, n);
							if (!Double.isNaN(cost)) {
								relax(open, m, n, t + (float) (cost + hazardTicks(n)), lastKind);
							}
						}
					}
				}
				if (longFrom != null && longFrom[n] != null) {
					IntArrayList from = longFrom[n];
					for (int j = 0; j < from.size(); j++) {
						relax(open, from.getInt(j), n, t + longCost[n].getFloat(j), JUMP);
					}
				}
			}
		}

		private void relax(LongHeapPriorityQueue open, int m, int n, float t, byte how) {
			if (t < ticks[m]) {
				ticks[m] = t;
				next[m] = n;
				kind[m] = how;
				open.enqueue(key(t, m));
			}
		}

		private static long key(float t, int n) {
			return ((long) Float.floatToIntBits(t) << 32) | (n & 0xFFFFFFFFL);
		}

		/**
		 * Jumps longer than two columns, linked only where one gets there LONG_GAIN ticks sooner than the ways known: for each
		 * take-off m, every floor n within JUMP_REACH whose ticks plus the flight beat m's own by that much.
		 */
		void longJumps() {
			longFrom = new IntArrayList[count];
			longCost = new it.unimi.dsi.fastutil.floats.FloatArrayList[count];
			double apex = profile.jumpApex() - APEX_MARGIN;
			for (int m = 0; m < count; m++) {
				if (water[m] || climbable[m]) {
					continue;
				}
				float own = ticks[m];
				for (int dx = -JUMP_REACH; dx <= JUMP_REACH; dx++) {
					for (int dz = -JUMP_REACH; dz <= JUMP_REACH; dz++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) <= 2 || dx * dx + dz * dz > JUMP_REACH * JUMP_REACH) {
							continue;
						}
						int c = column(nodeX[m] + dx, nodeZ[m] + dz);
						if (c < 0) {
							continue;
						}
						for (int n = columnStart[c]; n < columnStart[c + 1]; n++) {
							double rise = floor[n] - floor[m];
							if (ticks[n] == UNREACHED || rise > apex || -rise > maxFall) {
								continue;
							}
							double flight = profile.airTicks(rise) + TAKEOFF_TICKS;
							if (ticks[n] + flight > own - LONG_GAIN) {
								continue;
							}
							double cost = jump(m, n, dx, dz, rise, Math.hypot(dx, dz));
							if (Double.isNaN(cost)) {
								continue;
							}
							if (longFrom[n] == null) {
								longFrom[n] = new IntArrayList(2);
								longCost[n] = new it.unimi.dsi.fastutil.floats.FloatArrayList(2);
							}
							longFrom[n].add(m);
							longCost[n].add((float) (cost + hazardTicks(n)));
							longLinks++;
						}
					}
				}
			}
		}

		/** Each node's open ground either side: walking steps to the nearest edge of its level, up to WIDTH_CAP. */
		void widths() {
			int[] steps = new int[count];
			Arrays.fill(steps, -1);
			IntArrayList frontier = new IntArrayList();
			for (int n = 0; n < count; n++) {
				int around = 0;
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if ((dx != 0 || dz != 0) && levelNode(nodeX[n] + dx, nodeZ[n] + dz, floor[n]) >= 0) {
							around++;
						}
					}
				}
				if (around < 8) {
					steps[n] = 0;
					frontier.add(n);
				}
			}
			for (int d = 1; d <= WIDTH_CAP && !frontier.isEmpty(); d++) {
				IntArrayList further = new IntArrayList();
				for (int j = 0; j < frontier.size(); j++) {
					int n = frontier.getInt(j);
					for (int dx = -1; dx <= 1; dx++) {
						for (int dz = -1; dz <= 1; dz++) {
							int m = levelNode(nodeX[n] + dx, nodeZ[n] + dz, floor[n]);
							if (m >= 0 && steps[m] < 0) {
								steps[m] = d;
								further.add(m);
							}
						}
					}
				}
				frontier = further;
			}
			for (int n = 0; n < count; n++) {
				width[n] = 0.5F + (steps[n] < 0 ? WIDTH_CAP : steps[n]);
			}
		}

		@Override
		int levelNode(int x, int z, double level) {
			int c = column(x, z);
			if (c < 0) {
				return -1;
			}
			for (int n = columnStart[c]; n < columnStart[c + 1]; n++) {
				if (Math.abs(floor[n] - level) <= 0.6) {
					return n;
				}
			}
			return -1;
		}
	}
}
