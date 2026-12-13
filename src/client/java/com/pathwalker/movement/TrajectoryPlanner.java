package com.pathwalker.movement;

import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.MoveType;
import com.pathwalker.navigation.WorldScanner;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Experiment E13 (PATHWALKER_TRAJECTORY=1): the route search picks the line, and this picks how to travel along it.
 * <p>
 * The route search plans over blocks, with each move priced as fixed ticks, and the movement planner (MovementOptimizer)
 * then follows that route's moves tick by tick: a jump where the route says jump, a run where it says walk. Measured against
 * the reference solver, the route's line was within 2.4% of the fastest anywhere, but the walking along it lost 5.6%
 * (tours) and 11.3% (islands), much of it in jumps the route planned that the line didn't need, such as a staircase climbed
 * one full flight per step.
 * <p>
 * This searches, ahead of the player and off the game thread, for the fastest way along the route's corridor (1.5 blocks
 * either side of its line) to a point on the route about LOOK_AHEAD blocks on. It is the reference solver's Hybrid A*, made
 * playable: a move is one heading and one set of keys for PRIMITIVE_TICKS ticks, but the view turns toward the heading
 * through the same damped camera the movement planner steers with (CameraController), and the keys are the nearest of the
 * eight directions to the heading from where the view points, as the movement planner chooses them. So every planned tick
 * is the controls the player will really press, and PhysicsSimulator predicts their result exactly in all but a handful of
 * ticks in many thousands.
 * <p>
 * The plan is played open-loop while each tick's state matches the predicted one. The next search starts from the plan's
 * predicted state LEAD_TICKS ahead and, if it finishes in time, takes over there. Whenever the player is off the plan, or no
 * search finished in time, the movement planner drives as before. To begin, the player runs BRIDGE_TICKS toward the route
 * ahead (checked safe in the simulation), and the first search starts from where that run ends.
 * <p>
 * Kept out of water, off ladders and vines, and short of the route's end: those stay the movement planner's.
 */
public final class TrajectoryPlanner {
	/**
	 * On by default since E13rl's adoption (PATHWALKER_TRAJECTORY=0 turns it off, which is the n8 baseline's walking). The
	 * adopted settings are this, RUN_IN 2 and the corridor-noview-w2.5-g1.6 estimate, each the default below.
	 */
	public static final boolean ENABLED = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY"));
	/** E13rl's run-in setting, used when PATHWALKER_TRAJECTORY_RUN_IN isn't set (0 turns run-ins off). */
	private static final String RUN_IN = System.getenv("PATHWALKER_TRAJECTORY_RUN_IN") != null ? System.getenv("PATHWALKER_TRAJECTORY_RUN_IN") : "2";
	/** E13rl's estimate, used when PATHWALKER_TRAJECTORY_ESTIMATE isn't set ("line" is the first version's). */
	private static final String ADOPTED_ESTIMATE = "corridor-noview-w2.5-g1.6";
	/** How far along the route each search's goal is, in blocks. */
	private static final double LOOK_AHEAD = envDouble("PATHWALKER_TRAJECTORY_AHEAD", 20.0);
	/** Weight on the estimate: above 1 answers faster, at most that many times the best. */
	private static final double WEIGHT = envDouble("PATHWALKER_TRAJECTORY_WEIGHT", 1.3);
	private static final int MAX_EXPANSIONS = (int) envDouble("PATHWALKER_TRAJECTORY_STATES", 12000);
	/**
	 * PATHWALKER_TRAJECTORY_RUN_IN=1: with no plan playing, and the ground ahead not plain walking (where the run that starts
	 * a plan is refused), the first BRIDGE_TICKS of the movement planner's own chosen plan are played as the run-in instead,
	 * simulated again and checked as a plan's ticks are, and the search starts from where they end. Without it a plan could
	 * only start on plain walking: on the islands (e13p) the movement planner drove 80% of the ticks on drops, gap jumps and
	 * jump-ups, in stretches of up to 577 ticks, because once a search failed there E13 had no way back in until the ground
	 * flattened out (Dwarven tour-07: three searches up a 23-block staircase ran out of states, then none for 240 ticks).
	 */
	private static final boolean MOVEMENT_RUN_IN = "1".equals(RUN_IN) || "2".equals(RUN_IN);
	/**
	 * PATHWALKER_TRAJECTORY_RUN_IN=2: a run-in stops the tick before it would land, and isn't played if that leaves it under
	 * MIN_RUN_IN ticks. Whether to jump again on landing is the decision the movement planner makes late (in e13n it chose
	 * to hold jump 4 ticks before the landing), and a run-in plays its plan from up to 8 ticks before: on Crimson
	 * (e13ri-islands, south town to east city) a run-in played a plan that didn't hold jump onto the landing under a
	 * 3-block jump-up, the player slid on under the overhang, found no way on, and two replans later took a 17 s detour.
	 * Cut there, the search from the run-in's end plans the landing itself, or if it fails the movement planner does.
	 */
	private static final boolean RUN_IN_TO_LANDING = "2".equals(RUN_IN);
	/** The shortest run-in played when it is cut before a landing: one search move. */
	private static final int MIN_RUN_IN = 3;
	/**
	 * A run-in that would stand on the ground with no key held (no move, no jump) for RUN_IN_IDLE ticks or more isn't played
	 * (PATHWALKER_TRAJECTORY_RUN_IN_IDLE=0 plays them): the movement planner drives on, choosing again every tick, until its
	 * plan moves. A run-in plays the movement planner's plan of one tick for 8, and when that plan was to let go the player
	 * stood: on Crimson's 3-block jump up (ad-islands-rt t1146-1152 and t1159-1165) under the ledge, sliding further in, where
	 * the movement planner chose to step back out on its first tick (replay crimson-under-ledge-rt with E13 off); before
	 * the Dwarven tour-07 royal mines stair; 1 such stand on the tours, 4 on the islands.
	 */
	private static final int RUN_IN_IDLE = (int) envDouble("PATHWALKER_TRAJECTORY_RUN_IN_IDLE", 4);
	/**
	 * PATHWALKER_TRAJECTORY_STOPS=K: a search's goal is cut at its K-th waypoint (ledge top or drop foot) once that is
	 * MIN_GOAL_AHEAD along, rather than LOOK_AHEAD whatever lies between. Plans then reach over a few ledges at a time, and
	 * the next search, begun REPLAN_WHEN_LEFT before the end, carries on (and may still fly past that landing). Searches up
	 * 6- to 11-ledge staircases ran out of states with every estimate tried (the estimate can't see what a flight costs);
	 * with 12,000 states they had reached 3 to 4 of the ledges. 0: no cut.
	 */
	private static final int MAX_STOPS = (int) envDouble("PATHWALKER_TRAJECTORY_STOPS", 0);
	/**
	 * PATHWALKER_TRAJECTORY_PASS=K: the window's goal stays LOOK_AHEAD on, but a search may also end at its first state on
	 * the ground that has passed K of the window's waypoints (when it has more than K), weighed by its estimate of the rest
	 * like any state, so it isn't paid for stopping there. STOPS=3, which cut the goal itself at the third ledge, made each
	 * plan stand on that ledge: on the caverns ascent's 1-block steps the plans braked in the air (S held) to land on it,
	 * one jump a step, half e13n's progress (e13r-islands, bd1f2a6).
	 */
	private static final int PASS_STOPS = (int) envDouble("PATHWALKER_TRAJECTORY_PASS", 0);
	/**
	 * PATHWALKER_TRAJECTORY_COMMIT=1: a search's plan to the same goal as the plan playing replaces it only if it gets there
	 * sooner. A search begun 8 ticks into a plan can't always find that plan's own rest again (its 3-tick moves start out
	 * of step with the old plan's, and the weighted search closes cells), and took whatever it found: by the End's last
	 * jump-up 30 searches in a row swapped between two ways of 15.5 and 19 ticks and the player went round on the spot for
	 * 2 s (e13r-islands, end north to south).
	 */
	private static final boolean COMMIT = "1".equals(System.getenv("PATHWALKER_TRAJECTORY_COMMIT"));
	/**
	 * PATHWALKER_TRAJECTORY_OVERRUN=N: the corridor carries on N blocks along the route past the goal, and landing anywhere
	 * past the goal on its level (within 0.6) is reaching it, as standing within GOAL_RADIUS of it is. Without it the corridor
	 * ended at the goal, so a flight carrying on past it left the corridor and was refused, and a plan had to brake to come
	 * down within a block of one point. Of the searches that ran out of states in e13n (tours and islands), 50 of 178 had
	 * passed every waypoint and come within 3 ticks of the goal, most of them with their best state in the air over the
	 * goal, rising from a jump. 0: off.
	 */
	private static final double OVERRUN = envDouble("PATHWALKER_TRAJECTORY_OVERRUN", 0.0);
	/**
	 * PATHWALKER_TRAJECTORY_END_SPEED=w (E15): a plan that ends slow, or moving off the way the route goes on past its goal,
	 * costs w ticks more for each top speed's worth of speed it lacks along the route there (up to 2w, moving backwards).
	 * Without it the end state costs nothing, so a plan brakes in the air to keep off the next step's wall (a scrape costs
	 * COLLISION_COST a tick) and lands stopped at its foot, and the next flight starts from rest: on the Deep Caverns ascent
	 * (e13olc-caverns tick 153 and 162, e13ol2-caverns tick 162) the player pressed back in the air and landed at 0.01-0.12
	 * blocks a tick. Getting back to speed on the ground takes about 2.2 ticks from rest with the God Potion, but a jump from
	 * rest carries far less than one at speed, so w is more than 2.2. Not where the route ends: there stopping is the point.
	 */
	private static final double END_SPEED = envDouble("PATHWALKER_TRAJECTORY_END_SPEED", 0.0);
	/**
	 * PATHWALKER_TRAJECTORY_OVERRUN_LEVELS=1 (with OVERRUN): the overrun's ledges and drops are waypoints too, passed as the
	 * window's own are, and landing past the goal on any level the route has there reaches it, as long as the waypoints passed
	 * put the player on that stretch (the plan's passed points then tell navigation which ledge it ended on). With the goal's
	 * level alone, searches that flew at a goal partway up or down a staircase still ran out of states: on the islands 72 of
	 * e13n's 130 such failures were staircases, the best states hovering within a block of the goal, the steps past it on
	 * other levels (e13o-tours: Galatea tour-04's climb from y 120 to 130 in 9 blocks, Dwarven tour-07).
	 */
	private static final boolean OVERRUN_LEVELS = "1".equals(System.getenv("PATHWALKER_TRAJECTORY_OVERRUN_LEVELS"));
	/**
	 * PATHWALKER_TRAJECTORY_SHORTCUTS=1: standing at the goal (within GOAL_RADIUS, on its level) reaches it whatever waypoints
	 * the way there passed, and the plan's last tick then tells navigation the window's waypoints are all passed (the player
	 * is at the goal, beyond them). Without it a flight across a dip, which never came down to the dip's foot, could not
	 * end a plan: in e13ol2-caverns and e13ols-caverns searches ran out of states with 94 and 95 states standing by the goal
	 * on its level, every one short of a waypoint (req 310: a drop and a ledge back up, crossed in one jump; req 978).
	 */
	private static final boolean SHORTCUTS = "1".equals(System.getenv("PATHWALKER_TRAJECTORY_SHORTCUTS"));
	/**
	 * PATHWALKER_TRAJECTORY_PARTIAL=1: a search that runs out of states plays the best way it found part of the way, to
	 * the state on the ground it expanded nearest the goal by its estimate, rather than nothing. Every tick of it was checked
	 * as safe as a whole plan's are. It has to be PARTIAL_MIN_TICKS long and PARTIAL_MIN_GAIN ticks nearer than the start.
	 */
	private static final boolean PARTIAL = "1".equals(System.getenv("PATHWALKER_TRAJECTORY_PARTIAL"));
	private static final int PARTIAL_MIN_TICKS = 12;
	private static final double PARTIAL_MIN_GAIN = 6.0;
	private static final int THREADS = (int) envDouble("PATHWALKER_TRAJECTORY_THREADS", 4);
	/**
	 * PATHWALKER_TRAJECTORY_ESTIMATE: how the search estimates the ticks left (Variant.parse): "line" (straight to the next
	 * waypoint and on, the first version's), "corridor" (the shortest way inside the corridor), "flightsN" (that, and N
	 * ticks for each flight the ledges left need), any with "-coarse" for coarser cells.
	 */
	private static final Variant PLAYED = Variant.parse(System.getenv("PATHWALKER_TRAJECTORY_ESTIMATE") != null
		? System.getenv("PATHWALKER_TRAJECTORY_ESTIMATE") : ADOPTED_ESTIMATE);
	/**
	 * PATHWALKER_TRAJECTORY_BENCH=v1,v2,... (or ; or + between): every search is solved again with each of these variants, for the log only (the
	 * [trajectory-stats] lines, one per variant, with the same req=), so variants are compared on exactly the same searches.
	 */
	private static final List<Variant> BENCH = Variant.parseList(System.getenv("PATHWALKER_TRAJECTORY_BENCH"));
	private static final AtomicInteger REQUESTS = new AtomicInteger();
	/** Plans found that end at the goal short of some of the window's waypoints (SHORTCUTS), for the log. */
	private static final AtomicInteger shortcuts = new AtomicInteger();
	static final int PRIMITIVE_TICKS = 3;
	private static final int HEADINGS = 16;
	private static final double CELL = 0.5;
	private static final double CORRIDOR_WIDTH = 1.5;
	/**
	 * How far from the route a plan may stray, when something narrower than the usual is wanted (0: the usual). A module that
	 * lays its own route out (the Sand Miner's curve) wants it walked as laid, not cut across.
	 */
	public static volatile double widthNow = 0.0;

	private static double widthFor(Request asked, double usual) {
		double now = widthNow;
		if (now <= 0.0 || now >= usual) {
			return usual;
		}
		// Already off the narrow way (the route moved, a push): the usual width, to get back onto it rather than no plan.
		return corridorDistance(asked.corridor(), asked.start().x, asked.start().z) > 0.75 * now ? usual : now;
	}
	private static final double GOAL_RADIUS = 1.0;
	/** As the movement planner keeps clear of hazards, for the prediction drifting. */
	private static final double HAZARD_MARGIN = 0.3;
	private static final double FORWARD_HAZARD_MARGIN = 0.45;
	/** A goal must be at least this far along the route, or the movement planner drives. */
	private static final double MIN_GOAL_AHEAD = 6.0;
	/** Ticks of running toward the route ahead that start a plan, while the first search runs. */
	private static final int BRIDGE_TICKS = 8;
	/** How far along the route a run that starts a plan needs nothing but walking: its 8 ticks at full speed and some. */
	private static final double BRIDGE_CLEAR_BLOCKS = 9.0;
	/** What a tick against a wall costs a plan, in ticks: such plans are as fast, but a scrape is where predictions drift. */
	private static final double COLLISION_COST = 0.5;
	/**
	 * Q9, PATHWALKER_TRAJECTORY_SLIDE_COST (default 3 ticks a tick; 0 off): what a tick on the ground against a wall costs
	 * a plan when the game counts the bump (not minor by the movement left after the wall: the sprint stops). COLLISION_COST
	 * is charged by the movement wanted, by which nearly every bump is minor, so running along a wall with the keys almost
	 * along it was free: q7-tours, Galatea lake dock to library at -609.3 89 3.8, a plan slid 5 ticks along a wall face
	 * (0.39 to 0.31 blocks a tick, the sprint lost) on open ground a tenth of a block from clear. Plans on the ground made
	 * 66 of the run's 119 runs into something (112 of 244 ticks pressed). In the air nothing changes: a jump up a ledge
	 * presses its face on the way, and charging that made plans brake in the air (END_SPEED's note).
	 */
	private static final double SLIDE_COST = envDouble("PATHWALKER_TRAJECTORY_SLIDE_COST", 3.0);
	/**
	 * H1, PathWalkerConfig.wallDistance with humanWalking (blocks, 0.7; 0 off; PATHWALKER_WALL_KEEP_OFF overrides it for a
	 * test) and PATHWALKER_WALL_NEAR_COST (ticks a tick, default 0.5): a
	 * tick on the ground with a wall closer to the body's side than KEEP_OFF costs a plan up to NEAR_COST, by how much closer
	 * than it need be. The user, 2026-12-11: "a human does not hug the wall". A plan was charged for touching a wall and for
	 * nothing short of that, so the fastest line ran along walls and cut corners with the shoulder on the block: at 3.3.1,
	 * 7% of the ticks moving on the ground were within 0.2 of a wall and 15% within 0.5 (rel-tours-rt, hug.js). Between two
	 * walls the room there is counts: in a passage one block wide the middle costs nothing, and only the side of it does.
	 */
	private static final double KEEP_OFF_SET = envDouble("PATHWALKER_WALL_KEEP_OFF", -1.0);
	/** The setting as the plans being searched read it: set each tick from the config (next). */
	private static volatile double KEEP_OFF = KEEP_OFF_SET >= 0.0 ? KEEP_OFF_SET : 1.0;
	private static final double NEAR_COST = envDouble("PATHWALKER_WALL_NEAR_COST", 1.0);
	/** A block whose top is no higher than this above the feet is a step, not a wall (as MovementController.wallGap). */
	private static final double WALL_ABOVE_FEET = 0.6;
	private static final double BODY_HALF = 0.3;

	/** How much closer to a wall the body is than it need be, 0 (KEEP_OFF away, or as far as the room allows) to 1 (touching). */
	static double wallCloseness(Level level, PhysicsSimulator.State s) {
		final double KEEP_OFF = TrajectoryPlanner.KEEP_OFF;
		net.minecraft.core.BlockPos.MutableBlockPos p = new net.minecraft.core.BlockPos.MutableBlockPos();
		int x0 = Mth.floor(s.x - BODY_HALF + 1.0E-4), x1 = Mth.floor(s.x + BODY_HALF - 1.0E-4);
		int z0 = Mth.floor(s.z - BODY_HALF + 1.0E-4), z1 = Mth.floor(s.z + BODY_HALF - 1.0E-4);
		double none = Double.POSITIVE_INFINITY;
		double xn = s.x - BODY_HALF - x0 < KEEP_OFF && wallIn(level, p, x0 - 1, x0 - 1, z0, z1, s.y) ? s.x - BODY_HALF - x0 : none;
		double xp = x1 + 1 - (s.x + BODY_HALF) < KEEP_OFF && wallIn(level, p, x1 + 1, x1 + 1, z0, z1, s.y) ? x1 + 1 - (s.x + BODY_HALF) : none;
		double zn = s.z - BODY_HALF - z0 < KEEP_OFF && wallIn(level, p, x0, x1, z0 - 1, z0 - 1, s.y) ? s.z - BODY_HALF - z0 : none;
		double zp = z1 + 1 - (s.z + BODY_HALF) < KEEP_OFF && wallIn(level, p, x0, x1, z1 + 1, z1 + 1, s.y) ? z1 + 1 - (s.z + BODY_HALF) : none;
		if (xn == none && xp == none && zn == none && zp == none) {
			return 0.0;
		}
		// The far side of a passage, for the room there is: a wall one column further out, where this side has one near.
		if (xn != none && xp == none && wallIn(level, p, x1 + 1, x1 + 1, z0, z1, s.y)) {
			xp = x1 + 1 - (s.x + BODY_HALF);
		} else if (xp != none && xn == none && wallIn(level, p, x0 - 1, x0 - 1, z0, z1, s.y)) {
			xn = s.x - BODY_HALF - x0;
		}
		if (zn != none && zp == none && wallIn(level, p, x0, x1, z1 + 1, z1 + 1, s.y)) {
			zp = z1 + 1 - (s.z + BODY_HALF);
		} else if (zp != none && zn == none && wallIn(level, p, x0, x1, z0 - 1, z0 - 1, s.y)) {
			zn = s.z - BODY_HALF - z0;
		}
		return Math.max(closerThanNeeded(xn, xp, KEEP_OFF), closerThanNeeded(zn, zp, KEEP_OFF));
	}

	private static double closerThanNeeded(double a, double b, double KEEP_OFF) {
		double gap = Math.min(a, b);
		if (gap >= KEEP_OFF) {
			return 0.0;
		}
		double room = a != Double.POSITIVE_INFINITY && b != Double.POSITIVE_INFINITY ? Math.min(KEEP_OFF, (a + b) / 2.0) : KEEP_OFF;
		return Math.max(0.0, room - gap) / KEEP_OFF;
	}

	/** True where a block in these columns stands above a step at the feet and below the head. */
	private static boolean wallIn(Level level, net.minecraft.core.BlockPos.MutableBlockPos p, int xa, int xb, int za, int zb, double feet) {
		int y1 = Mth.floor(feet + 1.8 - 1.0E-4);
		for (int x = xa; x <= xb; x++) {
			for (int z = za; z <= zb; z++) {
				for (int y = Mth.floor(feet + 1.0E-4); y <= y1; y++) {
					net.minecraft.world.phys.shapes.VoxelShape shape = level.getBlockState(p.set(x, y, z)).getCollisionShape(level, p);
					if (!shape.isEmpty() && y + shape.max(net.minecraft.core.Direction.Axis.Y) > feet + WALL_ABOVE_FEET) {
						return true;
					}
				}
			}
		}
		return false;
	}
	/**
	 * What turning the view costs a plan, in ticks a degree, and changing the keys, in ticks a change: small enough never to
	 * outweigh real speed, enough that a calmer plan wins a tie. Without them, in the air (where the keys do little) every
	 * heading tied and the plans swung the view about at its fastest for nothing: on the tours camera snaps went 0 to 12
	 * and key flip-flops 30 to 68.
	 */
	private static final double TURN_COST = envDouble("PATHWALKER_TRAJECTORY_TURN_COST", 0.004);
	private static final double KEY_CHANGE_COST = 0.1;
	/** The next search starts from the plan's state this many ticks ahead: the time it has to finish. */
	private static final int LEAD_TICKS = 8;
	/** The next search starts once the plan has this few ticks left. */
	private static final int REPLAN_WHEN_LEFT = 22;
	private static final double MATCH_POSITION = 0.02;
	private static final double MATCH_VELOCITY = 0.02;
	private static final double FORWARD_MATCH_POSITION = 0.08;
	private static final double FORWARD_MATCH_VELOCITY = 0.04;
	/** After this many searches in a row fail or come too late, the movement planner drives for COOLDOWN_TICKS. */
	private static final int FAILURES_BEFORE_COOLDOWN = 2;
	private static final int COOLDOWN_TICKS = 30;
	private static final int OFF_PLAN_PAUSE_TICKS = 4;
	/** How near the plan's place the player must be for navigation to take the plan's progress along the route as theirs. */
	private static final double PASSED_MATCH_BLOCKS = 0.1;
	/** Below the lowest point of the route in the corridor by more than this is lost (as the movement planner has it). */
	private static final double BELOW_ROUTE = 2.5;

	private enum Mode { RUN, JUMP, COAST, BRAKE }

	/**
	 * How a search estimates and which cells it closes. field: the corridor's shortest way (CorridorField) as well as the
	 * straight line. flightLoss: ticks added for each flight the ledges left need at the least (0 for none). coarse: cells
	 * with 8 headings, 4 speeds and half as many fall speeds, and no view side. width: the corridor's half-width in blocks
	 * (CORRIDOR_WIDTH unless "-wN"). weight: on the estimate ("-gN"). Written as the estimate's name then modifiers: "flights4-coarse", "corridor-w3-g1.6".
	 */
	private record Variant(String name, boolean field, double flightLoss, int coarse, double width, int land, double weight, int airTicks,
		boolean prune, int vertical, double level) {
		static Variant parse(String text) {
			String name = text == null || text.isBlank() ? "line" : text.trim();
			String[] parts = name.split("-");
			// A name of modifiers alone ("coarse") modifies the line estimate: in the second bench "coarse" was read as an estimate's
			// name and ran as plain line.
			boolean named = parts[0].equals("line") || parts[0].equals("corridor") || parts[0].startsWith("flights");
			String base = named ? parts[0] : "line";
			int coarse = 0;
			int land = 0;
			double weight = WEIGHT;
			int airTicks = PRIMITIVE_TICKS;
			double width = CORRIDOR_WIDTH;
			boolean prune = false;
			int vertical = 0;
			double level = 0.0;
			for (int i = named ? 1 : 0; i < parts.length; i++) {
				if ("coarse".equals(parts[i])) {
					coarse = COARSE_HEADINGS | COARSE_SPEEDS | COARSE_FALLS | COARSE_VIEW;
				} else if ("h8".equals(parts[i])) {
					coarse |= COARSE_HEADINGS;
				} else if ("s4".equals(parts[i])) {
					coarse |= COARSE_SPEEDS;
				} else if ("a2".equals(parts[i])) {
					coarse |= COARSE_FALLS;
				} else if ("noview".equals(parts[i])) {
					coarse |= COARSE_VIEW;
				} else if ("land".equals(parts[i])) {
					land = 1;
				} else if ("land2".equals(parts[i])) {
					land = 2;
				} else if ("prune".equals(parts[i])) {
					prune = true;
				} else if ("v".equals(parts[i])) {
					vertical = 1;
				} else if ("vj".equals(parts[i])) {
					vertical = 2;
				} else if (parts[i].startsWith("lvl")) {
					level = Double.parseDouble(parts[i].substring(3));
				} else if (parts[i].startsWith("air")) {
					airTicks = Integer.parseInt(parts[i].substring(3));
				} else if (parts[i].startsWith("g")) {
					weight = Double.parseDouble(parts[i].substring(1));
				} else if (parts[i].startsWith("w")) {
					width = Double.parseDouble(parts[i].substring(1));
				}
			}
			if (base.startsWith("flights")) {
				double loss = base.length() > "flights".length() ? Double.parseDouble(base.substring("flights".length())) : 6.0;
				return new Variant(name, true, loss, coarse, width, land, weight, airTicks, prune, vertical, level);
			}
			return new Variant(name, "corridor".equals(base), 0.0, coarse, width, land, weight, airTicks, prune, vertical, level);
		}

		static List<Variant> parseList(String text) {
			List<Variant> out = new ArrayList<>();
			if (text != null) {
				for (String part : text.split("[,;+]")) {
					if (!part.isBlank()) {
						out.add(parse(part));
					}
				}
			}
			return out;
		}
	}

	/** The view and the keys, as MovementController holds them: where the view points, how fast it turns, which keys. */
	private static final class Look {
		float yaw;
		float rate;
		int keys;

		void copyFrom(Look other) {
			yaw = other.yaw;
			rate = other.rate;
			keys = other.keys;
		}
	}

	/** A plan: the controls for each tick from startTick on, and the state each leads to (the state before the first is start). */
	private static final class Plan {
		final int startTick;
		final PhysicsSimulator.State start;
		final Look startLook = new Look();
		final List<Controls> controls = new ArrayList<>();
		final List<PhysicsSimulator.State> after = new ArrayList<>();
		final List<Look> looks = new ArrayList<>();
		/** After each tick, the route point of the last waypoint the plan has passed (a ledge's top, a drop's foot), or -1. */
		final List<Integer> passed = new ArrayList<>();
		final String source;
		/** The window's goal, when the plan ends standing on it (a search that found its goal), or null. */
		Vec3 goal;
		/** A search for the same goal found nothing sooner (COMMIT): don't search for it again. */
		boolean settled;
		/** FIELD_GOALS: field ticks gained a tick played (start's minus end's over the plan's ticks), and whether it ends at the target. */
		double fieldGain = Double.NaN;
		boolean fieldAtTarget;

		Plan(int startTick, PhysicsSimulator.State start, Look look, String source) {
			this.startTick = startTick;
			this.start = new PhysicsSimulator.State();
			this.start.copyFrom(start);
			this.startLook.copyFrom(look);
			this.source = source;
		}

		int endTick() {
			return startTick + controls.size();
		}

		PhysicsSimulator.State stateAt(int tick) {
			int i = tick - startTick;
			return i == 0 ? start : after.get(i - 1);
		}

		Look lookAt(int tick) {
			int i = tick - startTick;
			return i == 0 ? startLook : looks.get(i - 1);
		}

		void add(Controls c, PhysicsSimulator.State s, Look look) {
			add(c, s, look, -1);
		}

		void add(Controls c, PhysicsSimulator.State s, Look look, int passedPoint) {
			passed.add(passedPoint);
			controls.add(c);
			PhysicsSimulator.State copy = new PhysicsSimulator.State();
			copy.copyFrom(s);
			after.add(copy);
			Look l = new Look();
			l.copyFrom(look);
			looks.add(l);
		}
	}

	/** What a search was asked: from which planned tick and state, to where, within which corridor. */
	/**
	 * waypoints: the route's points on the way that the player has to pass, in order, for navigation to follow them along it:
	 * the top of each jump up onto a ledge (isLedge) and the foot of each drop (FollowPath.project won't move past either
	 * until the player has been there). remaining[k]: the distance from waypoint k on through the rest to the goal.
	 */
	private record Request(int startTick, PhysicsSimulator.State start, Look look, Vec3 goal, double[] corridor, double lowest, double hazardMargin,
		double safeFall, double topSpeed, double gravity, double verticalDrag, double jumpPower, float maxTurn, double turnSpeed, FollowPath path,
		int[] waypoints, boolean[] isLedge, double[] remaining, double[] rise, CorridorField field, int id, double routeAhead, double width,
		double[] corridorY, int goalPart, int[] overStops, boolean[] overLedge, int firstPoint, TimeField guide, double goalTicks, boolean open) {
		/** The same search in a corridor this wide either side. */
		Request widened(double to) {
			return to == width ? this : new Request(startTick, start, look, goal, corridor, lowest, hazardMargin, safeFall, topSpeed, gravity, verticalDrag, jumpPower,
				maxTurn, turnSpeed, path, waypoints, isLedge, remaining, rise, new CorridorField(corridor, corridorY, goal, to, GOAL_RADIUS, goalPart, OVERRUN_LEVELS), id, routeAhead, to,
				corridorY, goalPart, overStops, overLedge, firstPoint, guide, goalTicks, open);
		}

		/** The window's waypoints, then the overrun's (OVERRUN_LEVELS). */
		int stops() {
			return waypoints.length + overStops.length;
		}

		int stop(int k) {
			return k < waypoints.length ? waypoints[k] : overStops[k - waypoints.length];
		}

		boolean stopIsLedge(int k) {
			return k < waypoints.length ? isLedge[k] : overLedge[k - waypoints.length];
		}

		/** The route index of the corridor point that starts the part of its line nearest (x, z). */
		int nearestSegment(double x, double z) {
			int points = corridor.length / 2;
			int nearest = 0;
			double best = Double.POSITIVE_INFINITY;
			for (int i = 0; i + 1 < points; i++) {
				double ax = corridor[i * 2], az = corridor[i * 2 + 1], bx = corridor[i * 2 + 2], bz = corridor[i * 2 + 3];
				double dx = bx - ax, dz = bz - az;
				double length = dx * dx + dz * dz;
				double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
				double d = Math.hypot(x - (ax + t * dx), z - (az + t * dz));
				if (d < best) {
					best = d;
					nearest = i;
				}
			}
			return firstPoint + nearest;
		}

		/**
		 * How far along the corridor's line (flat blocks from its first point) the place nearest (x, y, z) is. Nearest counts
		 * the height off the line as well as the flat distance, so on a staircase that passes over itself the level the player
		 * is on is the one taken (FIELD_ON).
		 */
		double routeAlong(double x, double y, double z) {
			int points = corridor.length / 2;
			double best = Double.POSITIVE_INFINITY, bestAlong = 0.0, before = 0.0;
			for (int i = 0; i + 1 < points; i++) {
				double ax = corridor[i * 2], az = corridor[i * 2 + 1], bx = corridor[i * 2 + 2], bz = corridor[i * 2 + 3];
				double dx = bx - ax, dz = bz - az;
				double length = dx * dx + dz * dz;
				double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
				double lineY = corridorY[i] + t * (corridorY[i + 1] - corridorY[i]);
				double d = Math.hypot(x - (ax + t * dx), z - (az + t * dz)) + Math.abs(y - lineY);
				double span = Math.sqrt(length);
				if (d < best) {
					best = d;
					bestAlong = before + t * span;
				}
				before += span;
			}
			return bestAlong;
		}

		/**
		 * Whether a state on the ground past the goal stands on the stretch of route its waypoints passed put it on (from the
		 * last one passed to just before the next), on a level that stretch has there (within 0.6): OVERRUN_LEVELS's goal.
		 */
		boolean onLevelPast(PhysicsSimulator.State s, int wp) {
			int points = corridor.length / 2;
			if (goalPart < 0 || goalPart >= points - 1) {
				return false;
			}
			int nearest = -1;
			double best = Double.POSITIVE_INFINITY;
			boolean past = false;
			for (int i = 0; i + 1 < points; i++) {
				double ax = corridor[i * 2], az = corridor[i * 2 + 1], bx = corridor[i * 2 + 2], bz = corridor[i * 2 + 3];
				double dx = bx - ax, dz = bz - az;
				double length = dx * dx + dz * dz;
				double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((s.x - ax) * dx + (s.z - az) * dz) / length, 0.0, 1.0);
				double d = Math.hypot(s.x - (ax + t * dx), s.z - (az + t * dz));
				if (d < best) {
					best = d;
					nearest = i;
					past = i > goalPart || i == goalPart && t > 0.0;
				}
			}
			if (!past) {
				return false;
			}
			int from = wp == 0 ? firstPoint : stop(wp - 1);
			int to = wp < stops() ? stop(wp) - 1 : firstPoint + points - 1;
			int segment = firstPoint + nearest;
			for (int j = Math.max(from, segment); j <= Math.min(to, segment + 1); j++) {
				if (Math.abs(s.y - corridorY[j - firstPoint]) <= 0.6) {
					return true;
				}
			}
			return false;
		}

		/**
		 * Whether a state is past the goal along the corridor's overrun (OVERRUN): its nearest part of the corridor's line is
		 * after the goal's point. Never without an overrun.
		 */
		boolean pastGoal(double x, double z) {
			int points = corridor.length / 2;
			if (goalPart < 0 || goalPart >= points - 1) {
				return false;
			}
			double best = Double.POSITIVE_INFINITY;
			boolean past = false;
			for (int i = 0; i + 1 < points; i++) {
				double ax = corridor[i * 2], az = corridor[i * 2 + 1], bx = corridor[i * 2 + 2], bz = corridor[i * 2 + 3];
				double dx = bx - ax, dz = bz - az;
				double length = dx * dx + dz * dz;
				double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
				double d = Math.hypot(x - (ax + t * dx), z - (az + t * dz));
				if (d < best) {
					best = d;
					past = i > goalPart || i == goalPart && t > 0.0;
				}
			}
			return past;
		}
	}

	/**
	 * PATHWALKER_TRAJECTORY_REPLAY_HOLD=N (replays only, for regression moments): at a replay's start, standing on the ground,
	 * E13 holds the player still for N ticks (no keys, the view as it is) and plans on from there, so E13 drives from the
	 * replay's first tick as it did in the run the moment came from. Without it a replay's first ticks are always the movement
	 * planner's (a bridge needs plain walking ahead, a run-in plays the movement planner's own plan), and a fault E13 makes
	 * from a standing start can't be played again: in the Deep Caverns pit (e13rp-islands, tick 260) the movement planner
	 * jumped straight out, where E13 had restarted an 8-tick plan every tick for 75 s.
	 */
	private static final int REPLAY_HOLD = Math.max(0, (int) envDouble("PATHWALKER_TRAJECTORY_REPLAY_HOLD", 0));

	/**
	 * PATHWALKER_TRAJECTORY_FIELD_GOALS=1 (E16): no goal point to stand on and no waypoints to pass. A plan ends at the first
	 * state on the ground FIELD_HORIZON ticks or more from its start (or at the window's end point, where the route ends or
	 * turns to water or a ladder), and is charged for where it ends by CostToGo: the ticks on from there to a point
	 * FIELD_TARGET blocks along the route, through the corridor, the terrain known. The route is the field's guide, not a
	 * list of places to touch: any way through the corridor that ends nearer in time is better, whatever ledges it skipped.
	 * The end's lack of speed along the way on is charged FIELD_SPEED_TICKS a top speed's worth (getting back to full speed
	 * from rest on the ground takes about 2.2 ticks). A search that runs out of states plays the best end it expanded, as
	 * long as it is nearer than the start. The waypoints are kept only to tell navigation which ones a plan passed.
	 */
	private static final boolean FIELD_GOALS = "1".equals(System.getenv("PATHWALKER_TRAJECTORY_FIELD_GOALS"));
	/**
	 * exp/guidance, PATHWALKER_GUIDANCE=1 (G2): field goals by the guidance field navigation builds for the whole route
	 * (GuidanceField: ticks to the destination over the ground round the route, priced by the moves physics allows) in place
	 * of E16's CostToGo, built for each window to a point FIELD_TARGET along. A plan is charged where it ends by the time from
	 * there to the destination itself, so a plan that leaves the route's line for a better way is charged for what it is
	 * worth, and states anywhere the field reaches are in bounds (not only within the corridor's width of the line). Until
	 * the field for a route is built, the search is E13's own (waypoints).
	 */
	private static final boolean GUIDE = "1".equals(com.pathwalker.Switches.env("PATHWALKER_GUIDANCE"));
	private static final boolean FIELD_MODE = FIELD_GOALS || GUIDE;
	private static volatile TimeField guide;

	/**
	 * GUIDE: the field's ticks to the destination from (x, y, z), or from the floor under it in the air; NaN with no field or
	 * off it. For the tick trace: progress whatever line the player takes (tools/quality.js).
	 */
	public static double guideTicks(double x, double y, double z) {
		TimeField v = guide;
		if (v == null) {
			return Double.NaN;
		}
		double t = v.ticks(x, y, z);
		if (Double.isNaN(t)) {
			double floor = v.floorBelow(x, y, z);
			t = Double.isNaN(floor) ? Double.NaN : v.ticks(x, floor, z);
		}
		return t;
	}

	/** GUIDE: the field the next searches are charged by (null: none yet, E13's own search). */
	public static void useGuide(TimeField field) {
		guide = GUIDE ? field : null;
	}

	public static boolean guided() {
		return GUIDE;
	}

	/**
	 * exp/guidance G3: what the played search saw, for GuidanceRenderer's views. Collected only while a view asks for it
	 * (exportView): the plan chosen (its ticks) and where it lands, the best other ends the search reached (as its moves
	 * went) and how much dearer each was, a sample of the states it threw out and why (REJECT_NAMES), the count of each
	 * reason, and a whole plan that was found but not played (field goals: distrusted, or dropped) with the reason.
	 */
	public record SearchView(int id, String status, String source, List<Vec3> chosen, List<Vec3> landings, List<List<Vec3>> alternatives,
		List<String> alternativeWhy, float[] rejected, int rejectedShown, long[] rejectCounts, List<Vec3> dropped, String droppedWhy) {
		SearchView played(String source, List<Vec3> dropped, String droppedWhy) {
			return new SearchView(id, status, source, chosen, landings, alternatives, alternativeWhy, rejected, rejectedShown, rejectCounts, dropped, droppedWhy);
		}

		SearchView notPlayed(String source, String why) {
			return new SearchView(id, status, source, List.of(), List.of(), alternatives, alternativeWhy, rejected, rejectedShown, rejectCounts, chosen, why);
		}
	}

	public static volatile boolean exportView;
	private static volatile SearchView lastView;
	private static final ThreadLocal<SearchView> BUILT_VIEW = new ThreadLocal<>();
	private static final int VIEW_REJECTS = 600;
	private static final int VIEW_ALTERNATIVES = 5;

	/** The last played search's view (exportView), or null. */
	public static SearchView lastView() {
		return lastView;
	}

	public static void clearView() {
		lastView = null;
	}

	public static String rejectName(int reason) {
		return reason >= 0 && reason < REJECT_NAMES.length ? REJECT_NAMES[reason] : "?";
	}

	private static SearchView takeBuiltView() {
		SearchView view = BUILT_VIEW.get();
		BUILT_VIEW.remove();
		return view;
	}

	/** The view of a search that ended (goal null when it found none), from its open states and its sample of rejects. */
	private static SearchView buildView(Request r, String status, Node goal, Plan plan, java.util.Collection<Node> open, float[] sample, int sampled,
		long[] rejectCounts) {
		List<Vec3> chosen = new ArrayList<>();
		List<Vec3> landings = new ArrayList<>();
		if (plan != null) {
			chosen.add(new Vec3(plan.start.x, plan.start.y, plan.start.z));
			boolean wasGround = plan.start.onGround;
			for (PhysicsSimulator.State s : plan.after) {
				chosen.add(new Vec3(s.x, s.y, s.z));
				if (s.onGround && !wasGround) {
					landings.add(new Vec3(s.x, s.y, s.z));
				}
				wasGround = s.onGround;
			}
		}
		List<Node> ends = new ArrayList<>();
		for (Node n : open) {
			if (n.goal && n != goal) {
				ends.add(n);
			}
		}
		ends.sort((a, b) -> Double.compare(a.f, b.f));
		List<List<Vec3>> alternatives = new ArrayList<>();
		List<String> why = new ArrayList<>();
		List<Vec3> kept = new ArrayList<>();
		if (goal != null) {
			kept.add(new Vec3(goal.s.x, goal.s.y, goal.s.z));
		}
		for (Node end : ends) {
			if (alternatives.size() >= VIEW_ALTERNATIVES) {
				break;
			}
			Vec3 at = new Vec3(end.s.x, end.s.y, end.s.z);
			boolean apart = true;
			for (Vec3 k : kept) {
				apart &= k.distanceTo(at) >= 1.5;
			}
			if (!apart) {
				continue;
			}
			kept.add(at);
			List<Vec3> line = new ArrayList<>();
			for (Node n = end; n != null; n = n.parent) {
				line.add(0, new Vec3(n.s.x, n.s.y, n.s.z));
			}
			alternatives.add(line);
			why.add(goal != null ? String.format(java.util.Locale.ROOT, "+%.1f ticks", end.f - goal.f) : String.format(java.util.Locale.ROOT, "%.1f", end.f));
		}
		return new SearchView(r.id(), status, "", chosen, landings, alternatives, why, sample == null ? new float[0] : java.util.Arrays.copyOf(sample, sampled * 4), sampled,
			rejectCounts.clone(), List.of(), null);
	}

	private static final int FIELD_HORIZON = (int) envDouble("PATHWALKER_TRAJECTORY_FIELD_HORIZON", 30);
	private static final double FIELD_TARGET = envDouble("PATHWALKER_TRAJECTORY_FIELD_TARGET", 40.0);
	/** Ticks a block climbed and fallen, and the speed across in the air, in CostToGo. */
	private static final double FIELD_UP = envDouble("PATHWALKER_TRAJECTORY_FIELD_UP", 0.5);
	private static final double FIELD_DOWN = envDouble("PATHWALKER_TRAJECTORY_FIELD_DOWN", 0.2);
	private static final double FIELD_AIR_SPEED = envDouble("PATHWALKER_TRAJECTORY_FIELD_AIR", 0.45);
	/** The weight on the field's estimate for states that aren't ends (the ends are weighed as they are). */
	private static final double FIELD_WEIGHT = envDouble("PATHWALKER_TRAJECTORY_FIELD_WEIGHT", 1.5);
	/**
	 * GUIDE, PATHWALKER_GUIDANCE_REFINE: after the first end is found, the field search goes on for this many times the
	 * states it took to find it (FIELD_REFINE_MIN to FIELD_REFINE_MAX more) and plays the cheapest end it found. An end
	 * is charged without FIELD_WEIGHT and every other state with it, so without this the first end reached was the one
	 * played: a jump gains ground fastest in its first ticks, so jumps were reached first and played where running the
	 * same 30 ticks went further (g1d-smoke, caverns-descent: 11 jumps against 3, at 0.20-0.30 blocks a tick). 0 turns it
	 * off.
	 */
	private static final double FIELD_REFINE = envDouble("PATHWALKER_GUIDANCE_REFINE", 1.0);
	private static final int FIELD_REFINE_MIN = 48;
	private static final int FIELD_REFINE_MAX = 600;
	private static final AtomicInteger fieldRefined = new AtomicInteger();
	private static final double FIELD_SPEED_TICKS = envDouble("PATHWALKER_TRAJECTORY_FIELD_SPEED_TICKS", 2.2);
	/**
	 * E16c: a waypoint counts as passed, on any tick the plan stands on the ground, once the field puts it this many ticks
	 * further from the target than the player (0: only by the route's own tests, advance and landedOnRoute). Field plans skip
	 * route points: e16b-caverns, northeast to southwest, the player went past a 1-block jump up and on down the route's
	 * drops a few blocks to the side; advance takes waypoints in order and never got past the jump's ledge, landedOnRoute
	 * wanted the player within 0.6 of the route's height and was only asked on the plan's last tick, which no plan reached
	 * (they are replaced after about 22), so navigation kept the player on the jump up for 96 ticks, 36 blocks behind them.
	 */
	private static final double FIELD_PASSED = envDouble("PATHWALKER_TRAJECTORY_FIELD_PASSED", 2.0);
	/** The shortest a search's best end played when it runs out of states, and how much nearer than the start it must be. */
	private static final int FIELD_PARTIAL_TICKS = 9;
	private static final double FIELD_PARTIAL_GAIN = 2.0;
	/** Charged on the straight line's ticks for a state the field has no value for (off its cells). */
	private static final double FIELD_MISSING = 30.0;
	private static final AtomicInteger fieldEnds = new AtomicInteger();
	private static final AtomicInteger fieldTargets = new AtomicInteger();
	private static final AtomicInteger fieldPartials = new AtomicInteger();
	/**
	 * E16f, PATHWALKER_TRAJECTORY_FIELD_TRUST (default 0.3; 0 off): a field search is trusted when it found an end at the
	 * horizon gaining at least this many field ticks a tick played, or at the window's target. Otherwise (out of states,
	 * failed, or an end that barely moves) the window is searched again with the route's waypoints as goals, as E13 does
	 * without field goals, and that plan is played if it found one. e16e-tours, Dwarven tour 03: in windows whose target
	 * was the route's level above a slab ramp, the field still put it 6-8 ticks up the wall from the ramp's foot; the
	 * searches ran out of states (11,000-13,000 states off the field) or ended where they began (4.6 to 3.5 in 30 ticks),
	 * and the player went round the ramp's foot (tour 03 +21.95 s on e13olc). Where the field is wrong, the route isn't.
	 */
	private static final double FIELD_TRUST = envDouble("PATHWALKER_TRAJECTORY_FIELD_TRUST", 0.3);
	private static final AtomicInteger fieldDistrusted = new AtomicInteger();
	/**
	 * E16g, PATHWALKER_TRAJECTORY_FIELD_DROP (default 1; 0 for E16f): when a distrusted field search's window, searched
	 * again with the route's waypoints, gives no plan either, nothing is played and the movement planner drives, as it
	 * does when E13's own search fails. E16f played the field's plan then. e16f-tours, Dwarven tour 07 at 140 159 22: 18
	 * windows in a row ended at the same spot at 0.01-0.08 a tick (field gain 0.00-0.28 a tick played) while the waypoint
	 * search ran out of states (12,000) each time; each plan, nearly played, asked for the next search, so the player
	 * hopped in place (6 hangs of 3.0-3.4 s; the leg 44.55 s against e13olc's 31.60, which handed that stretch to the
	 * movement planner: ticks 3933-4165 and 4179-4274 without a search). Of 107 distrusted searches on the tours, 3 found
	 * a waypoint plan.
	 */
	private static final boolean FIELD_DROP = envDouble("PATHWALKER_TRAJECTORY_FIELD_DROP", 2.0) > 0.0;
	/**
	 * E16h, PATHWALKER_TRAJECTORY_FIELD_DROP=2 (the default; 1 for E16g): only a field plan that gains under FIELD_TRUST
	 * field ticks a tick played is dropped. A partial search (out of states) is distrusted whatever its gain, and E16g
	 * dropped good ones with it: e16g-islands, Crimson south town to east city, from game tick 1031 six partials gaining
	 * 0.39-0.84 a tick were dropped, the plan playing ran on to its end into a corner (2.4 b/s, then back and right held),
	 * and the leg took 84.25 s against E16f's 65.50 (a hang at 1100, two "no way on" replans).
	 */
	private static final boolean FIELD_DROP_LOW_GAIN_ONLY = envDouble("PATHWALKER_TRAJECTORY_FIELD_DROP", 2.0) >= 2.0;
	private static final AtomicInteger fieldDropped = new AtomicInteger();
	/**
	 * E16j, PATHWALKER_TRAJECTORY_FIELD_ON (default 0.5 blocks; 0 off, as E16i): a distrusted field plan that E16h would
	 * play (a partial gaining FIELD_TRUST field ticks a tick) is played only if its end is at least this far along the
	 * route's line from its start (routeAlong, which tells the levels of a staircase that passes over itself apart).
	 * Otherwise nothing is played and the movement planner drives, as E16g did. Its gain is measured by the field, the
	 * thing in doubt. e16i-long, Galatea long 06 at -637 105 -33: on a staircase climbing round over itself, the field put
	 * the stair's foot (-638.7 105 -37.3) 6.5 field ticks from the goal against 12.0 where the player stood, though the
	 * physics search found no way on from there in 12,000 states. Three partials gaining 0.38-0.75 a tick by the field were
	 * played, walked 3.2, 3.3 and 1.3 blocks back along the route and down the stairs, and the movement planner climbed
	 * them again: 48 ticks lost, the leg +2.70 s on n8. On the tours two such partials (Dwarven tour 03 at 468, tour 04
	 * 757706 at 368) went 2.1 and 2.2 blocks back and lost 18 ticks each. The other 30 played in e16h/e16i runs went on
	 * 1.0-15.7 blocks.
	 */
	private static final double FIELD_ON = envDouble("PATHWALKER_TRAJECTORY_FIELD_ON", 0.5);
	private static final AtomicInteger fieldBack = new AtomicInteger();
	/**
	 * E16k, PATHWALKER_TRAJECTORY_FIELD_BACK (default 2 blocks; 0 off, as E16j): a field plan that FIELD_TRUST would trust
	 * is distrusted all the same when its end is more than this far back along the route's line from its start, and is
	 * then searched again with the route's waypoints and played or dropped as any distrusted plan (FIELD_DROP, FIELD_ON).
	 * e16j-tours, Dwarven tour 04 757706 at -125.7 172 -64.7: once E16j had dropped two partials going back, the next
	 * field search found a 30-tick plan gaining 0.40 field ticks a tick (36.1 to 24.2) that turned round and jumped 13 blocks
	 * back along the route onto a floor at -114.3 173 -67.1 off the route's levels. Every search from there ran out of
	 * states (5,276 and 14,850 off the field), so the plan played to its end and the movement planner walked back: the
	 * leg +0.70 on E16i, about 2.5 s lost there. It is the one plan stretch of about 6,900 in e16h-islands, e16i/e16j
	 * tours and long, and the E13 tours, islands and long runs that lost more than 2 blocks along the route.
	 */
	private static final double FIELD_BACK = envDouble("PATHWALKER_TRAJECTORY_FIELD_BACK", 2.0);
	/**
	 * Q8, PATHWALKER_TRAJECTORY_FIELD_CUT (default 6 ticks; 0 off): a field plan is played only as far as it gains. A plan
	 * ends at the first state on the ground at the horizon, wherever the search had got to, and a state can't wait or go back
	 * to a cell it has been in: where the way on wasn't found inside the horizon, the plan passed its best place and went on
	 * somewhere new to fill its ticks. q6-tours, Galatea West Hill to Southwest House: dropping off the hill top the plan
	 * landed on the ledge at -713.3 134 -3.1, a block from the shaft the way goes down (field about 168 ticks), then jumped
	 * 4 blocks north along the ledge to end at -714.55 134 1.28 (171.6); the next plans walked back: 38 ticks lost. Its gain
	 * was counted from its start in the air (194.8) and passed FIELD_TRUST.
	 * <p>
	 * From the earliest tick on the ground whose rest of the plan gains under FIELD_TRUST field ticks a tick (the rule the
	 * whole plan is held to), the plan is cut at the lowest field value it stands on after that, if letting go there keeps
	 * the player on that floor (8 ticks with no key simulated). Tails shorter than this many ticks are left. A plan cut to
	 * under FIELD_CUT_MIN_PLAYED ticks gains nothing from where it starts: its gain is set to 0, and it is distrusted and
	 * dropped as any plan that barely moves (the waypoint search, then the movement planner).
	 */
	private static final int FIELD_CUT = (int) envDouble("PATHWALKER_TRAJECTORY_FIELD_CUT", 6.0);
	/**
	 * Q10, PATHWALKER_TRAJECTORY_FIELD_GAIN_LANDING (on; 0 off): the gain of a plan that starts in the air is counted from
	 * where it first stands, over the ticks from there, when at least FIELD_GAIN_MIN_TICKS are left. A start in the air is
	 * charged by its flight carried on through no walls (AIR_LANDING), which with a wall ahead comes down beyond it: q7-tours,
	 * Galatea southeast meadow to lake dock, starts in the air at 137-158 field ticks where the ground under them had
	 * 205, so plans that came down and went on 8 to 16 blocks (205.5 to 189.3, 182.6 to 161.0) were counted as losing 1.2
	 * to 1.6 field ticks a tick, distrusted, searched again with waypoints for a second (out of states) and dropped: 5 of
	 * the leg's plans, the player left to the movement planner in a wood each time (3.9 s stuck). The other way, a start
	 * charged too much let a plan pass that gained nothing (West Hill, 194.8 in the air over ground at about 168).
	 */
	/**
	 * Q11, PATHWALKER_TRAJECTORY_FIELD_RESEARCH (default 1500 states; 0 for the whole budget): the most states the waypoint
	 * search of a distrusted field plan's window may use. It ran to the whole budget nearly every time and found nothing:
	 * q7-tours 62 such searches, 43.7 s of search (0.7 s each, the trajectory thread busy, so no next plan for that long),
	 * 1 plan found and played, in 304 states; q6-tours 1 of 69, q6-tours-rt 1 of 38, q5-long 0 of 41.
	 */
	private static final int FIELD_RESEARCH = (int) envDouble("PATHWALKER_TRAJECTORY_FIELD_RESEARCH", 1500.0);
	private static final boolean FIELD_GAIN_LANDING = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_FIELD_GAIN_LANDING"));
	private static final int FIELD_GAIN_MIN_TICKS = 6;
	private static final AtomicInteger fieldGainLanding = new AtomicInteger();
	private static final int FIELD_CUT_MIN_PLAYED = 3;
	private static final int FIELD_CUT_COAST = 8;
	private static final AtomicInteger fieldCuts = new AtomicInteger();
	private static final AtomicInteger fieldCutAway = new AtomicInteger();

	/** Q8: how many of the plan's ticks to keep (0: it gains nothing from its start), or -1 for all of them. */
	private static int gainingTicks(Plan plan, TimeField v, PhysicsSimulator sim, double[] out) {
		int n = plan.after.size();
		if (FIELD_CUT <= 0 || n <= FIELD_CUT) {
			return -1;
		}
		PhysicsSimulator.State end = plan.after.get(n - 1);
		double endTicks = v.ticks(end.x, end.y, end.z);
		if (Double.isNaN(endTicks)) {
			return -1;
		}
		// Index -1 is the plan's start; i is the state after tick i + 1.
		int from = Integer.MIN_VALUE;
		for (int i = -1; i < n - FIELD_CUT; i++) {
			PhysicsSimulator.State s = i < 0 ? plan.start : plan.after.get(i);
			if (!s.onGround || s.inWater || s.climbing) {
				continue;
			}
			double here = v.ticks(s.x, s.y, s.z);
			if (!Double.isNaN(here) && here - endTicks < FIELD_TRUST * (n - 1 - i)) {
				from = i;
				break;
			}
		}
		if (from == Integer.MIN_VALUE) {
			return -1;
		}
		// The lowest place stood on from there on that is safe to be left at; the end itself is always allowed.
		boolean[] refused = new boolean[n + 1];
		while (true) {
			int best = n - 1;
			double bestTicks = endTicks;
			for (int i = from; i < n - 1; i++) {
				PhysicsSimulator.State s = i < 0 ? plan.start : plan.after.get(i);
				if (refused[i + 1] || !s.onGround || s.inWater || s.climbing) {
					continue;
				}
				double here = v.ticks(s.x, s.y, s.z);
				if (!Double.isNaN(here) && (here < bestTicks || here == bestTicks && best == n - 1)) {
					best = i;
					bestTicks = here;
				}
			}
			if (best == n - 1) {
				return -1;
			}
			// Let go there: still standing on that floor 8 ticks on?
			PhysicsSimulator.State at = best < 0 ? plan.start : plan.after.get(best);
			PhysicsSimulator.State s = new PhysicsSimulator.State();
			s.copyFrom(at);
			float yaw = best < 0 ? plan.startLook.yaw : plan.looks.get(best).yaw;
			boolean safe = true;
			for (int t = 0; t < FIELD_CUT_COAST && safe; t++) {
				sim.step(s, Controls.idle(yaw));
				safe = s.onGround && !s.inWater && Math.abs(s.y - at.y) <= 0.6;
			}
			if (safe) {
				out[0] = bestTicks;
				out[1] = endTicks;
				return best + 1 < FIELD_CUT_MIN_PLAYED ? 0 : best + 1;
			}
			refused[best + 1] = true;
		}
	}

	/**
	 * R2, PATHWALKER_TRAJECTORY_SPOT_HOP (on; 0 off): a plan is not played into a jump that comes down where it took off
	 * (within SPOT_HOP_ACROSS blocks across and SPOT_HOP_LEVEL up or down): about 20 ticks in the air, with a God Potion,
	 * for no ground. The search makes them to fill its horizon where it found no way on, since a state can't wait, and
	 * one passes the gain rules when the place it comes down on reads better than the place it left though they are the
	 * same floor (the field answers by the column under the body's middle). Judged from the plan's own simulated states,
	 * with nothing of the field or the route in it. Returns the ticks to keep (the plan up to that take-off), or -1.
	 * <p>
	 * And a hop to a place on the same level that walking reaches sooner: a jump is about 20 ticks in the air and the
	 * air gives almost no speed, so one taken slowly keeps the player slow for a second (q19-tours-rt, Galatea southwest
	 * corner to southeast meadow, tick 126: braked from 6.7 b/s and jumped, coming down 1.9 blocks on, 21 ticks; the
	 * moment ledge-jump-galatea: a jump on leaving the water at 2 b/s, 11 ticks behind the walk). Where the landing is
	 * within HOP_ACROSS blocks and on the take-off's level, the walk is simulated from the take-off state, sprinting
	 * straight at the landing: if it stands within HOP_REACHED of the landing HOP_SOONER ticks or more before the jump
	 * comes down, the jump goes nowhere the feet don't, later.
	 */
	private static final double HOP_ACROSS = 6.0;
	private static final double HOP_REACHED = 0.5;
	private static final int HOP_SOONER = 4;
	private static final boolean SPOT_HOP = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_SPOT_HOP"));
	private static final double SPOT_HOP_ACROSS = 1.2;
	/**
	 * R10, PATHWALKER_TRAJECTORY_HOP_BEYOND (on; 0 off): a jump that comes down after the plan's end is judged as well, by
	 * playing it on. f-tours-rt, Galatea 757706 huntaxe shop to west hill, tick 208: a plan of 19 ticks began with a jump
	 * straight up, no keys held, that came down at tick 20 on a perch 0.56 higher and 1.5 blocks on, a second in the air
	 * for a step. R2 never saw it: the landing was one tick past the plan.
	 */
	private static final boolean HOP_BEYOND = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_HOP_BEYOND"));
	private static final int HOP_BEYOND_TICKS = 30;
	private static final double SPOT_HOP_LEVEL = 0.6;
	private static final AtomicInteger spotHops = new AtomicInteger();

	private static int beforeSpotHop(Plan plan, PhysicsSimulator sim) {
		if (!SPOT_HOP) {
			return -1;
		}
		int n = plan.after.size();
		// k counts ticks played: state k is the plan's start (0) or the state after tick k.
		for (int k = 0; k < n; k++) {
			PhysicsSimulator.State from = k == 0 ? plan.start : plan.after.get(k - 1), next = plan.after.get(k);
			if (!from.onGround || from.inWater || from.climbing || next.onGround || next.y - from.y < 0.2) {
				continue;
			}
			boolean judged = false;
			for (int m = k + 1; m < n; m++) {
				PhysicsSimulator.State down = plan.after.get(m);
				if (down.inWater || down.climbing) {
					judged = true;
					break;
				}
				if (down.onGround) {
					judged = true;
					double across = Math.hypot(down.x - from.x, down.z - from.z);
					if (Math.abs(down.y - from.y) < SPOT_HOP_LEVEL && (across < SPOT_HOP_ACROSS || across < HOP_ACROSS && walkedSooner(sim, from, down, m + 1 - k))) {
						return k;
					}
					break;
				}
			}
			if (!judged && HOP_BEYOND) {
				// R10: the jump comes down after the plan's end. Played on with the plan's last keys, the jump key up, to see where.
				PhysicsSimulator.State s = new PhysicsSimulator.State();
				s.copyFrom(plan.after.get(n - 1));
				Controls last = plan.controls.get(n - 1);
				Controls held = new Controls(last.yaw(), last.forward(), last.back(), last.left(), last.right(), false, last.sprint());
				for (int t = 1; t <= HOP_BEYOND_TICKS; t++) {
					sim.step(s, held);
					if (s.inWater || s.climbing) {
						break;
					}
					if (s.onGround) {
						double across = Math.hypot(s.x - from.x, s.z - from.z);
						if (Math.abs(s.y - from.y) < SPOT_HOP_LEVEL && (across < SPOT_HOP_ACROSS || across < HOP_ACROSS && walkedSooner(sim, from, s, n - k + t))) {
							return k;
						}
						break;
					}
				}
			}
		}
		return -1;
	}

	/** R2: sprinting from the take-off state straight at where the jump comes down stands there HOP_SOONER ticks before it does. */
	private static boolean walkedSooner(PhysicsSimulator sim, PhysicsSimulator.State from, PhysicsSimulator.State down, int airTicks) {
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(from);
		for (int t = 1; t <= airTicks - HOP_SOONER; t++) {
			float yaw = (float) Math.toDegrees(Math.atan2(-(down.x - s.x), down.z - s.z));
			sim.step(s, new Controls(yaw, true, false, false, false, false, true));
			if (!s.onGround || s.inWater || Math.abs(s.y - from.y) > SPOT_HOP_LEVEL) {
				return false;
			}
			if (Math.hypot(down.x - s.x, down.z - s.z) < HOP_REACHED) {
				return true;
			}
		}
		return false;
	}

	private record Answer(Request request, Plan plan, String status, int expanded, double millis) {}

	private static ExecutorService searchThread;
	private static ExecutorService workers;

	private Plan plan;
	private Future<Answer> pending;
	/** The tick the pending search takes over at. */
	private int pendingStart;
	/** Ticks the game waited for a search (deterministic benchmarks only). */
	private int waits;
	private FollowPath plannedPath;
	private int failures;
	private int cooldownUntil = Integer.MIN_VALUE;
	private String lastLabel = "";
	/** The replay's hold (REPLAY_HOLD) has been played: once a run. Why it was refused, if it was. */
	private boolean replayHeld;
	private String holdRefusal = "";

	// Counts for the run's summary.
	private int ticksPlayed;
	private int ticksOffered;
	private int bridges;
	/** Plans begun with the movement planner's own ticks (MOVEMENT_RUN_IN). */
	private int runIns;
	/** Searches whose plan reached the same goal no sooner, so the plan playing was kept (COMMIT). */
	private int kept;
	private int searches;
	private int found;
	private int late;
	private int failed;
	/** Of the failed searches, those that ran out of states (the rest found no way within the corridor). */
	private int limited;
	/** Searches that ran out of states and gave a partial plan (PARTIAL). */
	private int partials;
	private int offPlan;
	/** The route point the plan being played had passed after the last tick played, and that tick. */
	private int passedPoint = -1;
	private int passedTick = Integer.MIN_VALUE;
	private double searchMillis;
	private double searchMillisMax;
	/** Every search's time this trip, for the percentiles in the summary. */
	private final List<Double> latencies = new ArrayList<>();
	private long expandedTotal;
	/**
	 * Deadlines and fallbacks, for real-time runs (REALTIME_PLANNING): each search's answer is due on the tick its plan takes
	 * over (pendingStart). spare: ticks to spare for the answers in time; lateBy: ticks past due for the plans that came late
	 * and were thrown away. stale: plans in time that no longer continued the plan playing (it had been left or replaced);
	 * cancelled: searches dropped unanswered (off plan, a new route). A fallback is a stretch of ticks the movement planner
	 * drives after a plan has: counted by what ended the plan (fallbackWhy), each logged as [trajectory-fallback].
	 */
	private final List<Integer> spare = new ArrayList<>();
	private final List<Integer> lateBy = new ArrayList<>();
	private int stale;
	private int cancelled;
	private Request pendingRequest;
	private int pendingAsked;
	/** What the last search came to, or why none was asked: what a plan that ends with no successor ended for. */
	private String lastOutcome = "none";
	private String dropReason = "none";
	private boolean droveLast;
	private int fallbackStart = Integer.MIN_VALUE;
	private int fallbacks;
	private final java.util.Map<String, Integer> fallbackWhy = new java.util.TreeMap<>();

	/**
	 * R5, PATHWALKER_TRAJECTORY_KEEP_ON_SWAP (on; 0 off): a new route (a new field taken up, most often) does not throw
	 * away the plan being played. The plan is a tick-by-tick flight that was checked against the world, whatever guided
	 * it; dropped, the movement planner drove from wherever the body was, in the air or just landed, while a search ran
	 * (r1-regress: goldmine-doubletap-sprint 20 ticks later, caverns-pit-e13 35, commit-hop-caverns 20, at 0.6 to 3 b/s
	 * after the swap). It is kept to the first tick on the ground at least LEAD_TICKS on, or its end, and the next search
	 * starts from there under the new route. The search in hand was for the old route and is dropped.
	 */
	private static final boolean KEEP_ON_SWAP = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_KEEP_ON_SWAP"));
	private int swapsKept;

	/** Plans played on from where the player was when they were a little off them (rebase). */
	private int rebased;

	/**
	 * The plan's states from this tick on, worked out again from where the player really is with the same keys and view; false,
	 * leaving the plan as it was, when they are more than REBASE_MOST off it or the body would touch a hazard on the way.
	 */
	private static boolean rebase(Plan plan, int tick, PhysicsSimulator.State current, PhysicsSimulator simulator, Level level) {
		int i = tick - plan.startTick;
		PhysicsSimulator.State was = plan.stateAt(tick);
		if (Math.abs(current.x - was.x) > REBASE_MOST || Math.abs(current.z - was.z) > REBASE_MOST || Math.abs(current.y - was.y) > 0.02
			|| current.onGround != was.onGround) {
			return false;
		}
		List<PhysicsSimulator.State> states = new ArrayList<>();
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(current);
		for (int j = i; j < plan.controls.size(); j++) {
			double wasX = s.x, wasY = s.y, wasZ = s.z;
			PhysicsSimulator.State next = new PhysicsSimulator.State();
			next.copyFrom(s);
			simulator.step(next, plan.controls.get(j));
			if (sweepTouchesHazard(level, wasX, wasY, wasZ, next)) {
				return false;
			}
			states.add(next);
			s = next;
		}
		plan.stateAt(tick).copyFrom(current);
		for (int j = i; j < plan.controls.size(); j++) {
			plan.after.get(j).copyFrom(states.get(j - i));
		}
		return true;
	}

	private static final double REBASE_MOST = 0.3;

	/**
	 * Whether the body touches a hazard going from (wasX, wasY, wasZ) to s: at the end, half way, and where it is after the
	 * first of its two flat moves (the game moves the larger first, and hurts on each part of the way: s50 was hurt by a cactus
	 * a third of a block from where it was at both ticks, its corner having crossed the cactus's on the way).
	 */
	static boolean sweepTouchesHazard(Level level, double wasX, double wasY, double wasZ, PhysicsSimulator.State s) {
		double y = Math.min(wasY, s.y);
		boolean zFirst = Math.abs(s.z - wasZ) > Math.abs(s.x - wasX);
		// The game moves up or down first, then across: the corner is at the new height (s59: a step up half a block put the
		// head into a cactus on the wall beside it, on the way across).
		return WorldScanner.bodyTouchesHazard(level, s.x, s.y, s.z, 0.0)
			|| WorldScanner.bodyTouchesHazard(level, (wasX + s.x) * 0.5, y, (wasZ + s.z) * 0.5, 0.0)
			|| WorldScanner.bodyTouchesHazard(level, zFirst ? wasX : s.x, y, zFirst ? s.z : wasZ, 0.0)
			|| WorldScanner.bodyTouchesHazard(level, wasX, s.y, wasZ, 0.0)
			|| WorldScanner.bodyTouchesHazard(level, zFirst ? wasX : s.x, s.y, zFirst ? s.z : wasZ, 0.0);
	}

	private void keepThroughSwap(int tick) {
		int keep = plan.endTick();
		// A module laying out a route as it goes swaps it for the same one a point longer every few ticks: on W alone the whole
		// plan is kept, and the next is searched for in good time before it ends, as on one route (s49: plans cut at each new
		// point, a search a tick late four times, and the movement planner, which can steer but not stop, ran up to a cactus).
		for (int t = MovementOptimizer.forwardOnly ? plan.endTick() : tick + LEAD_TICKS; t < plan.endTick(); t++) {
			PhysicsSimulator.State s = plan.stateAt(t);
			if (s.onGround && !s.inWater && !s.climbing) {
				keep = t;
				break;
			}
		}
		int n = keep - plan.startTick;
		while (plan.controls.size() > n) {
			int last = plan.controls.size() - 1;
			plan.controls.remove(last);
			plan.after.remove(last);
			plan.looks.remove(last);
			plan.passed.remove(last);
		}
		// The passed route points were the old route's.
		for (int i = 0; i < plan.passed.size(); i++) {
			plan.passed.set(i, -1);
		}
		plan.settled = false;
		plan.fieldAtTarget = false;
		// On W alone the search under way is for the same curve, a point shorter: it is let finish.
		if (pending != null && !MovementOptimizer.forwardOnly) {
			pending.cancel(true);
			pending = null;
		}
		swapsKept++;
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-swap] at %d: plan kept for %d more ticks of %d", tick, keep - tick, n));
	}

	public void reset() {
		if (plan != null) {
			dropReason = "new-route";
		}
		plan = null;
		plannedPath = null;
		if (pending != null) {
			pending.cancel(true);
			pending = null;
		}
		failures = 0;
		cooldownUntil = Integer.MIN_VALUE;
	}

	public boolean isDriving() {
		return plan != null;
	}

	public String label() {
		return lastLabel;
	}

	/** Positions the plan goes through from this tick on, for drawing. */
	public List<Vec3> predicted(int tick) {
		List<Vec3> out = new ArrayList<>();
		if (plan == null) {
			return out;
		}
		for (int t = Math.max(tick, plan.startTick); t < plan.endTick(); t++) {
			PhysicsSimulator.State s = plan.after.get(t - plan.startTick);
			out.add(new Vec3(s.x, s.y, s.z));
		}
		return out;
	}

	public String summary() {
		List<Double> sorted = new ArrayList<>(latencies);
		java.util.Collections.sort(sorted);
		String percentiles = sorted.isEmpty() ? "" : String.format(", search ms p50 %.0f p90 %.0f", sorted.get(sorted.size() / 2), sorted.get(Math.min(sorted.size() - 1, (int) (sorted.size() * 0.9))));
		return String.format("trajectory: played %d of %d ticks, %d bridges, %d run-ins, %d searches (%d found, %d kept the plan, %d of them partial, %d late, %d failed, %d of them out of states), %d off plan, %d waits, search %.0f ms mean %.0f max, %d states mean",
			ticksPlayed, ticksOffered, bridges, runIns, searches, found, kept, partials, late, failed, limited, offPlan, waits, searches == 0 ? 0.0 : searchMillis / searches, searchMillisMax,
			searches == 0 ? 0 : expandedTotal / searches) + percentiles + (SHORTCUTS ? String.format(", %d shortcuts", shortcuts.get()) : "")
			+ String.format("; deadline: %d in time (spare p10 %d p50 %d), %d late (by p50 %d max %d), %d stale, %d cancelled; %d fallbacks %s",
				spare.size(), quantile(spare, 0.1), quantile(spare, 0.5), lateBy.size(), quantile(lateBy, 0.5), quantile(lateBy, 1.0), stale, cancelled,
				fallbacks, fallbackWhy);
	}

	private static int quantile(List<Integer> values, double q) {
		if (values.isEmpty()) {
			return 0;
		}
		List<Integer> sorted = new ArrayList<>(values);
		java.util.Collections.sort(sorted);
		return sorted.get(Math.min(sorted.size() - 1, (int) (sorted.size() * q)));
	}

	public void resetStats() {
		shortcuts.set(0);
		spare.clear();
		lateBy.clear();
		stale = cancelled = fallbacks = 0;
		fallbackWhy.clear();
		ticksPlayed = ticksOffered = bridges = runIns = kept = searches = found = partials = late = failed = limited = offPlan = waits = 0;
		searchMillis = searchMillisMax = 0.0;
		latencies.clear();
		expandedTotal = 0;
	}

	/**
	 * This tick's controls from the plan, or null for the movement planner to drive. yaw, yawRate and keys are the view and
	 * keys as they stand at the start of this tick.
	 */
	public Controls next(int tick, PhysicsSimulator simulator, Supplier<PhysicsSimulator> newSimulator, PhysicsSimulator.State current,
		float yaw, float yawRate, int keys, FollowPath path, FollowPath.Projection projection, Level level, MovementProfile profile,
		PathWalkerConfig config, List<Controls> movementPlan) {
		ticksOffered++;
		KEEP_OFF = KEEP_OFF_SET >= 0.0 ? KEEP_OFF_SET : config.humanWalking ? Mth.clamp(config.wallDistance, 0.0, 1.5) : 0.0;
		CameraController.style = CameraController.styleOf(config.rotationStyle);
		MovementOptimizer.FACE_TRAVEL = MovementOptimizer.FACE_TRAVEL_SET >= 0 ? MovementOptimizer.FACE_TRAVEL_SET == 1 : config.humanWalking;
		if (path != plannedPath) {
			if (KEEP_ON_SWAP && plan != null && plannedPath != null && tick >= plan.startTick && tick < plan.endTick()) {
				keepThroughSwap(tick);
			} else {
				reset();
			}
			plannedPath = path;
		}
		// In a deterministic benchmark the game waits for a search that is due, so a run doesn't depend on how busy the
		// machine is; whether a search would have been in time is measured by its time (summary).
		if (pending != null && tick >= pendingStart && com.pathwalker.navigation.AStarPathfinder.isDeterministic()) {
			waits++;
			try {
				// A bench solves each search several times over before answering.
				pending.get(BENCH.isEmpty() ? 5 : 300, java.util.concurrent.TimeUnit.SECONDS);
			} catch (Exception e) {
				// Taken as failed below.
			}
		}
		collect(tick);
		if (plan != null) {
			if (tick < plan.startTick || tick >= plan.endTick()) {
				plan = null;
				dropReason = pending != null ? "searching" : lastOutcome;
			} else if (MovementOptimizer.forwardOnly && !matches(current, plan.stateAt(tick)) && Math.abs(Mth.wrapDegrees(yaw - plan.lookAt(tick).yaw)) <= 0.5F
				&& rebase(plan, tick, current, simulator, level)) {
				// On W alone a plan a little off is played on from where the player is (rebase), rather than dropped for the
				// movement planner, which can steer but not stop (s50: dropped 0.08 off, it ran into a cactus 10 ticks later).
				rebased++;
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-rebase] at %d of plan %d-%d", tick, plan.startTick, plan.endTick()));
			} else if (!matches(current, plan.stateAt(tick)) || Math.abs(Mth.wrapDegrees(yaw - plan.lookAt(tick).yaw)) > 0.5F) {
				dropReason = "off-plan";
				offPlan++;
				lastLabel = String.format("trajectory: off plan at %d of %d (%s)", tick - plan.startTick, plan.controls.size(), plan.source);
				logOffPlan(tick, current, yaw, plan);
				plan = null;
				cancelPending();
				// Whatever put the player off it (a wall the simulation missed, the calibration moving) is the movement
				// planner's to deal with for a moment, rather than a new run at once.
				cooldownUntil = tick + (MovementOptimizer.forwardOnly ? 0 : OFF_PLAN_PAUSE_TICKS);
			}
		}
		if (plan == null && tick >= cooldownUntil && pending == null && !current.inWater && !current.climbing) {
			Look look = new Look();
			look.yaw = yaw;
			look.rate = yawRate;
			look.keys = keys;
			if (REPLAY_HOLD > 0 && !replayHeld && current.onGround && com.pathwalker.testing.Replay.active() != null) {
				replayHeld = true;
				plan = hold(tick, simulator, current, look, path, projection, level, profile, config);
				com.pathwalker.PathWalkerClient.LOGGER.info("[trajectory] replay hold of {} ticks at tick {}: {}", REPLAY_HOLD, tick, plan != null ? "played" : "refused, " + holdRefusal);
			}
			if (plan == null && current.onGround) {
				plan = bridge(tick, simulator, current, look, path, projection, level, profile, config);
				if (plan != null) {
					bridges++;
				}
			}
			if (plan == null && MOVEMENT_RUN_IN && movementPlan.size() >= BRIDGE_TICKS) {
				plan = runIn(tick, newSimulator.get(), current, look, movementPlan, path, projection, level, profile, config);
				if (plan != null) {
					runIns++;
				}
			}
		}
		if (plan != null && pending == null && plan.endTick() - tick <= REPLAN_WHEN_LEFT) {
			int from = Math.min(plan.endTick(), tick + LEAD_TICKS);
			Request asked = request(from, plan.stateAt(from), plan.lookAt(from), path, projection, level, profile, config);
			Request request = asked != null && plan.settled && sameGoal(plan.goal, asked.goal()) ? null : asked;
			if (asked == null) {
				lastOutcome = "no-window";
			}
			if (request != null) {
				searches++;
				pendingStart = from;
				pendingRequest = request;
				pendingAsked = tick;
				lastOutcome = "searching";
				pending = searchThread().submit(() -> {
					Answer answer = solvePlayed(request, newSimulator, level);
					for (Variant variant : BENCH) {
						if (!variant.name().equals(PLAYED.name())) {
							solve(request, newSimulator, level, variant);
						}
					}
					return answer;
				});
			}
		}
		if (plan == null) {
			if (droveLast) {
				fallbacks++;
				fallbackWhy.merge(dropReason, 1, Integer::sum);
				fallbackStart = tick;
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-fallback] from=%d why=%s", tick, dropReason));
			}
			droveLast = false;
			dropReason = "none";
			return null;
		}
		if (!droveLast && fallbackStart != Integer.MIN_VALUE) {
			com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-fallback] back=%d ticks=%d", tick, tick - fallbackStart));
			fallbackStart = Integer.MIN_VALUE;
		}
		droveLast = true;
		ticksPlayed++;
		int i = tick - plan.startTick;
		passedPoint = plan.passed.get(i);
		passedTick = tick;
		lastLabel = String.format("trajectory %s %d/%d", plan.source, i, plan.controls.size());
		return plan.controls.get(i);
	}

	/**
	 * What differed when a plan was left: the plan's state for this tick against the player's, and the tick before as both
	 * had it (collision, ground, sprint), to see whether walls, sprint or the view put plans off.
	 */
	private static void logOffPlan(int tick, PhysicsSimulator.State actual, float yaw, Plan plan) {
		PhysicsSimulator.State p = plan.stateAt(tick);
		PhysicsSimulator.State before = tick - 1 >= plan.startTick ? plan.stateAt(tick - 1) : null;
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format(
			"[trajectory-off] at %d/%d (%s) d %.4f %.4f %.4f dv %.4f %.4f %.4f dyaw %.2f | plan %s%s%s%s%s | actual %s%s%s%s%s | plan before %s",
			tick - plan.startTick, plan.controls.size(), plan.source, actual.x - p.x, actual.y - p.y, actual.z - p.z, actual.vx - p.vx, actual.vy - p.vy,
			actual.vz - p.vz, Mth.wrapDegrees(yaw - plan.lookAt(tick).yaw), flag(p.onGround, "G"), flag(p.horizontalCollision, "C"), flag(p.minorCollision, "m"),
			flag(p.sprinting, "R"), flag(p.ceilingHit, "H"), flag(actual.onGround, "G"), flag(actual.horizontalCollision, "C"), flag(actual.minorCollision, "m"),
			flag(actual.sprinting, "R"), flag(actual.ceilingHit, "H"), before == null ? "-" : flag(before.onGround, "G") + flag(before.horizontalCollision, "C") + flag(before.sprinting, "R")));
	}

	private static String flag(boolean on, String letter) {
		return on ? letter : "-";
	}

	/**
	 * The route point of the last ledge top or drop foot that the plan played on the given tick had passed, or -1. Navigation
	 * follows the player along the route past these only when the player is up on the ledge or down the drop on that very
	 * tick; a plan may fly over a ledge still rising, or over a dip without going down into it, and then navigation's place
	 * on the route stayed behind and the landing read as off course (e13p-islands: the End's south-to-north gap jump, 6.7
	 * blocks "off" on landing; the desert's north-to-south drop).
	 */
	public int passedPoint(int tick, FollowPath path, double x, double y, double z) {
		// Only while the player is where the plan put them after that tick: off plan, they may not have got up the ledge.
		return following(tick, path, x, y, z) ? passedPoint : -1;
	}

	/**
	 * Whether the plan for this route drove the given tick and the player is where it said they would be after it. Such a
	 * plan was simulated, tick by tick, to stand on the route further on; while the player keeps to it they are not lost,
	 * whatever their place on the route reads in between (e13s-tours: plans that cut past a gap jump onto the route's next
	 * stretch were called off course on landing, 3 to 5 blocks from the gap jump navigation still had them on, 7 to 18
	 * ticks before the plan's end).
	 */
	public boolean following(int tick, FollowPath path, double x, double y, double z) {
		return passedTick == tick && path == plannedPath && plan != null && near(plan.stateAt(tick + 1), x, y, z);
	}

	private static boolean near(PhysicsSimulator.State s, double x, double y, double z) {
		double dx = s.x - x, dy = s.y - y, dz = s.z - z;
		return dx * dx + dy * dy + dz * dz < PASSED_MATCH_BLOCKS * PASSED_MATCH_BLOCKS;
	}

	private void cancelPending() {
		if (pending != null) {
			pending.cancel(true);
			pending = null;
			cancelled++;
			logDeadline(pendingRequest, -1, 0.0, "cancelled");
		}
	}

	private void logDeadline(Request request, int answered, double millis, String outcome) {
		if (request == null) {
			return;
		}
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-deadline] req=%d asked=%d due=%d answered=%d spare=%d ms=%.0f outcome=%s",
			request.id(), pendingAsked, request.startTick(), answered, answered < 0 ? 0 : request.startTick() - answered, millis, outcome));
	}

	/** Takes a finished search: it continues the plan where it began, if the player hasn't got there yet. */
	private void collect(int tick) {
		if (pending == null || !pending.isDone()) {
			return;
		}
		Answer answer;
		try {
			answer = pending.get();
		} catch (Exception e) {
			answer = null;
		}
		pending = null;
		if (answer == null) {
			failed++;
			lastOutcome = "failed";
			logDeadline(pendingRequest, tick, 0.0, "failed");
			noteFailure(tick);
			return;
		}
		searchMillis += answer.millis();
		searchMillisMax = Math.max(searchMillisMax, answer.millis());
		latencies.add(answer.millis());
		expandedTotal += answer.expanded();
		if (answer.plan() == null) {
			failed++;
			if ("limit".equals(answer.status())) {
				limited++;
			}
			lastOutcome = "limit".equals(answer.status()) ? "out-of-states" : "failed";
			logDeadline(answer.request(), tick, answer.millis(), lastOutcome);
			noteFailure(tick);
			return;
		}
		Request request = answer.request();
		boolean continues = plan != null && request.startTick() >= plan.startTick && request.startTick() <= plan.endTick()
			&& matches(request.start(), plan.stateAt(request.startTick()));
		if (!continues || tick > request.startTick()) {
			late++;
			if (tick > request.startTick()) {
				lateBy.add(tick - request.startTick());
				lastOutcome = "late";
			} else {
				stale++;
				lastOutcome = "stale";
			}
			logDeadline(request, tick, answer.millis(), lastOutcome);
			noteFailure(tick);
			return;
		}
		spare.add(request.startTick() - tick);
		lastOutcome = "taken";
		logDeadline(request, tick, answer.millis(), "taken");
		failures = 0;
		Plan next = answer.plan();
		if (COMMIT && sameGoal(plan.goal, next.goal) && request.startTick() + next.controls.size() >= plan.endTick()) {
			plan.settled = true;
			kept++;
			return;
		}
		found++;
		if ("partial".equals(answer.status())) {
			partials++;
		}
		// The new plan starts at this tick, so what has been played is dropped rather than copied on every join.
		int from = Math.max(tick, plan.startTick);
		Plan joined = new Plan(from, plan.stateAt(from), plan.lookAt(from), "search");
		// The route points passed carry through the join: the new search only counts those from its own start on, and the
		// played plan's were lost here at first (4f79f91 did nothing for a plan that had been joined, which is nearly every
		// one: e13m-tours, Galatea tour-12, kept on a gap jump 8.6 blocks behind the player).
		int carried = from > plan.startTick ? plan.passed.get(from - plan.startTick - 1) : -1;
		for (int t = from; t < request.startTick(); t++) {
			int i = t - plan.startTick;
			carried = Math.max(carried, plan.passed.get(i));
			joined.add(plan.controls.get(i), plan.after.get(i), plan.looks.get(i), carried);
		}
		for (int i = 0; i < next.controls.size(); i++) {
			carried = Math.max(carried, next.passed.get(i));
			joined.add(next.controls.get(i), next.after.get(i), next.looks.get(i), carried);
		}
		joined.goal = next.goal;
		plan = joined;
	}

	private static boolean sameGoal(Vec3 a, Vec3 b) {
		return a != null && b != null && a.distanceToSqr(b) < 1.0E-6;
	}

	private void noteFailure(int tick) {
		if (++failures >= FAILURES_BEFORE_COOLDOWN) {
			failures = 0;
			cooldownUntil = tick + COOLDOWN_TICKS;
		}
	}

	private static boolean matches(PhysicsSimulator.State a, PhysicsSimulator.State b) {
		// On W alone a plan is a heading and W: a few hundredths off it still runs as planned, and the movement planner that
		// drives when a plan is dropped can only steer, not stop (s44, s45: dropped 0.02 off, then run up to a cactus).
		double position = MovementOptimizer.forwardOnly ? FORWARD_MATCH_POSITION : MATCH_POSITION;
		double velocity = MovementOptimizer.forwardOnly ? FORWARD_MATCH_VELOCITY : MATCH_VELOCITY;
		return Math.abs(a.x - b.x) <= position && Math.abs(a.y - b.y) <= MATCH_POSITION && Math.abs(a.z - b.z) <= position
			&& Math.abs(a.vx - b.vx) <= velocity && Math.abs(a.vy - b.vy) <= MATCH_VELOCITY && Math.abs(a.vz - b.vz) <= velocity
			&& a.onGround == b.onGround;
	}

	/** A short run toward the route a few blocks ahead, if the simulation finds it safe and in the corridor. */
	private Plan bridge(int tick, PhysicsSimulator simulator, PhysicsSimulator.State current, Look look, FollowPath path,
		FollowPath.Projection projection, Level level, MovementProfile profile, PathWalkerConfig config) {
		Request request = request(tick, current, look, path, projection, level, profile, config);
		if (request == null) {
			return null;
		}
		double startDistance = projection.distance();
		// Only along plain walking: the run neither jumps nor slows, so a step, a gap or a drop within its reach is the
		// movement planner's. In the first trial, runs toward steps and gaps ran into them (gap bumps, a wall at full speed).
		for (int j = projection.segment(); j < path.size() - 1 && path.distanceAtPoint(j) < startDistance + BRIDGE_CLEAR_BLOCKS; j++) {
			if (path.segmentType(j) != MoveType.WALK || j > projection.segment() && (path.startsOnALedge(j) || path.startsBelowADrop(j))) {
				return null;
			}
		}
		Plan bridge = new Plan(tick, current, look, "bridge");
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(current);
		Look l = new Look();
		l.copyFrom(look);
		double peakY = s.y;
		for (int t = 0; t < BRIDGE_TICKS; t++) {
			FollowPath.Projection here = path.project(s.x, s.y, s.z, projection.segment(), 8.0);
			Vec3 aim = path.pointAtDistance(Math.max(startDistance, here.distance()) + 3.0);
			float heading = yawToward(aim.x - s.x, aim.z - s.z);
			boolean wasAirborne = airborne(s);
			Controls c = realize(s, l, heading, Mode.RUN, request);
			simulator.step(s, c);
			if (s.onGround || s.inWater || s.climbing) {
				if (wasAirborne && s.onGround && !s.inWater && peakY - s.y > request.safeFall()) {
					return null;
				}
				peakY = s.y;
			} else {
				peakY = Math.max(peakY, s.y);
			}
			if (unsafe(s, request, level, simulator) || !s.onGround || s.horizontalCollision) {
				return null;
			}
			bridge.add(c, s, l);
		}
		return bridge;
	}

	/** REPLAY_HOLD's plan: standing still for that many ticks, no keys, the view where it is; null where there is no window. */
	private Plan hold(int tick, PhysicsSimulator simulator, PhysicsSimulator.State current, Look look, FollowPath path, FollowPath.Projection projection,
		Level level, MovementProfile profile, PathWalkerConfig config) {
		Request asked = request(tick, current, look, path, projection, level, profile, config);
		if (asked == null) {
			holdRefusal = "no window";
			return null;
		}
		// The corridor the searches play in (as a run-in's): in the caverns pit the player stands 2.2 blocks off the route's
		// line, outside the narrow default, and the hold was refused.
		Request request = asked.widened(widthFor(asked, PLAYED.width()));
		Plan hold = new Plan(tick, current, look, "hold");
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(current);
		Look l = new Look();
		l.copyFrom(look);
		l.rate = 0.0F;
		for (int t = 0; t < REPLAY_HOLD; t++) {
			Controls c = Controls.idle(l.yaw);
			l.keys = MovementOptimizer.keysHeld(c, l.keys);
			simulator.step(s, c);
			int why = unsafeReason(s, request, level, simulator);
			if (why != 0) {
				holdRefusal = String.format("%s at tick %d of the hold (%.2f %.2f %.2f; corridor %.2f off, width %.1f; lowest %.1f)", REJECT_NAMES[why], t,
					s.x, s.y, s.z, corridorDistance(request.corridor(), s.x, s.z), request.width(), request.lowest());
				return null;
			}
			hold.add(c, s, l);
		}
		return hold;
	}

	/**
	 * The movement planner's chosen plan, its first BRIDGE_TICKS played as they are, if E13's own simulation finds every
	 * tick safe and in the corridor and no landing too far a fall (see MOVEMENT_RUN_IN). Its view is the plan's own: each
	 * tick's yaw is the one the movement planner would have set.
	 */
	private Plan runIn(int tick, PhysicsSimulator simulator, PhysicsSimulator.State current, Look look, List<Controls> movementPlan, FollowPath path,
		FollowPath.Projection projection, Level level, MovementProfile profile, PathWalkerConfig config) {
		Request asked = request(tick, current, look, path, projection, level, profile, config);
		if (asked == null) {
			return null;
		}
		// The corridor the searches play in, not the narrow default the bridge's straight run keeps to.
		Request request = asked.widened(widthFor(asked, PLAYED.width()));
		Plan runIn = new Plan(tick, current, look, "run-in");
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(current);
		Look l = new Look();
		l.copyFrom(look);
		double peakY = s.y;
		int idle = 0;
		for (int t = 0; t < BRIDGE_TICKS; t++) {
			Controls c = movementPlan.get(t);
			if (RUN_IN_IDLE > 0 && s.onGround && !c.forward() && !c.back() && !c.left() && !c.right() && !c.jump() && ++idle >= RUN_IN_IDLE) {
				return null;
			}
			l.rate = Mth.wrapDegrees(c.yaw() - l.yaw);
			l.yaw = c.yaw();
			l.keys = MovementOptimizer.keysHeld(c, l.keys);
			boolean wasAirborne = airborne(s);
			simulator.step(s, c);
			if (RUN_IN_TO_LANDING && wasAirborne && s.onGround) {
				// Stop short of the landing: the run-in's ticks so far, which all ended in the air.
				return t >= MIN_RUN_IN ? runIn : null;
			}
			if (s.onGround || s.inWater || s.climbing) {
				if (wasAirborne && s.onGround && !s.inWater && peakY - s.y > request.safeFall()) {
					return null;
				}
				peakY = s.y;
			} else {
				peakY = Math.max(peakY, s.y);
			}
			if (unsafe(s, request, level, simulator)) {
				return null;
			}
			runIn.add(c, s, l);
		}
		if (RUN_IN_LANDS && airborne(s) && !runIn.controls.isEmpty() && !landsSafely(s, runIn.controls.get(runIn.controls.size() - 1), peakY, request, level, simulator)) {
			runInsRefusedInAir++;
			com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[run-in-refused] at %d: ends in the air at %.2f %.2f %.2f with no safe landing ahead", tick, s.x, s.y, s.z));
			return null;
		}
		return runIn;
	}

	/**
	 * R6, PATHWALKER_TRAJECTORY_RUN_IN_LANDS (on; 0 off): a run-in that ends in the air is played only if, its last keys
	 * held, the body comes down within a safe fall. The run-in checked a fall only where it landed, so one that walked
	 * off an edge and was still falling at its end passed: v-random-try, the Park, random leg 4 (-362 90 84 to
	 * -348 90 2), a diagonal line of corner-touching blocks over the void. The movement planner meant to jump at the
	 * corner; its keys replayed a tick later walked off it, the search from the run-in's end was off plan at once, and
	 * the player fell out of the world.
	 */
	private static final boolean RUN_IN_LANDS = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_RUN_IN_LANDS"));
	private static final int RUN_IN_LANDS_TICKS = 60;
	private int runInsRefusedInAir;

	/**
	 * R12, PATHWALKER_TRAJECTORY_END_RESTS (on; 0 off): a plan that ends slowly on the ground (it is stopping there) is
	 * played on with the keys let go, and dropped if the body slides off into a fall past a safe one. The search ends a
	 * plan at the first state on the ground at its horizon and never asked what the body does next. f-fresh-rt and
	 * i-fresh-rt, Dwarven Mines seeds 8086 and 313131, king to ramparts quarry: a plan ended on the last 0.12 of a block
	 * at 0.13 blocks a tick towards the edge, 4.3 blocks off the route's line, over a 27-block fall. The slide alone is
	 * 0.15 blocks: four deaths in four walks, whatever the brake did. A plan that ends fast is passing through, and the
	 * next plan starts from its end: those are left alone.
	 */
	private static final boolean END_RESTS = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_END_RESTS"));
	private static final double END_REST_SPEED = 0.3;
	private static final int END_REST_TICKS = 12;
	private static final AtomicInteger endSlides = new AtomicInteger();

	private static boolean restsSafely(PhysicsSimulator.State end, float yaw, Request request, Level level, PhysicsSimulator simulator) {
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(end);
		Controls letGo = Controls.idle(yaw);
		for (int t = 0; t < END_REST_TICKS; t++) {
			simulator.step(s, letGo);
			if (!s.onGround && !s.inWater && !s.climbing) {
				return landsSafely(s, letGo, Math.max(end.y, s.y), request, level, simulator);
			}
		}
		return true;
	}

	private static boolean landsSafely(PhysicsSimulator.State from, Controls held, double peak, Request request, Level level, PhysicsSimulator simulator) {
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(from);
		double peakY = Math.max(peak, s.y);
		for (int t = 0; t < RUN_IN_LANDS_TICKS; t++) {
			simulator.step(s, held);
			if (s.inWater || s.climbing) {
				return true;
			}
			if (s.onGround) {
				return peakY - s.y <= request.safeFall();
			}
			peakY = Math.max(peakY, s.y);
			if (peakY - s.y > request.safeFall()) {
				return false;
			}
		}
		return false;
	}

	/** The search from this planned state: the goal LOOK_AHEAD along the route, cut short of water, ladders and the end. */
	private Request request(int startTick, PhysicsSimulator.State start, Look look, FollowPath path, FollowPath.Projection projection, Level level,
		MovementProfile profile, PathWalkerConfig config) {
		if (start.inWater || start.climbing) {
			return null;
		}
		FollowPath.Projection from = path.project(start.x, start.y, start.z, projection.segment(), 40.0);
		if (MovementOptimizer.forwardOnly) {
			// A module's loops cross themselves: standing where the route passes a second time, the player is on that later pass
			// (s63: matched to the first, every window ended where the player already stood, plans stopped there, and the one
			// that went on ran off the route, jumped and came down on a cactus).
			FollowPath.Projection on = path.laterPass(start.x, start.y, start.z, from, LOOP_SKIP_BLOCKS, LOOP_SKIP_MIN, LOOP_SKIP_NEAR);
			if (on != from) {
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-loop] start %.2f %.2f matched %.1f blocks on, at the route's later pass",
					start.x, start.z, on.distance() - from.distance()));
				from = on;
			}
		}
		int first = from.segment();
		double startDistance = from.distance();
		int goalIndex = -1;
		int stopsSeen = 0;
		// Up and down along the route so far: a staircase's window is short along the route (measured flat) but long in time.
		double vertical = 0.0;
		boolean cutAtStop = false;
		for (int i = first + 1; i < path.size(); i++) {
			MoveType type = path.segmentType(i - 1);
			if (type == MoveType.CLIMB || type == MoveType.SWIM || type == MoveType.DROP && path.fallsIntoWater(i - 1)) {
				break;
			}
			// The last point is the destination, which the movement planner arrives at.
			if (i == path.size() - 1) {
				break;
			}
			// A point standing in water can't be a goal (the search refuses water): a jump that lands in a lake ends at
			// the swim's first point, and every search to it ran out of states (e13o-tours, Galatea tour-01: three in a row).
			if (inWater(level, path.point(i))) {
				break;
			}
			goalIndex = i;
			vertical += Math.abs(path.point(i).y - path.point(i - 1).y);
			if (path.distanceAtPoint(i) - startDistance >= (FIELD_MODE ? FIELD_TARGET : LOOK_AHEAD)) {
				break;
			}
			// The cut counts the climb or fall as well as the way along: 6 blocks along a staircase held 6-7 ledges
			// (e13r-dwarven, 6e68743: failed searches with 5-7 waypoints under STOPS=3).
			if (MAX_STOPS > 0 && (path.startsOnALedge(i) || path.startsBelowADrop(i)) && ++stopsSeen >= MAX_STOPS
				&& path.distanceAtPoint(i) - startDistance + vertical >= MIN_GOAL_AHEAD) {
				cutAtStop = true;
				break;
			}
		}
		if (goalIndex < 0 || !cutAtStop && path.distanceAtPoint(goalIndex) - startDistance < MIN_GOAL_AHEAD) {
			return null;
		}
		Vec3 goal = path.point(goalIndex);
		// The corridor's overrun past the goal (OVERRUN), as far as the goal itself could have gone: not into water, onto a
		// ladder or to the destination.
		int lastPoint = goalIndex;
		if (OVERRUN > 0.0) {
			for (int i = goalIndex + 1; i < path.size() - 1; i++) {
				MoveType type = path.segmentType(i - 1);
				if (type == MoveType.CLIMB || type == MoveType.SWIM || type == MoveType.DROP && path.fallsIntoWater(i - 1) || inWater(level, path.point(i))) {
					break;
				}
				lastPoint = i;
				if (path.distanceAtPoint(i) - path.distanceAtPoint(goalIndex) >= OVERRUN) {
					break;
				}
			}
		}
		List<Integer> stops = new ArrayList<>();
		for (int i = first + 1; i <= goalIndex; i++) {
			if (path.startsOnALedge(i) || path.startsBelowADrop(i)) {
				stops.add(i);
			}
		}
		List<Integer> over = new ArrayList<>();
		if (OVERRUN_LEVELS) {
			for (int i = goalIndex + 1; i <= lastPoint; i++) {
				if (path.startsOnALedge(i) || path.startsBelowADrop(i)) {
					over.add(i);
				}
			}
		}
		int[] overStops = new int[over.size()];
		boolean[] overLedge = new boolean[over.size()];
		for (int k = 0; k < overStops.length; k++) {
			overStops[k] = over.get(k);
			overLedge[k] = path.startsOnALedge(overStops[k]);
		}
		int[] waypoints = new int[stops.size()];
		boolean[] isLedge = new boolean[stops.size()];
		double[] remaining = new double[stops.size() + 1];
		double[] rise = new double[stops.size()];
		for (int k = 0; k < waypoints.length; k++) {
			waypoints[k] = stops.get(k);
			isLedge[k] = path.startsOnALedge(waypoints[k]);
			rise[k] = isLedge[k] ? Math.max(0.0, path.point(waypoints[k]).y - path.point(waypoints[k] - 1).y) : 0.0;
		}
		for (int k = waypoints.length - 1; k >= 0; k--) {
			Vec3 here = path.point(waypoints[k]);
			Vec3 next = k + 1 < waypoints.length ? path.point(waypoints[k + 1]) : goal;
			remaining[k] = remaining[k + 1] + Math.hypot(next.x - here.x, next.z - here.z);
		}
		int firstPoint = Math.max(0, first - 1);
		double[] corridor = new double[(lastPoint - firstPoint + 1) * 2];
		double[] corridorY = new double[lastPoint - firstPoint + 1];
		double lowest = Double.POSITIVE_INFINITY;
		for (int i = firstPoint; i <= lastPoint; i++) {
			Vec3 p = path.point(i);
			corridor[(i - firstPoint) * 2] = p.x;
			corridor[(i - firstPoint) * 2 + 1] = p.z;
			corridorY[i - firstPoint] = p.y;
			lowest = Math.min(lowest, p.y);
		}
		int goalPart = lastPoint > goalIndex ? goalIndex - firstPoint : -1;
		CorridorField field = new CorridorField(corridor, corridorY, goal, CORRIDOR_WIDTH, GOAL_RADIUS, goalPart, OVERRUN_LEVELS);
		double topSpeed = profile.steadyMovePerTick() * 1.05;
		// On W alone (a module's endless route, the Sand Miner) the guidance field is for a destination the route no longer
		// goes to: plans ran to it and stopped there (s59, s60: five stops at one spot on open sand). The route's own
		// waypoints guide instead.
		TimeField g = MovementOptimizer.forwardOnly ? null : guide;
		double verticalDrag = MovementProfile.modifiedFriction(0.98F, profile.airDragModifier);
		// GUIDE: the field guides only from where it has a value. A start it never reached (g2-smoke, crimson-south-town-to-east-city:
		// a route whose first jump the field's model has no link for) is searched as E13 searches, by the route's waypoints.
		// G2f: but not a start in the air whose flight comes down on the field. g1f-smoke/g1f-views, caverns-west-to-east: in a
		// jump up out of the channel beside the lava, over columns the field has no floor for, the search went by waypoints,
		// threw 10176 states out for the corridor, stopped at its limit, and played a plan that steered off the ledge.
		if (g != null && GUIDE && Double.isNaN(g.ticks(start.x, start.y, start.z))
			&& (!AIR_START_GUIDED || Double.isNaN(flightOn(start, profile.gravity, verticalDrag, g)))) {
			g = null;
		}
		double goalTicks = g == null ? 0.0 : g.ticks(goal.x, goal.y, goal.z);
		if (Double.isNaN(goalTicks)) {
			goalTicks = 0.0;
		}
		double safeFall = Math.max(0.0, profile.safeFallDistance - 3.0 + config.maxFallBlocks);
		// Starting already inside the margin round a hazard, every move would count as unsafe; then only touching one does.
		// On W alone (a module's walk past hundreds of cacti) a wider margin: f1-f5 came within half a block of one ten times
		// a run, as close as the usual margin lets it.
		double wanted = MovementOptimizer.forwardOnly ? FORWARD_HAZARD_MARGIN : HAZARD_MARGIN;
		double margin = WorldScanner.bodyTouchesHazard(level, start.x, start.y, start.z, wanted) ? 0.0 : wanted;
		PhysicsSimulator.State copy = new PhysicsSimulator.State();
		copy.copyFrom(start);
		Look l = new Look();
		l.copyFrom(look);
		return new Request(startTick, copy, l, goal, corridor, lowest, margin, safeFall, topSpeed, profile.gravity, verticalDrag, profile.jumpPower(),
			config.maxTurnDegreesPerTick, config.walkTurn(), path, waypoints, isLedge, remaining, rise, field, REQUESTS.incrementAndGet(),
			path.distanceAtPoint(goalIndex) - startDistance, CORRIDOR_WIDTH, corridorY, goalPart, overStops, overLedge, firstPoint, g, goalTicks,
			MovementOptimizer.openGoing(path, firstPoint, copy.x, copy.z));
	}

	/**
	 * Which way the route goes on from the goal, as a unit (x, z), toward its point 3 blocks further along; null where it ends
	 * within that (arriving there, stopping is right).
	 */
	private static double[] aheadOfGoal(Request r) {
		FollowPath path = r.path();
		Vec3 goal = r.goal();
		for (int i = Math.max(0, r.firstPoint()); i < path.size(); i++) {
			Vec3 p = path.point(i);
			if (Math.abs(p.x - goal.x) < 1.0E-6 && Math.abs(p.y - goal.y) < 1.0E-6 && Math.abs(p.z - goal.z) < 1.0E-6) {
				double at = path.distanceAtPoint(i);
				if (path.distanceAtPoint(path.size() - 1) - at < 3.0) {
					return null;
				}
				Vec3 on = path.pointAtDistance(at + 3.0);
				double dx = on.x - goal.x, dz = on.z - goal.z, length = Math.hypot(dx, dz);
				return length < 0.3 ? null : new double[] {dx / length, dz / length};
			}
		}
		return null;
	}

	/** Top speeds' worth of speed short of running on along the route at the end state: 0 at full speed, 1 stopped, 2 backwards. */
	private static double endSpeedShortfall(PhysicsSimulator.State s, double[] ahead, double topSpeed) {
		double along = s.vx * ahead[0] + s.vz * ahead[1];
		return Mth.clamp((topSpeed - along) / topSpeed, 0.0, 2.0);
	}

	/**
	 * GUIDE, PATHWALKER_GUIDANCE_AIR_LANDING (on; 0 turns it off): a state in the air is charged the ticks it still has to
	 * fall and the field's ticks where it comes down (carried on at its speed), not the floor under it as if standing there.
	 * The field search is nearly greedy (FIELD_WEIGHT 1.5: the first plan to reach the horizon is played), so an estimate
	 * that is 10-15 ticks too kind mid-flight decides the plan: g1b-smoke jumped off ledges on descents at 0.25-0.35 blocks
	 * a tick, where running does 0.38-0.40 (caverns-descent: 11 jumps against 3, 203 air ticks against 50).
	 */
	private static final boolean AIR_LANDING = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_AIR_LANDING"));
	private static final int AIR_LANDING_MAX_TICKS = 60;

	/**
	 * In the air (AIR_LANDING): the ticks on from s by its flight played on, as the game moves it (y by vy, then
	 * vy = (vy - gravity) * drag), carried at its speed across and through no walls, to the first floor of the field under it
	 * on the way down, plus the field's ticks from there. NaN on the ground, in water or climbing, or where the flight comes
	 * down on no floor the field has a value for within AIR_LANDING_MAX_TICKS.
	 */
	private static double flightOn(PhysicsSimulator.State s, double gravity, double verticalDrag, TimeField v) {
		return flightOn(s, gravity, verticalDrag, v, null);
	}

	/**
	 * Q12, PATHWALKER_GUIDANCE_AIR_WALLS (on; 0 off): the flight carried on stops at walls. Carried through them, a jump at
	 * a wall came down beyond it: q7-tours, Galatea southeast meadow to lake dock, states in the air in a wood were charged
	 * 137-158 field ticks over ground at 205 (the far side of the trees), and the search, nearly greedy, spent 6,000 to
	 * 12,000 states a window on jumps at the trunks. With walls (the scanner's blocks), a step into a column the body
	 * doesn't fit in at its height isn't taken: it stays where it is and creeps on at AIR_CREEP a tick, as a body held
	 * against a wall does once its feet clear the top. So a jump up a ledge is still charged landing on it, and a jump at a
	 * wall too high to clear is charged the floor in front of it.
	 */
	private static final boolean AIR_WALLS = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_AIR_WALLS"));

	/**
	 * Q13, PATHWALKER_GUIDANCE_ROOFS (on; 0 off): the field isn't read through a floor. The field gives a place it has no
	 * node for the value of its highest floor below within a safe fall, plus the fall: right over a drop, wrong on a roof,
	 * where the floor below can't be fallen to. q10-tours: Galatea southwest house to southwest corner, a plan ended on a
	 * roof at -723.96 105.00 74.30 charged 51.1 ticks (the ground under it), really about 100: 69 ticks to get down again;
	 * Dwarven spawn to ramparts quarry, a block at 46 207 -75 charged 409 beside real places at 414 to 433, where plans
	 * were cut to stand (Q8) four times running. Seen through the scanner's blocks, a floor more than 0.6 under the point
	 * counts only where the column between is open; elsewhere the place is off the field (FIELD_MISSING), and standing on
	 * it is out as for any place the field has no value (offField; PATHWALKER_GUIDANCE_ROOFS_OUT=0 keeps it in). The scanner
	 * keeps a cache of its own: this is for the search's own thread, never the workers that simulate.
	 */
	private static final boolean FIELD_ROOFS = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_ROOFS"));
	private static final boolean ROOFS_OUT = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_ROOFS_OUT"));
	/** flightOn: the flight comes down on something the field has no value for. */
	private static final double OFF_FIELD_LANDING = Double.POSITIVE_INFINITY;

	private static final class Roofed implements TimeField {
		private final TimeField field;
		private final WorldScanner blocks;

		Roofed(TimeField field, WorldScanner blocks) {
			this.field = field;
			this.blocks = blocks;
		}

		/** True where the floor the field answers with lies under something solid between it and (x, y, z). */
		boolean hidden(double x, double y, double z) {
			double floor = field.floorBelow(x, y, z);
			return !Double.isNaN(floor) && y - floor > 0.6 && !blocks.clear(Mth.floor(x), Mth.floor(z), floor, y - floor);
		}

		@Override
		public double ticks(double x, double y, double z) {
			return hidden(x, y, z) ? Double.NaN : field.ticks(x, y, z);
		}

		@Override
		public double[] downhill(double x, double y, double z) {
			return hidden(x, y, z) ? null : field.downhill(x, y, z);
		}

		@Override
		public double floorBelow(double x, double y, double z) {
			return hidden(x, y, z) ? Double.NaN : field.floorBelow(x, y, z);
		}
	}
	private static final double AIR_CREEP = 0.1;
	/**
	 * Q14, PATHWALKER_GUIDANCE_AIR_LEDGES (on; 0 off), with the walls: a flight whose feet pass the top of a floor of the
	 * field beside it (within LEDGE_REACH of the body's middle, with room to stand) may land there, LEDGE_STEP ticks on:
	 * the game lands a body on a ledge it overlaps at all, and a tick of air control is overlap enough. The flight is
	 * charged the least of that and where it comes down by itself. Without it the walls (Q12) charged a jump up a wall
	 * falling back to its foot: q12-tours and q13-tours, Galatea southwest corner to southeast meadow, plans from the
	 * foot of the 4-block jump at -717.5 102 70.5 ended at the foot (455.3 to 455.3) and the leg missed that landing twice.
	 */
	private static final boolean AIR_LEDGES = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_AIR_LEDGES"));
	/** Q15, PATHWALKER_GUIDANCE_AIR_CEILING (on; 0 off), with the walls: a flight carried on stops rising at a ceiling. */
	private static final boolean AIR_CEILING = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_AIR_CEILING"));
	private static final double LEDGE_REACH = 0.5;
	private static final double LEDGE_STEP = 2.0;
	private static final int[] SIDE_X = {1, -1, 0, 0}, SIDE_Z = {0, 0, 1, -1};

	private static double flightOn(PhysicsSimulator.State s, double gravity, double verticalDrag, TimeField v, WorldScanner walls) {
		if (!AIR_LANDING || s.onGround || s.inWater || s.climbing) {
			return Double.NaN;
		}
		double x = s.x, y = s.y, z = s.z, vy = s.vy, vx = s.vx, vz = s.vz;
		double ledges = Double.POSITIVE_INFINITY;
		for (int n = 1; n <= AIR_LANDING_MAX_TICKS; n++) {
			double next = y + vy;
			// Q15: the head stops at a ceiling. Without it a jump under an overhang beside a ledge was charged landing on the
			// ledge (Q14): q14-tours, Galatea southwest corner to southeast meadow, four jumps at -717.5 98 71 that stopped at 99.2.
			if (walls != null && AIR_CEILING && next > y && !walls.clear(Mth.floor(x), Mth.floor(z), next, 1.8)) {
				next = y;
				vy = 0.0;
			}
			double nx = x + vx, nz = z + vz;
			if (walls != null && (Mth.floor(nx) != Mth.floor(x) || Mth.floor(nz) != Mth.floor(z)) && !walls.clear(Mth.floor(nx), Mth.floor(nz), next, 1.8)) {
				nx = x;
				nz = z;
				double speed = Math.hypot(vx, vz);
				if (speed > AIR_CREEP) {
					vx *= AIR_CREEP / speed;
					vz *= AIR_CREEP / speed;
				}
			}
			x = nx;
			z = nz;
			vy = (vy - gravity) * verticalDrag;
			if (next < y) {
				double floor = v.floorBelow(x, y, z);
				if (walls != null && AIR_LEDGES) {
					for (int side = 0; side < 4; side++) {
						double sx = x + LEDGE_REACH * SIDE_X[side], sz = z + LEDGE_REACH * SIDE_Z[side];
						int cx = Mth.floor(sx), cz = Mth.floor(sz);
						if (cx == Mth.floor(x) && cz == Mth.floor(z)) {
							continue;
						}
						double ledge = v.floorBelow(sx, y, sz);
						// The feet pass its top this tick, it is higher than what is under the middle, and the body fits on it.
						if (!Double.isNaN(ledge) && ledge <= y + 1.0E-6 && next <= ledge && (Double.isNaN(floor) || ledge > floor + 0.6) && walls.clear(cx, cz, ledge, 1.8)) {
							double on = v.ticks(sx, ledge, sz);
							if (!Double.isNaN(on)) {
								ledges = Math.min(ledges, n + LEDGE_STEP + on);
							}
						}
					}
				}
				if (!Double.isNaN(floor) && next <= floor) {
					double landing = v.ticks(x, floor, z);
					return Double.isNaN(landing) ? ledges < Double.POSITIVE_INFINITY ? ledges : Double.NaN : Math.min(ledges, n + landing);
				}
				// Q13: down onto something that is no floor of the field (a roof over it, a block beside it).
				if (walls != null && FIELD_ROOFS && !walls.clear(Mth.floor(x), Mth.floor(z), next, 1.8)) {
					return ledges < Double.POSITIVE_INFINITY ? ledges : OFF_FIELD_LANDING;
				}
			}
			y = next;
		}
		return ledges < Double.POSITIVE_INFINITY ? ledges : Double.NaN;
	}

	/** FIELD_GOALS: ticks on from s by the field, or where it has none, the straight line's plus FIELD_MISSING. */
	/**
	 * Q16, PATHWALKER_GUIDANCE_OFF_FIELD_BASE (on; 0 off): a place the field has no value for is never charged less than
	 * where the search began, plus FIELD_MISSING. Its charge was the straight line to the window's goal, which is cheap
	 * where the field's way goes round: q15-tours, Galatea southeast meadow to lake dock, the way down the dock winds, and
	 * places off the field were charged 29 to 46 ticks beside real ones at 105 to 135. Plans that began in the air (where
	 * standing off the field isn't refused) ended on them: "start 118.7, end 34.8" at -614.33 102.00 -10.43, then "start
	 * 28.6, end 104.6" back; 22,000 to 27,000 states off the field a search, 66 ticks standing. The base is the field at
	 * the search's start, or where its flight comes down, or at the window's first point of the route.
	 */
	private static final boolean OFF_FIELD_BASE = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_OFF_FIELD_BASE"));

	private static double offFieldBase(PhysicsSimulator.State start, Request r, TimeField raw, TimeField seen, WorldScanner walls) {
		if (!OFF_FIELD_BASE) {
			return Double.NaN;
		}
		double base = seen.ticks(start.x, start.y, start.z);
		if (Double.isNaN(base)) {
			double flight = flightOn(start, r.gravity(), r.verticalDrag(), seen, walls);
			if (!Double.isNaN(flight) && flight != OFF_FIELD_LANDING) {
				base = flight;
			}
		}
		if (Double.isNaN(base) && r.path() != null) {
			Vec3 p = r.path().point(r.firstPoint());
			base = raw.ticks(p.x, p.y, p.z);
		}
		return base;
	}

	private static double fieldEstimate(PhysicsSimulator.State s, Request r, TimeField v, WorldScanner walls, double offBase) {
		double t = fieldEstimate(s, r, v, walls);
		if (Double.isNaN(offBase) || t >= offBase + FIELD_MISSING) {
			return t;
		}
		// Off the field (as fieldEstimate decides it): its flight lands off it, or it has no value where it is.
		double flight = flightOn(s, r.gravity(), r.verticalDrag(), v, walls);
		boolean off = flight == OFF_FIELD_LANDING || Double.isNaN(flight) && Double.isNaN(v.ticks(s.x, s.y, s.z));
		return off ? offBase + FIELD_MISSING : t;
	}

	private static double fieldEstimate(PhysicsSimulator.State s, Request r, TimeField v, WorldScanner walls) {
		// A jump up is charged landing on the step it clears, not falling back to where it took off (g1d-smoke's ascents).
		double flight = flightOn(s, r.gravity(), r.verticalDrag(), v, walls);
		if (!Double.isNaN(flight) && flight != OFF_FIELD_LANDING) {
			return flight;
		}
		double t = flight == OFF_FIELD_LANDING ? Double.NaN : v.ticks(s.x, s.y, s.z);
		// Off the field: the window goal's own ticks (0 for CostToGo, whose goal is the window's) and the straight line there.
		return Double.isNaN(t) ? r.goalTicks() + FIELD_MISSING + Math.hypot(s.x - r.goal().x, s.z - r.goal().z) / r.topSpeed() : t;
	}

	/** FIELD_GOALS: the end's lack of speed along the field's way on (endSpeedShortfall), 0 where the field gives no way. */
	private static double fieldShortfall(PhysicsSimulator.State s, TimeField v, Request r) {
		double[] way = v.downhill(s.x, s.y, s.z);
		return way == null ? 0.0 : endSpeedShortfall(s, way, r.topSpeed());
	}

	/**
	 * The route index of the part of the corridor's line a state on the ground stands beside, on that part's level (within
	 * 0.6 of either end's height); -1 where it stands on none.
	 */
	private static int landedOnRoute(PhysicsSimulator.State s, Request r) {
		if (!s.onGround) {
			return -1;
		}
		int segment = r.nearestSegment(s.x, s.z);
		double[] ys = r.corridorY();
		int at = segment - r.firstPoint();
		for (int j = Math.max(0, at); j <= Math.min(ys.length - 1, at + 1); j++) {
			if (Math.abs(s.y - ys[j]) <= 0.6) {
				return segment;
			}
		}
		return -1;
	}

	/**
	 * The last of the window's waypoints, in order, behind a player standing at s: before the part of the route they stand
	 * beside on its level (landedOnRoute), or by the field, FIELD_PASSED ticks or more further from the target than they are.
	 * -1 for none.
	 */
	private static int passedOnField(PhysicsSimulator.State s, Request r, TimeField v) {
		int landed = landedOnRoute(s, r);
		double here = FIELD_PASSED > 0.0 ? v.ticks(s.x, s.y, s.z) : Double.NaN;
		int[] waypoints = r.waypoints();
		int passed = -1;
		for (int k = 0; k < waypoints.length; k++) {
			boolean behind = waypoints[k] <= landed;
			if (!behind && !Double.isNaN(here)) {
				Vec3 p = r.path().point(waypoints[k]);
				double there = v.ticks(p.x, p.y, p.z);
				behind = !Double.isNaN(there) && there >= here + FIELD_PASSED;
			}
			if (!behind) {
				break;
			}
			passed = waypoints[k];
		}
		return passed;
	}

	/** Whether a route point stands in water (its feet block holds a fluid). */
	private static boolean inWater(Level level, Vec3 point) {
		return !level.getFluidState(BlockPos.containing(point.x, point.y + 0.1, point.z)).isEmpty();
	}

	/** The next waypoint not yet passed, from wp on, with the player at s. */
	private static int advance(int wp, PhysicsSimulator.State s, Request r) {
		while (wp < r.stops()) {
			int i = r.stop(wp);
			// A drop counts as come down by height alone, which on the overrun (OVERRUN_LEVELS) a player standing at the goal
			// could already be, below a drop further on whose foot is no lower: then the goal test, which wants the window's
			// waypoints passed and no more, refused every state at the goal (e13ol-dwarven req 423: 3,534 states near the goal,
			// the best 0.8 from it on its level). The overrun's drops need the player beside their section or past it too.
			// A ledge counts as reached by height and being over its block or past its take-off line, which a player at the
			// goal can be too, for a ledge further on whose top is no higher (e13ols-caverns req 419-420: 71 and 334 states
			// standing by the goal, all with an overrun ledge passed). The overrun's ledges need the section as well.
			boolean passed = (r.stopIsLedge(wp)
				? r.path().reachedLedge(i, s.x, s.y, s.z)
				: s.y <= r.path().point(i).y + FollowPath.dropTolerance())
					&& (wp < r.waypoints().length || r.nearestSegment(s.x, s.z) >= i - 1);
			if (!passed) {
				break;
			}
			wp++;
		}
		return wp;
	}

	private static boolean airborne(PhysicsSimulator.State s) {
		return !s.onGround && !s.inWater && !s.climbing;
	}

	/** One tick of a move: the view turns toward the heading through the camera's spring, and the keys go the heading's way. */
	private static Controls realize(PhysicsSimulator.State s, Look look, float heading, Mode mode, Request request) {
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		// H9: in the air the view stays near the way the body travels (MovementOptimizer.airView); the keys go the heading's way.
		float rate = CameraController.nextYawRate(look.yaw, look.rate, MovementOptimizer.airView(heading, s), speed, request.maxTurn(), request.turnSpeed());
		float yaw = look.yaw + rate;
		look.rate = rate;
		look.yaw = yaw;
		if (mode == Mode.COAST) {
			return Controls.idle(yaw);
		}
		if (mode == Mode.BRAKE) {
			if (MovementOptimizer.forwardOnly || s.vx * s.vx + s.vz * s.vz < 1.0E-4) {
				return Controls.idle(yaw);
			}
			float travelling = (float) (Mth.atan2(-s.vx, s.vz) * Mth.RAD_TO_DEG);
			int keys = MovementOptimizer.chooseKeys(Mth.wrapDegrees(travelling + 180.0F - yaw), 4);
			look.keys = keys;
			return new Controls(yaw, Math.abs(keys) <= 1, Math.abs(keys) >= 3, keys <= -1 && keys >= -3, keys >= 1 && keys <= 3, false, false);
		}
		// H6: on plain going the walker travels the way it faces; where the route steps up or down by more than a block
		// (MovementOptimizer.openGoing), in water and on a climb it has all eight key directions, as before.
		boolean facing = MovementOptimizer.FACE_TRAVEL && request.open() && !s.inWater && !s.climbing;
		if (MovementOptimizer.forwardOnly) {
			// W alone: the view does all the steering, as a hand mining does.
			// The hand on the mouse is never quite steady: the view aims a degree or two either side of the way, by where the
			// player is (so a plan knows it ahead), wandering a little as they go.
			heading += MovementOptimizer.handWobble(s.x, s.z);
			int ahead = MovementOptimizer.chooseKeysFacing(Mth.wrapDegrees(heading - yaw), look.keys);
			if (speed < 0.12 && Math.abs(Mth.wrapDegrees(heading - yaw)) > FORWARD_TURN_FIRST) {
				// Standing, the view comes round before W goes down, as a hand turns away from a cactus it stopped at
				// (s47: stood facing one, every plan that held W at once ran into it).
				ahead = MovementOptimizer.NO_KEYS;
			} else if (holdingOn && speed >= 0.12) {
				// The search with W held (solvePlayed) holds it through a U-turn too, the way behind the view: the turn is a wide
				// arc at a run, not a stop to come round (v3: let go every third tick of a turn at the field's east edge, 3 b/s).
				ahead = 0;
			}
			look.keys = ahead == MovementOptimizer.NO_KEYS ? ahead : 0;
			return ahead == MovementOptimizer.NO_KEYS ? Controls.idle(yaw) : new Controls(yaw, true, false, false, false, mode == Mode.JUMP, true);
		}
		int keys = facing ? MovementOptimizer.chooseKeysFacing(Mth.wrapDegrees(heading - yaw), look.keys) : MovementOptimizer.chooseKeys(Mth.wrapDegrees(heading - yaw), look.keys);
		if (!facing && Math.abs(keys) >= 2 && MovementOptimizer.standingAtStart(request.path(), s)) {
			// H9: standing at the route's start it turns to its way first, on any going.
			keys = MovementOptimizer.NO_KEYS;
		}
		look.keys = keys;
		if (keys == MovementOptimizer.NO_KEYS) {
			// H6: the way to go is behind the view. Nothing is held, and nothing jumped, until it has come round.
			return Controls.idle(yaw);
		}
		boolean forward = Math.abs(keys) <= 1;
		boolean back = Math.abs(keys) >= 3;
		boolean right = keys >= 1 && keys <= 3;
		boolean left = keys <= -1 && keys >= -3;
		boolean jump = mode == Mode.JUMP;
		if (jump && facing && s.onGround && speed > 0.1
			&& Math.abs(Mth.wrapDegrees((float) (Mth.atan2(-s.vx, s.vz) * Mth.RAD_TO_DEG) - yaw)) > 60.0F) {
			// H6: no jump while the body is still sliding across or against the view (h7-tours-rt: sprint jumps 98 and 108
			// degrees off the view at the turn into a new leg). It jumps once it travels the way it faces.
			jump = false;
		}
		if (jump && back && MovementOptimizer.FACE_TRAVEL && s.onGround && !s.inWater && !s.climbing) {
			// H6: and no jump off the ground on a back key anywhere, plain going or not (h11-tours-rt: three jumps up a ledge
			// behind the view on S+D in the Dwarven Mines, the "jumping backwards facing the other way" of 2026-12-11). A step
			// back is still a step back; the jump waits for the view.
			jump = false;
		}
		return new Controls(yaw, forward, back, left, right, jump, forward);
	}

	private static boolean unsafe(PhysicsSimulator.State s, Request r, Level level, PhysicsSimulator sim) {
		return unsafeReason(s, r, level, sim) != 0;
	}

	/** Why a state is unsafe, for the search's telemetry (REJECT_NAMES), or 0. */
	private static int unsafeReason(PhysicsSimulator.State s, Request r, Level level, PhysicsSimulator sim) {
		if (s.inWater || s.climbing) {
			return 1;
		}
		if (s.y < level.getMinY() || s.y < r.lowest() - BELOW_ROUTE) {
			return 2;
		}
		if (!sim.isLoaded(s.x, s.z)) {
			return 3;
		}
		TimeField guide = r.guide();
		if (guide == null) {
			if (corridorDistance(r.corridor(), s.x, s.z) > r.width()) {
				return 4;
			}
		} else if (Double.isNaN(guide.ticks(s.x, s.y, s.z))) {
			// GUIDE: the guidance field is the bounds (its band either side of the route, level by level). Standing where it
			// has no value is out: such a place could only be priced by the straight line on, too cheap where the field's way
			// goes round (g2-smoke, caverns-down-l4-to-l5: a plan up a ledge over the route ran 21 blocks off the field). In the
			// air the window's corridor still holds, so flights over gaps stay; a search starting off the field keeps the
			// corridor rule on the ground too, to get back.
			if (OFF_FIELD_OUT && s.onGround && !Double.isNaN(guide.ticks(r.start().x, r.start().y, r.start().z))) {
				return 9;
			}
			// G2f: a flight that comes down on the field is bounded by the field, not by the route's line.
			boolean landsOnField = AIR_START_GUIDED && !s.onGround && !Double.isNaN(flightOn(s, r.gravity(), r.verticalDrag(), guide));
			if (!landsOnField && corridorDistance(r.corridor(), s.x, s.z) > r.width()) {
				return 4;
			}
		}
		if (WorldScanner.bodyTouchesHazard(level, s.x, s.y, s.z, r.hazardMargin())) {
			return 5;
		}
		BlockPos feet = BlockPos.containing(s.x, s.y, s.z);
		if (s.onGround && WorldScanner.isHazard(level.getBlockState(feet.below()))) {
			return 6;
		}
		boolean side = s.horizontalCollision && (WorldScanner.isHazard(level.getBlockState(feet.east())) || WorldScanner.isHazard(level.getBlockState(feet.west()))
			|| WorldScanner.isHazard(level.getBlockState(feet.north())) || WorldScanner.isHazard(level.getBlockState(feet.south())));
		return side ? 6 : 0;
	}

	private static final String[] REJECT_NAMES = {"-", "water", "below", "unloaded", "corridor", "hazard", "hazardContact", "fall", "level", "offField"};
	/** GUIDE: standing off the guidance field is unsafe (reason 9, offField); PATHWALKER_GUIDANCE_OFF_FIELD=0 turns it off. */
	private static final boolean OFF_FIELD_OUT = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_OFF_FIELD"));
	/**
	 * G2f: a search starting in the air where the field has no value keeps the field when the flight comes down on it, and
	 * states in such flights are bounded by the field, not the route's corridor. PATHWALKER_GUIDANCE_AIR_START=0 turns it off.
	 */
	private static final boolean AIR_START_GUIDED = !"0".equals(System.getenv("PATHWALKER_GUIDANCE_AIR_START"));

	private static double corridorDistance(double[] corridor, double x, double z) {
		double best = Double.POSITIVE_INFINITY;
		if (corridor.length == 2) {
			return Math.hypot(x - corridor[0], z - corridor[1]);
		}
		for (int i = 0; i + 3 < corridor.length; i += 2) {
			double ax = corridor[i], az = corridor[i + 1], bx = corridor[i + 2], bz = corridor[i + 3];
			double dx = bx - ax, dz = bz - az;
			double length = dx * dx + dz * dz;
			double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
			best = Math.min(best, Math.hypot(x - (ax + t * dx), z - (az + t * dz)));
		}
		return best;
	}

	/** The game's yaw for facing along (dx, dz): it looks along (-sin yaw, cos yaw). */
	private static float yawToward(double dx, double dz) {
		return (float) Math.toDegrees(Math.atan2(-dx, dz));
	}

	// ---------------------------------------------------------------- the search

	private static final class Node {
		final PhysicsSimulator.State s = new PhysicsSimulator.State();
		final Look look = new Look();
		double g;
		double f;
		/** The estimate of ticks left from here (0 at the goal). */
		double h;
		/** Ticks from the search's start. */
		int elapsed;
		/** The next of the request's waypoints not yet passed. */
		int wp;
		/** Ticks against a wall in the move that led here. */
		int scrapes;
		/** Q9: ticks on the ground against a wall by the game's reading (SLIDE_COST). */
		int slides;
		/** H1: ticks on the ground nearer a wall than need be, each by how much (NEAR_COST). */
		double near;
		/** What the move that led here cost in view turning and key changes, in ticks. */
		double calm;
		Node parent;
		float heading;
		Mode mode;
		int ticks;
		double peakY;
		boolean goal;
		/** The goal is having passed PASS_STOPS waypoints, not the window's goal: weighed by its estimate. */
		boolean pass;
	}

	private static synchronized ExecutorService searchThread() {
		if (searchThread == null) {
			searchThread = Executors.newSingleThreadExecutor(r -> {
				Thread t = new Thread(r, "pathwalker-trajectory");
				t.setDaemon(true);
				return t;
			});
		}
		return searchThread;
	}

	private static synchronized ExecutorService workers() {
		if (workers == null) {
			AtomicInteger count = new AtomicInteger();
			workers = Executors.newFixedThreadPool(THREADS, r -> {
				Thread t = new Thread(r, "pathwalker-trajectory-" + count.incrementAndGet());
				t.setDaemon(true);
				return t;
			});
		}
		return workers;
	}

	/**
	 * On W alone (a module's walk) the search first has only plans that keep W down on the ground; letting go (a coast, a
	 * brake) is searched only where none is found, as where a cactus is ahead. Letting go had only a cost, and was chosen at
	 * every bend sharper than a sprint turns: "It should not slow down at all or stop" (the user; f1: all ten slowdowns of
	 * a 90 s run were let-gos at such bends).
	 */
	private static final boolean FORWARD_HOLD_FIRST = !"0".equals(System.getenv("PATHWALKER_FORWARD_HOLD_FIRST"));
	/** Set on the search thread while it searches with W held on the ground. */
	private static volatile boolean holdingOn;
	private static final AtomicInteger letGoSearches = new AtomicInteger();

	private static Answer solvePlayed(Request request, Supplier<PhysicsSimulator> newSimulator, Level level) throws Exception {
		if (!MovementOptimizer.forwardOnly || !FORWARD_HOLD_FIRST) {
			return solve(request, newSimulator, level, PLAYED);
		}
		Answer held;
		holdingOn = true;
		try {
			held = solve(request, newSimulator, level, PLAYED);
		} finally {
			holdingOn = false;
		}
		if (held.plan() != null && "found".equals(held.status())) {
			return held;
		}
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-letgo] req=%d with W held: %s; searched again with letting go (%d so far)",
			request.id(), held.status(), letGoSearches.incrementAndGet()));
		Answer free = solve(request, newSimulator, level, PLAYED);
		return free.plan() != null || held.plan() == null ? free : held;
	}

	private static Answer solve(Request asked, Supplier<PhysicsSimulator> newSimulator, Level level, Variant variant) throws Exception {
		Answer field = solve(asked, newSimulator, level, variant, true);
		SearchView fieldView = takeBuiltView();
		boolean fieldSearch = FIELD_MODE && !(GUIDE && asked.guide() == null);
		if (!FIELD_MODE || FIELD_TRUST <= 0.0 || GUIDE && asked.guide() == null) {
			publish(variant, fieldView == null ? null : fieldView.played(fieldSearch ? "field" : "waypoints", List.of(), null));
			return field;
		}
		Plan p = field.plan();
		// E16j/E16k: how far along the route's line the field's plan takes the player (FIELD_ON, FIELD_BACK).
		double on = Double.NaN;
		if (p != null && !p.after.isEmpty()) {
			PhysicsSimulator.State end = p.after.get(p.after.size() - 1);
			on = asked.routeAlong(end.x, end.y, end.z) - asked.routeAlong(p.start.x, p.start.y, p.start.z);
		}
		boolean trusted = p != null && "found".equals(field.status()) && (p.fieldAtTarget || p.fieldGain >= FIELD_TRUST)
			&& !(FIELD_BACK > 0.0 && on < -FIELD_BACK);
		if (trusted) {
			publish(variant, fieldView == null ? null : fieldView.played("field", List.of(), null));
			return field;
		}
		// Why the field's plan isn't trusted, for the views.
		String distrust = p == null ? "field search " + field.status()
			: !"found".equals(field.status()) ? String.format(java.util.Locale.ROOT, "field search %s (a partial end)", field.status())
			: FIELD_BACK > 0.0 && on < -FIELD_BACK ? String.format(java.util.Locale.ROOT, "goes %.1f blocks back along the route", -on)
			: String.format(java.util.Locale.ROOT, "gains %.2f field ticks a tick, under %.2f", p.fieldGain, FIELD_TRUST);
		fieldDistrusted.incrementAndGet();
		Answer route = solve(asked, newSimulator, level, variant, false);
		SearchView routeView = takeBuiltView();
		boolean drop = route.plan() == null && FIELD_DROP && p != null && !"cancelled".equals(route.status())
			&& !(FIELD_DROP_LOW_GAIN_ONLY && (p.fieldAtTarget || p.fieldGain >= FIELD_TRUST));
		boolean back = route.plan() == null && !drop && FIELD_ON > 0.0 && p != null && !"cancelled".equals(route.status())
			&& !(on >= FIELD_ON);
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[field-goals] req=%d distrusted (%s, gain %.2f a tick): waypoints %s, %d states, %.0f ms; %s played, route %+.1f blocks",
			asked.id(), field.status(), p == null ? Double.NaN : p.fieldGain, route.status(), route.expanded(), route.millis(),
			route.plan() != null ? "waypoints'" : drop ? "nothing" : back ? "nothing (not on along the route)" : "the field's", on));
		if (back) {
			fieldBack.incrementAndGet();
			drop = true;
		}
		if (drop) {
			fieldDropped.incrementAndGet();
			publish(variant, fieldView == null ? null : fieldView.notPlayed("nothing (movement planner)", distrust + "; waypoint search " + route.status()));
			return new Answer(route.request(), null, "limit".equals(route.status()) ? "limit" : "failed", field.expanded() + route.expanded(), field.millis() + route.millis());
		}
		if (route.plan() == null) {
			publish(variant, fieldView == null ? null : fieldView.played("field, played though distrusted (waypoint search " + route.status() + ")", List.of(), distrust));
			return field;
		}
		publish(variant, routeView == null ? null : routeView.played("waypoints", fieldView == null ? List.of() : fieldView.chosen(), "field plan: " + distrust));
		return new Answer(route.request(), route.plan(), route.status(), field.expanded() + route.expanded(), field.millis() + route.millis());
	}

	/** The played search's view goes to the renderer; benches' searches don't. */
	private static void publish(Variant variant, SearchView view) {
		if (view != null && variant == PLAYED) {
			lastView = view;
		}
	}

	private static Answer solve(Request asked, Supplier<PhysicsSimulator> newSimulator, Level level, Variant variant, boolean useField) throws Exception {
		long started = System.nanoTime();
		Request r = asked.widened(widthFor(asked, variant.width()));
		ThreadLocal<PhysicsSimulator> simulators = ThreadLocal.withInitial(newSimulator);
		PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> a.f != b.f ? Double.compare(a.f, b.f) : Double.compare(b.g, a.g));
		LongOpenHashSet closed = new LongOpenHashSet();
		Node start = new Node();
		start.s.copyFrom(r.start());
		start.look.copyFrom(r.look());
		start.peakY = r.start().y;
		TimeField v = !useField ? null : GUIDE ? r.guide() : FIELD_GOALS ? CostToGo.build(new WorldScanner(level, 1.8, true), level.getMinY(), level.getMaxY(), r.corridor(), r.corridorY(), r.width(),
			r.goal(), GOAL_RADIUS, r.topSpeed(), FIELD_AIR_SPEED, FIELD_UP, FIELD_DOWN, 8, 6) : null;
		double weight = v != null ? FIELD_WEIGHT : variant.weight();
		start.wp = v != null ? 0 : advance(0, start.s, r);
		// Q12: the blocks, for flights carried on (one scanner a search: its cache is its own).
		WorldScanner blocks = v != null && (AIR_WALLS && AIR_LANDING || FIELD_ROOFS) ? new WorldScanner(level, 1.8, true) : null;
		WorldScanner walls = AIR_WALLS && AIR_LANDING ? blocks : null;
		// Q13: the field as the search's own thread reads it (v itself goes to the workers: the scanner's cache is one thread's).
		TimeField underRoofs = v != null && blocks != null && FIELD_ROOFS ? new Roofed(v, blocks) : v;
		// Q18: and a body on a block's edge is on that block.
		TimeField seen = underRoofs;
		boolean roofsOut = underRoofs != v && ROOFS_OUT && OFF_FIELD_OUT && GUIDE && !Double.isNaN(seen.ticks(r.start().x, r.start().y, r.start().z));
		int roofed = 0;
		double offBase = v != null && GUIDE ? offFieldBase(start.s, r, v, seen, walls) : Double.NaN;
		start.h = v != null ? fieldEstimate(start.s, r, seen, walls, offBase) : estimate(start.s, start.wp, r, variant);
		start.f = weight * start.h;
		double[] ahead = END_SPEED > 0.0 ? aheadOfGoal(r) : null;
		// FIELD_GOALS: the best end expanded so far (on the ground, long enough, by its cost and the field's on from it).
		Node bestEnd = null;
		double bestEndCost = Double.POSITIVE_INFINITY;
		int missing = 0;
		Node partial = null;
		// Telemetry: why moves were thrown out, duplicates, how many states shared a position, how far the search got.
		long[] rejected = new long[REJECT_NAMES.length];
		// G3 views: a sample of the rejected states (x, y, z, reason), kept evenly over the search (reservoir sampling).
		float[] sample = exportView ? new float[VIEW_REJECTS * 4] : null;
		int sampled = 0;
		long rejectSeen = 0;
		long sampleRandom = 0x9E3779B97F4A7C15L;
		long generated = 0;
		long duplicatePush = 0;
		long duplicatePop = 0;
		LongOpenHashSet positions = new LongOpenHashSet();
		double bestH = start.h;
		int bestWp = start.wp;
		Node best = start;
		int nearGoal = 0;
		int[] standing = new int[3];
		int deepest = 0;
		open.add(start);
		int expanded = 0;
		Node goal = null;
		String status = "failed";
		List<Node> batch = new ArrayList<>(THREADS);
		boolean refining = v != null && GUIDE && FIELD_REFINE > 0.0;
		int refineUntil = -1;
		Node firstEnd = null;
		search:
		while (true) {
			if (Thread.currentThread().isInterrupted()) {
				status = "cancelled";
				break;
			}
			if (refineUntil >= 0 && expanded >= refineUntil) {
				break;
			}
			batch.clear();
			while (batch.size() < THREADS) {
				Node node = open.poll();
				if (node == null) {
					break;
				}
				if (node.goal && refining) {
					// GUIDE: keep the cheapest end, and search on a while for a cheaper one.
					if (goal == null || node.f < goal.f) {
						goal = node;
					}
					if (firstEnd == null) {
						firstEnd = node;
						refineUntil = expanded + Mth.clamp((int) Math.ceil(expanded * FIELD_REFINE), FIELD_REFINE_MIN, FIELD_REFINE_MAX);
					}
					status = "found";
					continue;
				}
				if (node.goal) {
					if (batch.isEmpty()) {
						goal = node;
						status = "found";
						break search;
					}
					open.add(node);
					break;
				}
				if (!closed.add(key(node.s, node.look, node.wp, variant.coarse())) && node != start) {
					duplicatePop++;
					continue;
				}
				if (expanded >= (!useField && FIELD_MODE && FIELD_RESEARCH > 0 ? Math.min(MAX_EXPANSIONS, FIELD_RESEARCH) : MAX_EXPANSIONS)) {
					status = goal != null ? "found" : "limit";
					break search;
				}
				expanded++;
				batch.add(node);
				positions.add(key(node.s, node.look, node.wp, variant.coarse()) & POSITION_BITS);
				if (node.wp > bestWp || node.wp == bestWp && node.h < bestH) {
					bestWp = node.wp;
					bestH = node.h;
					best = node;
				}
				deepest = Math.max(deepest, node.elapsed);
				if (node.wp >= r.waypoints().length && node.h < 3.0) {
					nearGoal++;
				}
				// States standing by the goal that weren't goals: within GOAL_RADIUS + 1 on its level (0), of them with other
				// waypoints passed than the window's (1), and a step below it, 0.6 to 1.6 down (2).
				if (node.s.onGround && Math.hypot(node.s.x - r.goal().x, node.s.z - r.goal().z) <= GOAL_RADIUS + 1.0) {
					double dy = node.s.y - r.goal().y;
					if (Math.abs(dy) <= 0.6) {
						standing[0]++;
						standing[1] += node.wp != r.waypoints().length ? 1 : 0;
					} else if (dy < -0.6 && dy >= -1.6) {
						standing[2]++;
					}
				}
				if (v != null && node.s.onGround && !node.s.inWater && node.elapsed >= FIELD_PARTIAL_TICKS && node.h <= start.h - FIELD_PARTIAL_GAIN) {
					double cost = node.g + node.h + FIELD_SPEED_TICKS * fieldShortfall(node.s, v, r);
					if (cost < bestEndCost) {
						bestEndCost = cost;
						bestEnd = node;
					}
				}
				if (PARTIAL && node.s.onGround && node.elapsed >= PARTIAL_MIN_TICKS && node.h <= start.h - PARTIAL_MIN_GAIN
					&& (partial == null || node.h < partial.h)) {
					partial = node;
				}
			}
			if (batch.isEmpty()) {
				break;
			}
			List<Node> parents = new ArrayList<>();
			List<float[]> moves = new ArrayList<>();
			for (Node node : batch) {
				for (float[] move : moves(node, r, v)) {
					parents.add(node);
					moves.add(move);
				}
			}
			Node[] children = new Node[moves.size()];
			int[] reasons = new int[moves.size()];
			float[] rejectAt = sample != null ? new float[moves.size() * 3] : null;
			generated += moves.size();
			int parts = Math.min(THREADS, children.length);
			List<Callable<Void>> tasks = new ArrayList<>(parts);
			for (int p = 0; p < parts; p++) {
				int a = children.length * p / parts, b = children.length * (p + 1) / parts;
				tasks.add(() -> {
					PhysicsSimulator own = simulators.get();
					for (int i = a; i < b; i++) {
						float[] move = moves.get(i);
						children[i] = simulate(parents.get(i), move[0], Mode.values()[(int) move[1]], own, r, level, reasons, i, rejectAt, variant, v);
					}
					return null;
				});
			}
			for (Future<Void> part : workers().invokeAll(tasks)) {
				part.get();
			}
			for (int i = 0; i < children.length; i++) {
				Node child = children[i];
				if (child == null) {
					rejected[reasons[i]]++;
					if (sample != null) {
						rejectSeen++;
						int slot = sampled;
						if (sampled >= VIEW_REJECTS) {
							sampleRandom = sampleRandom * 6364136223846793005L + 1442695040888963407L;
							slot = (int) Long.remainderUnsigned(sampleRandom >>> 1, rejectSeen);
						} else {
							sampled++;
						}
						if (slot < VIEW_REJECTS) {
							sample[slot * 4] = rejectAt[i * 3];
							sample[slot * 4 + 1] = rejectAt[i * 3 + 1];
							sample[slot * 4 + 2] = rejectAt[i * 3 + 2];
							sample[slot * 4 + 3] = reasons[i];
						}
					}
					continue;
				}
				// Q13: standing on a roof over the field is standing off the field.
				if (roofsOut && child.s.onGround && Double.isNaN(seen.ticks(child.s.x, child.s.y, child.s.z)) && !Double.isNaN(v.ticks(child.s.x, child.s.y, child.s.z))) {
					rejected[9]++;
					roofed++;
					continue;
				}
				child.g = parents.get(i).g + child.ticks + COLLISION_COST * child.scrapes + SLIDE_COST * child.slides + NEAR_COST * child.near + child.calm;
				child.elapsed = parents.get(i).elapsed + child.ticks;
				if (v != null) {
					child.h = fieldEstimate(child.s, r, seen, walls, offBase);
					if (Double.isNaN(seen.ticks(child.s.x, child.s.y, child.s.z))) {
						missing++;
					}
				}
				if (child.goal && !child.pass) {
					child.f = v != null ? child.g + child.h + FIELD_SPEED_TICKS * fieldShortfall(child.s, v, r)
						: child.g + (ahead == null ? 0.0 : END_SPEED * endSpeedShortfall(child.s, ahead, r.topSpeed()));
				} else {
					if (closed.contains(key(child.s, child.look, child.wp, variant.coarse()))) {
						duplicatePush++;
						continue;
					}
					if (v == null) {
						child.h = estimate(child.s, child.wp, r, variant);
					}
					child.f = child.g + weight * child.h;
				}
				open.add(child);
			}
		}
		double millis = (System.nanoTime() - started) / 1.0E6;
		logStats(r, goal != null ? "found" : partial != null && "limit".equals(status) ? "partial" : status, expanded, generated, duplicatePop, duplicatePush, positions.size(), open.size(),
			rejected, start.h, bestH, bestWp, deepest, millis, goal == null ? -1 : goal.elapsed, variant, goal == null ? -1.0 : goal.g, best, nearGoal, goal, standing);
		if (goal == null && partial != null && "limit".equals(status)) {
			goal = partial;
			status = "partial";
		}
		boolean atTarget = false;
		if (v != null) {
			if (goal == null && bestEnd != null && "limit".equals(status)) {
				goal = bestEnd;
				status = "partial";
				fieldPartials.incrementAndGet();
			} else if (goal != null) {
				atTarget = Math.abs(goal.s.y - r.goal().y) <= 0.6 && Math.hypot(goal.s.x - r.goal().x, goal.s.z - r.goal().z) <= GOAL_RADIUS;
				(atTarget ? fieldTargets : fieldEnds).incrementAndGet();
			}
			if (firstEnd != null && goal != firstEnd) {
				fieldRefined.incrementAndGet();
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[field-refine] req=%d first end %.1f (%d ticks, %s), played %.1f (%d ticks, %s), %d states",
					r.id(), firstEnd.f, firstEnd.elapsed, firstEnd.s.onGround && firstEnd.elapsed > 0 ? "on" : "-", goal.f, goal.elapsed, goal.s.onGround ? "on" : "-", expanded));
			}
			com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[field-goals] req=%d %s field %.1f ms %d cells %d reached, start %.1f, end %s, %d off the field, %d on roofs",
				r.id(), status, v instanceof CostToGo c ? c.millis : 0.0, v instanceof CostToGo c ? c.cells : 0, v instanceof CostToGo c ? c.reached : 0, start.h,
				goal == null ? "-" : String.format("%.1f after %d ticks (%s, %.2f %.2f %.2f, v %.2f)", goal.h, goal.elapsed, atTarget ? "target" : "partial".equals(status) ? "partial" : "horizon",
					goal.s.x, goal.s.y, goal.s.z, Math.hypot(goal.s.vx, goal.s.vz)), missing, roofed));
		}
		if (goal == null) {
			com.pathwalker.PathWalkerClient.LOGGER.info("[trajectory] search {} after {} states, {} ms: from {} {} {} (v {} {} {}, {}) to {} {} {}, {} waypoints", status, expanded,
				String.format("%.0f", millis), String.format("%.2f", r.start().x), String.format("%.2f", r.start().y), String.format("%.2f", r.start().z),
				String.format("%.3f", r.start().vx), String.format("%.3f", r.start().vy), String.format("%.3f", r.start().vz), r.start().onGround ? "ground" : "air",
				r.goal().x, r.goal().y, r.goal().z, r.waypoints().length);
			if (sample != null) {
				BUILT_VIEW.set(buildView(r, status, null, null, open, sample, sampled, rejected));
			}
			return new Answer(r, null, status, expanded, millis);
		}
		List<Node> chain = new ArrayList<>();
		for (Node n = goal; n.parent != null; n = n.parent) {
			chain.add(0, n);
		}
		// Played through again for the plan's ticks, exactly as the search simulated them.
		Plan plan = new Plan(r.startTick(), r.start(), r.look(), "search");
		if (v != null) {
			plan.fieldGain = goal.elapsed > 0 ? (start.h - goal.h) / goal.elapsed : 0.0;
			plan.fieldAtTarget = atTarget;
		}
		PhysicsSimulator sim = newSimulator.get();
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(r.start());
		Look look = new Look();
		look.copyFrom(r.look());
		int wp = advance(0, s, r);
		// What navigation counts as passed under field goals: the waypoints the plan passed as it flew (advance), and on every
		// tick it stands on the ground, those behind the player (passedOnField), whatever the plan's later ticks do.
		int fieldPassed = -1;
		for (Node n : chain) {
			for (int tick = 0; tick < n.ticks; tick++) {
				Controls c = realize(s, look, n.heading, n.mode, r);
				sim.step(s, c);
				wp = advance(wp, s, r);
				if (v != null && s.onGround) {
					fieldPassed = Math.max(fieldPassed, passedOnField(s, r, v));
				}
				plan.add(c, s, look, Math.max(wp == 0 ? -1 : r.stop(wp - 1), fieldPassed));
			}
		}
		if (v != null) {
			if (atTarget) {
				plan.goal = r.goal();
			}
		} else if ("found".equals(status) && !goal.pass) {
			plan.goal = r.goal();
			// A shortcut to the goal (SHORTCUTS): standing at it, the player is past every waypoint of the window.
			if (wp < r.waypoints().length && !plan.passed.isEmpty()) {
				shortcuts.incrementAndGet();
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[trajectory-shortcut] req=%d start=%d end=%d passed %d of %d waypoints, goal %.2f %.2f %.2f",
					r.id(), plan.startTick, plan.endTick(), wp, r.waypoints().length, r.goal().x, r.goal().y, r.goal().z));
				plan.passed.set(plan.passed.size() - 1, r.waypoints()[r.waypoints().length - 1]);
			}
		}
		if (v != null && FIELD_GAIN_LANDING && !r.start().onGround && !plan.after.isEmpty()) {
			int n = plan.after.size();
			PhysicsSimulator.State end = plan.after.get(n - 1);
			double endTicks = seen.ticks(end.x, end.y, end.z);
			for (int i = 0; i < n - FIELD_GAIN_MIN_TICKS && !Double.isNaN(endTicks); i++) {
				PhysicsSimulator.State landed = plan.after.get(i);
				double here = !landed.onGround || landed.inWater || landed.climbing ? Double.NaN : seen.ticks(landed.x, landed.y, landed.z);
				if (Double.isNaN(here)) {
					continue;
				}
				double gain = (here - endTicks) / (n - 1 - i);
				if (gain >= FIELD_TRUST != plan.fieldGain >= FIELD_TRUST) {
					fieldGainLanding.incrementAndGet();
					com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[field-gain] req=%d %.2f a tick from where it lands (tick %d, %.1f at %.2f %.2f %.2f, to %.1f), %.2f by the start in the air (%.1f)",
						r.id(), gain, i + 1, here, landed.x, landed.y, landed.z, endTicks, plan.fieldGain, start.h));
				}
				plan.fieldGain = gain;
				break;
			}
		}
		if (v != null && "found".equals(status) && !atTarget) {
			double[] cut = new double[2];
			int keep = gainingTicks(plan, seen, sim, cut);
			if (keep >= 0) {
				int had = plan.after.size();
				PhysicsSimulator.State at = keep == 0 ? plan.start : plan.after.get(keep - 1), end = plan.after.get(had - 1);
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[field-cut] req=%d plan of %d ticks %s: field %.1f at %.2f %.2f %.2f (v %.2f), %.1f at its end %.2f %.2f %.2f",
					r.id(), had, keep == 0 ? "gains nothing from its start" : "cut after " + keep, cut[0], at.x, at.y, at.z, Math.hypot(at.vx, at.vz), cut[1], end.x, end.y, end.z));
				if (keep == 0) {
					fieldCutAway.incrementAndGet();
					plan.fieldGain = 0.0;
				} else {
					fieldCuts.incrementAndGet();
					plan.controls.subList(keep, had).clear();
					plan.after.subList(keep, had).clear();
					plan.looks.subList(keep, had).clear();
					plan.passed.subList(keep, had).clear();
					// What is left ends at the best place the plan stands on: it is played, whatever its gain so far came to.
					plan.fieldGain = Math.max(plan.fieldGain, FIELD_TRUST);
				}
			}
		}
		if (plan != null && "found".equals(status) && END_RESTS && !plan.after.isEmpty()) {
			PhysicsSimulator.State end = plan.after.get(plan.after.size() - 1);
			if (end.onGround && Math.hypot(end.vx, end.vz) < END_REST_SPEED && !restsSafely(end, plan.controls.get(plan.controls.size() - 1).yaw(), r, level, sim)) {
				endSlides.incrementAndGet();
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[end-slides] req=%d plan of %d ticks dropped: it ends at %.2f %.2f %.2f, %.2f blocks a tick, and slides from there into an unsafe fall",
					r.id(), plan.after.size(), end.x, end.y, end.z, Math.hypot(end.vx, end.vz)));
				plan.fieldGain = 0.0;
				plan.fieldAtTarget = false;
			}
		}
		if (plan != null && "found".equals(status)) {
			int keep = beforeSpotHop(plan, sim);
			if (keep >= 0) {
				int had = plan.after.size();
				PhysicsSimulator.State at = keep == 0 ? plan.start : plan.after.get(keep - 1);
				spotHops.incrementAndGet();
				com.pathwalker.PathWalkerClient.LOGGER.info(String.format("[spot-hop] req=%d plan of %d ticks %s: a jump at %.2f %.2f %.2f comes down where it took off, or where walking is sooner",
					r.id(), had, keep < FIELD_CUT_MIN_PLAYED ? "dropped" : "cut after " + keep, at.x, at.y, at.z));
				if (keep < FIELD_CUT_MIN_PLAYED) {
					// Nothing worth playing before the hop: the plan gains nothing, and is dropped as any plan that barely moves.
					plan.fieldGain = 0.0;
					plan.fieldAtTarget = false;
				} else {
					plan.controls.subList(keep, had).clear();
					plan.after.subList(keep, had).clear();
					plan.looks.subList(keep, had).clear();
					plan.passed.subList(keep, had).clear();
					plan.fieldAtTarget = false;
					// Its gain is that of what is left: from the first place it stands on to where it now ends.
					if (v != null) {
						double endTicks = seen.ticks(at.x, at.y, at.z);
						for (int i = -1; i < keep - 1 && !Double.isNaN(endTicks); i++) {
							PhysicsSimulator.State stood = i < 0 ? plan.start : plan.after.get(i);
							double here = !stood.onGround || stood.inWater || stood.climbing ? Double.NaN : seen.ticks(stood.x, stood.y, stood.z);
							if (!Double.isNaN(here)) {
								plan.fieldGain = (here - endTicks) / (keep - 1 - i);
								break;
							}
						}
					}
				}
			}
		}
		if (sample != null) {
			BUILT_VIEW.set(buildView(r, status, goal, plan, open, sample, sampled, rejected));
		}
		return new Answer(r, plan, status, expanded, millis);
	}

	/** The x, z and y parts of a cell key: the position alone. */
	private static final long POSITION_BITS = (1L << 43) - 1;

	private static void logStats(Request r, String status, int expanded, long generated, long duplicatePop, long duplicatePush, int cells, int open,
		long[] rejected, double startH, double bestH, int bestWp, int deepest, double millis, int planTicks, Variant variant, double cost, Node best,
		int nearGoal, Node goal, int[] standing) {
		StringBuilder why = new StringBuilder();
		for (int i = 1; i < rejected.length; i++) {
			if (rejected[i] > 0) {
				why.append(why.length() == 0 ? "" : ",").append(REJECT_NAMES[i]).append(":").append(rejected[i]);
			}
		}
		double route = 0.0;
		double[] c = r.corridor();
		for (int i = 0; i + 3 < c.length; i += 2) {
			route += Math.hypot(c[i + 2] - c[i], c[i + 3] - c[i + 1]);
		}
		int ledges = 0;
		for (boolean ledge : r.isLedge()) {
			ledges += ledge ? 1 : 0;
		}
		// How far the plan strays from the route's line, at the end of each move: the furthest, and how many moves end within a
		// quarter block of the corridor's edge or outside the old 1.5. Says whether the width binds.
		double side = 0.0;
		int edge = 0;
		int wide = 0;
		int moves = 0;
		for (Node n = goal; n != null && n.parent != null; n = n.parent) {
			double d = corridorDistance(r.corridor(), n.s.x, n.s.z);
			side = Math.max(side, d);
			edge += d > r.width() - 0.25 ? 1 : 0;
			wide += d > CORRIDOR_WIDTH ? 1 : 0;
			moves++;
		}
		PhysicsSimulator.State s = r.start();
		com.pathwalker.PathWalkerClient.LOGGER.info(String.format(
			"[trajectory-stats] req=%d variant=%s status=%s cost=%.2f ahead=%.1f fieldMs=%.2f fieldStart=%.1f expanded=%d generated=%d dupPop=%d dupPush=%d cells=%d open=%d rejected=%s startH=%.1f bestH=%.1f wp=%d/%d ledges=%d drops=%d deepest=%d planTicks=%d ms=%.0f straight=%.1f route=%.1f rise=%.2f speed=%.2f %s at %.2f %.2f %.2f to %.2f %.2f %.2f",
			r.id(), variant.name(), status, cost, r.routeAhead(), r.field().millis, r.field().distance(s.x, s.y, s.z), expanded, generated, duplicatePop, duplicatePush, cells, open, why.length() == 0 ? "-" : why, startH, bestH, bestWp, r.waypoints().length, ledges,
			r.waypoints().length - ledges, deepest, planTicks, millis, Math.hypot(r.goal().x - s.x, r.goal().z - s.z), route, r.goal().y - s.y,
			Math.sqrt(s.vx * s.vx + s.vz * s.vz), s.onGround ? "ground" : "air", s.x, s.y, s.z, r.goal().x, r.goal().y, r.goal().z)
			+ String.format(" best %.2f %.2f %.2f v %.2f %.2f %.2f %s t=%d g=%.1f nearGoal=%d side=%.2f edge=%d wide=%d moves=%d stand=%d/%d/%d", best.s.x, best.s.y, best.s.z, best.s.vx, best.s.vy, best.s.vz,
				best.s.onGround ? "ground" : "air", best.elapsed, best.g, nearGoal, side, edge, wide, moves, standing[0], standing[1], standing[2]));
	}

	/**
	 * Set by a module that walks level ground among things that hurt (the Sand Miner among the cactus): a jump is tried only
	 * where the route steps up within a few blocks. A jump on the level is long and loose under a jump boost, and a plan that
	 * hopped past a cactus touched it.
	 */
	public static volatile boolean jumpsOnlyUp;
	private static final double RISE_SEEN_BLOCKS = 5.0;

	private static boolean risesNear(Request r, PhysicsSimulator.State s) {
		double[] corridor = r.corridor();
		double[] ys = r.corridorY();
		for (int i = 0; ys != null && i < ys.length && 2 * i + 1 < corridor.length; i++) {
			if (ys[i] >= s.y + 0.6 && Math.hypot(corridor[2 * i] - s.x, corridor[2 * i + 1] - s.z) <= RISE_SEEN_BLOCKS) {
				return true;
			}
		}
		return false;
	}

	private static final double PURSUIT_BLOCKS = 5.0;
	/** W only: how far on along the route a later pass through where the player stands is looked for, and its least. */
	public static final double LOOP_SKIP_BLOCKS = 40.0;
	public static final double LOOP_SKIP_MIN = 4.0;
	public static final double LOOP_SKIP_NEAR = 1.0;
	private static final float FORWARD_TURN_FIRST = 30.0F;
	private static final double FORWARD_LET_GO_COST = 4.0;
	private static final double FORWARD_TURN_COST = envDouble("PATHWALKER_FORWARD_TURN_COST", 0.02);
	private static final double FORWARD_SWING_COST = envDouble("PATHWALKER_FORWARD_SWING_COST", 0.08);
	private static final float[] FINE_TURNS = {-12.0F, -5.0F, 5.0F, 12.0F};

	/** The heading from (x, z) to the point PURSUIT_BLOCKS further along the corridor's line than the place on it nearest; NaN on none. */
	private static float pursuitHeading(Request r, double x, double z, double ahead) {
		double[] c = r.corridor();
		int points = c.length / 2;
		if (points < 2) {
			return Float.NaN;
		}
		int nearest = 0;
		double best = Double.POSITIVE_INFINITY, bestT = 0.0;
		for (int i = 0; i + 1 < points; i++) {
			double ax = c[i * 2], az = c[i * 2 + 1], dx = c[i * 2 + 2] - ax, dz = c[i * 2 + 3] - az;
			double length = dx * dx + dz * dz;
			double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
			double d = Math.hypot(x - (ax + t * dx), z - (az + t * dz));
			if (d < best) {
				best = d;
				nearest = i;
				bestT = t;
			}
		}
		double left = ahead;
		double px = c[nearest * 2] + bestT * (c[nearest * 2 + 2] - c[nearest * 2]), pz = c[nearest * 2 + 1] + bestT * (c[nearest * 2 + 3] - c[nearest * 2 + 1]);
		for (int i = nearest; i + 1 < points && left > 0.0; i++) {
			double bx = c[i * 2 + 2], bz = c[i * 2 + 3];
			double step = Math.hypot(bx - px, bz - pz);
			if (step >= left) {
				px += (bx - px) * left / step;
				pz += (bz - pz) * left / step;
				left = 0.0;
				break;
			}
			left -= step;
			px = bx;
			pz = bz;
		}
		return Math.hypot(px - x, pz - z) < 0.5 ? Float.NaN : yawToward(px - x, pz - z);
	}

	/** The moves tried from a state, as {heading, mode}: as the reference solver's, fewer in the air. */
	private static List<float[]> moves(Node node, Request r, TimeField v) {
		double speed = Math.sqrt(node.s.vx * node.s.vx + node.s.vz * node.s.vz);
		double[] downhill = v == null ? null : v.downhill(node.s.x, node.s.y, node.s.z);
		float along = speed > 0.05 ? yawToward(node.s.vx, node.s.vz) : Float.NaN;
		float toGoal = yawToward(r.goal().x - node.s.x, r.goal().z - node.s.z);
		boolean air = airborne(node.s);
		List<float[]> moves = new ArrayList<>(HEADINGS * 2 + 6);
		boolean jumps = !jumpsOnlyUp || risesNear(r, node.s);
		if (air) {
			// The keys do little in the air, so only headings that need little turning: along the travel, either side of it,
			// and where the view already points. The goal's heading is added below.
			float base = Float.isNaN(along) ? node.look.yaw : along;
			moves.add(new float[] {node.look.yaw, Mode.RUN.ordinal()});
			moves.add(new float[] {base - 22.5F, Mode.RUN.ordinal()});
			moves.add(new float[] {base + 22.5F, Mode.RUN.ordinal()});
		} else {
			for (int i = 0; i < HEADINGS; i++) {
				float yaw = i * (360.0F / HEADINGS);
				moves.add(new float[] {yaw, Mode.RUN.ordinal()});
				if (jumps) {
					moves.add(new float[] {yaw, Mode.JUMP.ordinal()});
				}
			}
		}
		moves.add(new float[] {toGoal, Mode.RUN.ordinal()});
		if (jumps) {
			moves.add(new float[] {toGoal, Mode.JUMP.ordinal()});
		}
		if (downhill != null) {
			float way = yawToward(downhill[0], downhill[1]);
			moves.add(new float[] {way, Mode.RUN.ordinal()});
			if (jumps) {
				moves.add(new float[] {way, Mode.JUMP.ordinal()});
			}
		}
		if (MovementOptimizer.forwardOnly && !air) {
			// W alone steers by the view only: headings a few degrees either side of the travel, and the one that runs
			// smoothly onto the route a few blocks on, so the view eases round instead of swinging 22.5 degrees at a time.
			float pursuit = pursuitHeading(r, node.s.x, node.s.z, PURSUIT_BLOCKS);
			if (!Float.isNaN(pursuit)) {
				moves.add(new float[] {pursuit, Mode.RUN.ordinal()});
			}
			if (!Float.isNaN(along)) {
				for (float off : FINE_TURNS) {
					moves.add(new float[] {along + off, Mode.RUN.ordinal()});
				}
			}
		}
		if (!Float.isNaN(along)) {
			moves.add(new float[] {along, Mode.RUN.ordinal()});
			if (jumps) {
				moves.add(new float[] {along, Mode.JUMP.ordinal()});
			}
			// On W alone letting go costs dear (FORWARD_LET_GO_COST): only where no plan at a run is safe (s58: with no way to
			// slow at all, a plan ran up to a cactus and the next found nothing). In the first search on W alone, not on the
			// ground at all (solvePlayed).
			if (!(holdingOn && !air)) {
				moves.add(new float[] {along, Mode.COAST.ordinal()});
				moves.add(new float[] {along, Mode.BRAKE.ordinal()});
			}
		} else if (!(holdingOn && !air)) {
			moves.add(new float[] {toGoal, Mode.COAST.ordinal()});
		}
		return moves;
	}

	/**
	 * A move from node: PRIMITIVE_TICKS ticks, or from the air up to airTicks ticks, ending at the landing (the keys do little
	 * in the air, and a flight of 17 ticks at 3 a move branched 6 deep).
	 */
	/** A move thrown out: its reason, and (for the views) where. */
	private static Node rejected(int[] reasons, float[] at, int index, PhysicsSimulator.State s, int why) {
		reasons[index] = why;
		if (at != null) {
			at[index * 3] = (float) s.x;
			at[index * 3 + 1] = (float) s.y;
			at[index * 3 + 2] = (float) s.z;
		}
		return null;
	}

	private static Node simulate(Node node, float heading, Mode mode, PhysicsSimulator sim, Request r, Level level, int[] reasons, int index, float[] rejectAt,
		Variant variant, TimeField v) {
		int airTicks = variant.airTicks();
		boolean prune = variant.prune();
		boolean fromAir = airborne(node.s);
		int length = fromAir ? airTicks : PRIMITIVE_TICKS;
		Node child = new Node();
		child.s.copyFrom(node.s);
		child.look.copyFrom(node.look);
		child.peakY = node.peakY;
		child.wp = node.wp;
		child.parent = node;
		child.heading = heading;
		child.mode = mode;
		Vec3 goal = r.goal();
		for (int tick = 1; tick <= length; tick++) {
			boolean wasAirborne = airborne(child.s);
			int keysBefore = child.look.keys;
			Controls c = realize(child.s, child.look, heading, mode, r);
			child.calm += TURN_COST * Math.abs(child.look.rate) + (child.look.keys != keysBefore ? KEY_CHANGE_COST : 0.0);
			float rateBefore = child.look.rate;
			double wasX = child.s.x;
			double wasY = child.s.y;
			double wasZ = child.s.z;
			sim.step(child.s, c);
			if (MovementOptimizer.forwardOnly) {
				// W alone steers with the view: a turn kept steady is cheap, a swing one way and back is not (s41-s42: the view
				// went left and right twice as often as with A and D).
				child.calm += FORWARD_TURN_COST * Math.abs(child.look.rate) + FORWARD_SWING_COST * Math.abs(child.look.rate - rateBefore);
				if ((mode == Mode.COAST || mode == Mode.BRAKE) && child.s.onGround) {
					// "It should not slow down at all or stop" (the user, 2026-12-11).
					child.calm += FORWARD_LET_GO_COST;
				}
			}
			PhysicsSimulator.State s = child.s;
			// The game hurts on what the body passes through between ticks, not only where it is at each: at a sprint (0.7 of a
			// block a tick) a pass cornerwise by a cactus touched it between two ticks that were both clear (sand-s36).
			if (WorldScanner.bodyTouchesHazard(level, (wasX + s.x) * 0.5, Math.min(wasY, s.y), (wasZ + s.z) * 0.5, r.hazardMargin())
				|| WorldScanner.bodyTouchesHazard(level, Math.abs(s.z - wasZ) > Math.abs(s.x - wasX) ? wasX : s.x, Math.min(wasY, s.y),
					Math.abs(s.z - wasZ) > Math.abs(s.x - wasX) ? s.z : wasZ, r.hazardMargin())
				|| MovementOptimizer.forwardOnly && s.y > wasY && (WorldScanner.bodyTouchesHazard(level, wasX, s.y, wasZ, r.hazardMargin())
					|| WorldScanner.bodyTouchesHazard(level, Math.abs(s.z - wasZ) > Math.abs(s.x - wasX) ? wasX : s.x, s.y,
						Math.abs(s.z - wasZ) > Math.abs(s.x - wasX) ? s.z : wasZ, r.hazardMargin()))) {
				return rejected(reasons, rejectAt, index, s, 5);
			}
			if (s.onGround || s.inWater || s.climbing) {
				if (wasAirborne && s.onGround && !s.inWater && child.peakY - s.y > r.safeFall()) {
					return rejected(reasons, rejectAt, index, s, 7);
				}
				child.peakY = s.y;
			} else {
				child.peakY = Math.max(child.peakY, s.y);
				// Fallen further than a safe fall already: wherever it lands is too far down, and water and ladders are refused too.
				// The flight was searched on to its landing before (-prune).
				if (prune && child.peakY - s.y > r.safeFall()) {
					return rejected(reasons, rejectAt, index, s, 7);
				}
			}
			int why = unsafeReason(s, r, level, sim);
			if (why != 0) {
				return rejected(reasons, rejectAt, index, s, why);
			}
			// -lvlN: the corridor follows the route's levels too. Standing more than N off every level the route has here
			// (a floor beside or under it) leads nowhere the route goes without a climb back.
			if (variant.level() > 0.0 && s.onGround && r.field().offLevel(s.x, s.y, s.z) > variant.level()) {
				return rejected(reasons, rejectAt, index, s, 8);
			}
			child.ticks = tick;
			if (SLIDE_COST > 0.0 && s.onGround && s.horizontalCollision && !s.minorCollision) {
				child.slides++;
			} else if (s.horizontalCollision && !s.minorWanted) {
				child.scrapes++;
			}
			if (KEEP_OFF > 0.0 && NEAR_COST > 0.0 && s.onGround && !s.inWater && !s.climbing && !s.horizontalCollision) {
				child.near += wallCloseness(level, s);
			}
			if (v != null) {
				// FIELD_GOALS: on the ground at the horizon or at the window's end point.
				if (s.onGround && !s.inWater && !s.climbing && (node.elapsed + tick >= FIELD_HORIZON
					|| Math.abs(s.y - goal.y) <= 0.6 && Math.hypot(s.x - goal.x, s.z - goal.z) <= GOAL_RADIUS)) {
					child.goal = true;
					break;
				}
				if (fromAir && length > PRIMITIVE_TICKS && (s.onGround || s.inWater || s.climbing)) {
					break;
				}
				continue;
			}
			child.wp = advance(child.wp, s, r);
			if (child.wp == r.waypoints().length && s.onGround && Math.abs(s.y - goal.y) <= 0.6
				&& (Math.hypot(s.x - goal.x, s.z - goal.z) <= GOAL_RADIUS || r.pastGoal(s.x, s.z))
				|| OVERRUN_LEVELS && child.wp >= r.waypoints().length && s.onGround && r.onLevelPast(s, child.wp)
				|| SHORTCUTS && child.wp < r.waypoints().length && s.onGround && Math.abs(s.y - goal.y) <= 0.6
					&& Math.hypot(s.x - goal.x, s.z - goal.z) <= GOAL_RADIUS) {
				child.goal = true;
				break;
			}
			if (PASS_STOPS > 0 && r.waypoints().length > PASS_STOPS && child.wp >= PASS_STOPS && s.onGround) {
				child.goal = true;
				child.pass = true;
				break;
			}
			// A long move from the air ends where it lands, for the choices on the ground to start there.
			if (fromAir && length > PRIMITIVE_TICKS && (s.onGround || s.inWater || s.climbing)) {
				break;
			}
		}
		return child;
	}

	/**
	 * Ticks left at the least, by the variant: the straight line through the waypoints left (lineEstimate); with field, the
	 * corridor's shortest way if longer; with flightLoss, that much more for each flight the ledges left need.
	 */
	private static double estimate(PhysicsSimulator.State s, int wp, Request r, Variant variant) {
		double line = lineEstimate(s, wp, r);
		if (variant.vertical() > 0 && wp >= r.waypoints().length) {
			line = Math.max(line, verticalTicks(s, r, variant.vertical() > 1));
		}
		if (!variant.field()) {
			return line;
		}
		double way = r.field().distance(s.x, s.y, s.z);
		double across = Double.isNaN(way) ? 0.0 : way * CorridorField.SHRINK / r.topSpeed();
		double flights = variant.flightLoss() > 0.0 || variant.land() == 1 ? flightsLeft(s, wp, r) : 0.0;
		double value = Math.max(line, across + flights * variant.flightLoss());
		if (variant.land() == 2) {
			value = Math.max(value, climbTicks(s, wp, r));
		}
		if (variant.land() == 1 && flights > 0.0) {
			// A ledge is landed on only on the way down, after the peak: with Jump Boost IV a 2-block ledge takes 17 ticks
			// from take-off. The bench measures what ceilings, which cut a flight short, make of this.
			value = Math.max(value, flights * landingTicks(r, Math.min(jumpHeight(r), riseLeft(s, wp, r) / flights)));
		}
		return value;
	}

	/**
	 * Ticks at the least before the player can stand on the goal's level (within 0.6 of it), by the height alone (-v): a flight
	 * comes down only after its peak, so a state rising past the goal's level, or one that will rise above it, reads 0 by
	 * distance but is a flight away. A flight whose peak falls short lands first, at the earliest once it falls. With jump
	 * (-vj) a state on the ground below the level is taken to need a jump onto it: stairs would walk up, so that one is a
	 * guess the bench measures. Ceilings, which cut a flight short, are not known.
	 */
	private static double verticalTicks(PhysicsSimulator.State s, Request r, boolean jump) {
		double lo = r.goal().y - 0.6;
		double hi = r.goal().y + 0.6;
		if (airborne(s)) {
			double y = s.y;
			double v = s.vy;
			for (int t = 1; t <= 80; t++) {
				if (v < 0.0 && (y < lo || y + v <= hi)) {
					return t;
				}
				y += v;
				v = (v - r.gravity()) * r.verticalDrag();
			}
			return 0.0;
		}
		if (!jump || !s.onGround || s.y >= lo) {
			return 0.0;
		}
		double need = lo - s.y;
		double height = jumpHeight(r);
		double flights = Math.ceil(need / height - 1.0E-6);
		return flights * landingTicks(r, Math.min(height, need / flights));
	}

	/**
	 * Ticks at the least the ledges left take to fly (-land2): the next ledge's height above the player now and the rises of the
	 * ones after it, in the fewest flights, each landed on only on its way down. A flight under way is credited only the climb
	 * it still has, and it lands after its peak; so the estimate doesn't jump when a flight that can't make the ledge comes down,
	 * as -land's did (it took every flight in the air to be worth a whole jump, and counted the next ledge's full rise from the
	 * route's take-off wherever the player was).
	 */
	private static double climbTicks(PhysicsSimulator.State s, int wp, Request r) {
		double total = 0.0;
		for (int k = wp; k < r.rise().length; k++) {
			if (r.isLedge()[k]) {
				total += k == wp ? Math.max(0.0, r.path().point(r.waypoints()[k]).y - s.y) : r.rise()[k];
			}
		}
		if (total <= 1.0E-6) {
			return 0.0;
		}
		double height = jumpHeight(r);
		double rest = total;
		int toPeak = 0;
		if (airborne(s)) {
			double v = s.vy;
			while (v > 0.0 && toPeak < 60) {
				rest -= v;
				v = (v - r.gravity()) * r.verticalDrag();
				toPeak++;
			}
			if (rest <= 1.0E-6) {
				return toPeak + 1;
			}
		}
		double flights = Math.ceil(rest / height - 1.0E-6);
		return toPeak + flights * landingTicks(r, Math.min(height, rest / flights));
	}

	/** The ledges' rises left, less a jump's worth while in the air. */
	private static double riseLeft(PhysicsSimulator.State s, int wp, Request r) {
		double rise = 0.0;
		for (int k = wp; k < r.rise().length; k++) {
			rise += r.rise()[k];
		}
		return airborne(s) ? rise - jumpHeight(r) : rise;
	}

	/** Ticks from a jump to landing on a block top this high above the take-off, on the way down. */
	private static double landingTicks(Request r, double height) {
		double v = r.jumpPower();
		double y = 0.0;
		boolean falling = false;
		for (int t = 1; t < 60; t++) {
			y += v;
			if (falling && y <= height) {
				return t;
			}
			v = (v - r.gravity()) * r.verticalDrag();
			falling = v < 0.0;
		}
		return 0.0;
	}

	/**
	 * The fewest flights the ledges left need: their rises added up, a full jump's height a flight. In the air the flight
	 * under way may still make one jump's worth of them.
	 */
	private static double flightsLeft(PhysicsSimulator.State s, int wp, Request r) {
		double rise = riseLeft(s, wp, r);
		return rise <= 1.0E-6 ? 0.0 : Math.ceil(rise / jumpHeight(r) - 1.0E-6);
	}

	/** How high a jump goes: 4.16 blocks with Jump Boost IV. */
	private static double jumpHeight(Request r) {
		double v = r.jumpPower();
		double y = 0.0;
		for (int t = 0; t < 60 && v > 0.0; t++) {
			y += v;
			v = (v - r.gravity()) * r.verticalDrag();
		}
		return Math.max(1.0, y);
	}

	/** Ticks left at the least: on through the waypoints not yet passed to the goal, at a little over top speed, or the height left. */
	private static double lineEstimate(PhysicsSimulator.State s, int wp, Request r) {
		boolean last = wp >= r.waypoints().length;
		// Past the goal any level the route has is a goal (OVERRUN_LEVELS): what is left is a landing, at least 0.
		if (OVERRUN_LEVELS && last && r.pastGoal(s.x, s.z)) {
			return 0.0;
		}
		Vec3 goal = last ? r.goal() : r.path().point(r.waypoints()[wp]);
		double across = last && r.pastGoal(s.x, s.z) ? 0.0
			: (Math.max(0.0, Math.hypot(s.x - goal.x, s.z - goal.z) - (last ? GOAL_RADIUS : 0.9)) + r.remaining()[Math.min(wp, r.waypoints().length)]) / r.topSpeed();
		double up = goal.y - s.y;
		if (up > 0.6) {
			return Math.max(across, (up - 0.6) / r.jumpPower());
		}
		if (up < -0.6) {
			double drop = -up - 0.6;
			double y = 0.0;
			double v = airborne(s) ? Math.min(0.0, s.vy) : 0.0;
			int ticks = 0;
			while (-y < drop && ticks < 200) {
				v = (v - r.gravity()) * r.verticalDrag();
				y += v;
				ticks++;
			}
			return Math.max(across, ticks);
		}
		return across;
	}

	/** The cell a state closes: as the reference solver's, and which side of the travel the view is on. */
	/** Coarser cells, by part (Variant.coarse): 8 headings, 4 speeds, fall speeds by 0.5, no view side. */
	private static final int COARSE_HEADINGS = 1;
	private static final int COARSE_SPEEDS = 2;
	private static final int COARSE_FALLS = 4;
	private static final int COARSE_VIEW = 8;

	private static long key(PhysicsSimulator.State s, Look look, int wp, int coarse) {
		long x = Mth.floor(s.x / CELL) & 0xFFFFL;
		long z = Mth.floor(s.z / CELL) & 0xFFFFL;
		long y = Mth.floor(s.y / CELL) & 0x7FFL;
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		long heading = speed < 0.05 ? HEADINGS : Math.floorMod((int) Math.round(Math.atan2(s.vz, s.vx) / (Math.PI * 2.0) * HEADINGS), HEADINGS);
		long speedBin = Math.min(7, (int) (speed / 0.15));
		long air = s.onGround ? 0 : s.inWater ? 1 : s.climbing ? 2 : 3 + Mth.clamp(Mth.floor(s.vy / 0.25) + 14, 0, 28);
		long view = 0;
		if (speed >= 0.05) {
			float off = Mth.wrapDegrees(look.yaw - yawToward(s.vx, s.vz));
			view = Math.abs(off) <= 22.5F ? 0 : off > 0 ? 1 : 2;
		}
		if ((coarse & COARSE_HEADINGS) != 0) {
			heading = speed < 0.05 ? 8 : Math.floorMod((int) Math.round(Math.atan2(s.vz, s.vx) / (Math.PI * 2.0) * 8), 8);
		}
		if ((coarse & COARSE_SPEEDS) != 0) {
			speedBin = Math.min(3, (int) (speed / 0.25));
		}
		if ((coarse & COARSE_FALLS) != 0) {
			air = s.onGround ? 0 : s.inWater ? 1 : s.climbing ? 2 : 3 + Mth.clamp(Mth.floor(s.vy / 0.5) + 7, 0, 14);
		}
		if ((coarse & COARSE_VIEW) != 0) {
			view = 0;
		}
		return x | z << 16 | y << 32 | heading << 43 | speedBin << 48 | air << 51 | (long) (wp & 31) << 56 | view << 61;
	}

	/**
	 * The shortest way from each 0.5 cell of the corridor to the goal without leaving the corridor, in blocks. Straight to the
	 * goal, the estimate on a switchback, a winding staircase or a path round a pond pointed at the corridor's side, and the
	 * search filled the corridor near its start looking for a way through: in e13t-galatea every one of the 28 searches that
	 * ran out of states had a route ahead well longer than the straight line, and they held 11.7 states a cell against 1.9.
	 * <p>
	 * A cell can lie by more than one part of the route at different heights (a staircase turning back over itself), so each
	 * part of the route near a cell has its own entry there, with the route's height there. Entries join across neighbouring
	 * cells (16 directions) and within a cell when their parts of the route follow on or are on one level, and a state reads
	 * the entries near its own height. Walls aren't known, so the way may pass through one: it can only be shorter than the
	 * truth, as an estimate must be.
	 */
	static final class CorridorField {
		/** Half a cell's diagonal: how far a state can be from its cell's centre. */
		private static final double SLACK = CELL * 0.7072;
		/** Parts of the route this close in height at a cell are one level. */
		private static final double LAYER = 1.0;
		/** The 16-direction grid's ways run up to 2.7% long, so they are shrunk a little to stay at most the truth. */
		static final double SHRINK = 0.97;
		/** A state reads the entries whose route height is within this below it and ABOVE above it (in flight). */
		private static final double BELOW = 3.0;
		private static final double ABOVE = 4.5;
		private static final int[][] STEPS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1},
			{1, 2}, {2, 1}, {-1, 2}, {-2, 1}, {1, -2}, {2, -1}, {-1, -2}, {-2, -1}};

		private final double minX;
		private final double minZ;
		private final int columns;
		private final int rows;
		private final int[] head;
		private int[] next = new int[512];
		private int[] cellOf = new int[512];
		private int[] segment = new int[512];
		private double[] routeY = new double[512];
		private double[] way = new double[512];
		private int count;
		final double millis;

		CorridorField(double[] xz, double[] ys, Vec3 goal, double width, double goalRadius, int goalPart, boolean anyLevel) {
			long started = System.nanoTime();
			int points = xz.length / 2;
			double loX = Double.POSITIVE_INFINITY, hiX = Double.NEGATIVE_INFINITY, loZ = Double.POSITIVE_INFINITY, hiZ = Double.NEGATIVE_INFINITY;
			for (int i = 0; i < points; i++) {
				loX = Math.min(loX, xz[i * 2]);
				hiX = Math.max(hiX, xz[i * 2]);
				loZ = Math.min(loZ, xz[i * 2 + 1]);
				hiZ = Math.max(hiZ, xz[i * 2 + 1]);
			}
			double reach = width + SLACK + CELL;
			minX = loX - reach;
			minZ = loZ - reach;
			columns = (int) Math.ceil((hiX + reach - minX) / CELL) + 1;
			rows = (int) Math.ceil((hiZ + reach - minZ) / CELL) + 1;
			head = new int[columns * rows];
			java.util.Arrays.fill(head, -1);
			int segments = Math.max(1, points - 1);
			for (int i = 0; i < segments; i++) {
				int j = Math.min(i + 1, points - 1);
				double ax = xz[i * 2], az = xz[i * 2 + 1], ay = ys[i];
				double bx = xz[j * 2], bz = xz[j * 2 + 1], by = ys[j];
				double dx = bx - ax, dz = bz - az;
				double length = dx * dx + dz * dz;
				int c0 = column(Math.min(ax, bx) - width - SLACK), c1 = column(Math.max(ax, bx) + width + SLACK);
				int r0 = row(Math.min(az, bz) - width - SLACK), r1 = row(Math.max(az, bz) + width + SLACK);
				for (int r = Math.max(0, r0); r <= Math.min(rows - 1, r1); r++) {
					for (int c = Math.max(0, c0); c <= Math.min(columns - 1, c1); c++) {
						double cx = minX + (c + 0.5) * CELL, cz = minZ + (r + 0.5) * CELL;
						double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((cx - ax) * dx + (cz - az) * dz) / length, 0.0, 1.0);
						if (Math.hypot(cx - (ax + t * dx), cz - (az + t * dz)) <= width + SLACK) {
							add(c + r * columns, i, ay + t * (by - ay));
						}
					}
				}
			}
			java.util.Arrays.fill(way, 0, count, Double.POSITIVE_INFINITY);
			PriorityQueue<double[]> queue = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
			for (int e = 0; e < count; e++) {
				int cell = cellOf[e];
				double cx = minX + (cell % columns + 0.5) * CELL, cz = minZ + (cell / columns + 0.5) * CELL;
				double d = Math.hypot(cx - goal.x, cz - goal.z);
				if (d <= goalRadius + SLACK && Math.abs(routeY[e] - goal.y) <= LAYER) {
					way[e] = Math.max(0.0, d - goalRadius);
					queue.add(new double[] {way[e], e});
				} else if (goalPart >= 0 && segment[e] >= goalPart && (anyLevel || Math.abs(routeY[e] - goal.y) <= 0.6) && pastPoint(xz, segment[e], goalPart, cx, cz)) {
					// On the overrun past the goal, on its level: as good as the goal.
					way[e] = 0.0;
					queue.add(new double[] {0.0, e});
				}
			}
			while (!queue.isEmpty()) {
				double[] top = queue.poll();
				int e = (int) top[1];
				if (top[0] > way[e]) {
					continue;
				}
				int cell = cellOf[e];
				int c = cell % columns, r = cell / columns;
				for (int f = head[cell]; f >= 0; f = next[f]) {
					if (f != e && linked(e, f) && top[0] < way[f]) {
						way[f] = top[0];
						queue.add(new double[] {top[0], f});
					}
				}
				for (int[] step : STEPS) {
					int nc = c + step[0], nr = r + step[1];
					if (nc < 0 || nr < 0 || nc >= columns || nr >= rows) {
						continue;
					}
					double d = top[0] + CELL * Math.sqrt(step[0] * step[0] + step[1] * step[1]);
					for (int f = head[nc + nr * columns]; f >= 0; f = next[f]) {
						if (linked(e, f) && d < way[f]) {
							way[f] = d;
							queue.add(new double[] {d, f});
						}
					}
				}
			}
			millis = (System.nanoTime() - started) / 1.0E6;
		}

		/** Whether a cell by part i of the line is past the goal's point (the start of part goalPart), not beside it before. */
		private static boolean pastPoint(double[] xz, int i, int goalPart, double cx, double cz) {
			if (i > goalPart) {
				return true;
			}
			double ax = xz[i * 2], az = xz[i * 2 + 1], bx = xz[i * 2 + 2], bz = xz[i * 2 + 3];
			return (cx - ax) * (bx - ax) + (cz - az) * (bz - az) > 0.0;
		}

		private boolean linked(int e, int f) {
			return Math.abs(segment[e] - segment[f]) <= 1 || Math.abs(routeY[e] - routeY[f]) <= LAYER;
		}

		private void add(int cell, int part, double y) {
			if (count == next.length) {
				int size = count * 2;
				next = java.util.Arrays.copyOf(next, size);
				cellOf = java.util.Arrays.copyOf(cellOf, size);
				segment = java.util.Arrays.copyOf(segment, size);
				routeY = java.util.Arrays.copyOf(routeY, size);
				way = java.util.Arrays.copyOf(way, size);
			}
			cellOf[count] = cell;
			segment[count] = part;
			routeY[count] = y;
			next[count] = head[cell];
			head[cell] = count;
			count++;
		}

		private int column(double x) {
			return Mth.floor((x - minX) / CELL);
		}

		private int row(double z) {
			return Mth.floor((z - minZ) / CELL);
		}

		/** How far (x, y, z) is in height from the nearest level the route has at its cell: 0 where the corridor has no cell. */
		double offLevel(double x, double y, double z) {
			int c = column(x), r = row(z);
			if (c < 0 || r < 0 || c >= columns || r >= rows) {
				return 0.0;
			}
			double best = Double.POSITIVE_INFINITY;
			for (int e = head[c + r * columns]; e >= 0; e = next[e]) {
				best = Math.min(best, Math.abs(y - routeY[e]));
			}
			return best < Double.POSITIVE_INFINITY ? best : 0.0;
		}

		/** The way left to the goal from (x, y, z) inside the corridor, in blocks, or NaN where the corridor has no cell. */
		double distance(double x, double y, double z) {
			int c = column(x), r = row(z);
			if (c < 0 || r < 0 || c >= columns || r >= rows) {
				return Double.NaN;
			}
			double level = Double.POSITIVE_INFINITY;
			double any = Double.POSITIVE_INFINITY;
			for (int e = head[c + r * columns]; e >= 0; e = next[e]) {
				any = Math.min(any, way[e]);
				if (y >= routeY[e] - BELOW && y <= routeY[e] + ABOVE) {
					level = Math.min(level, way[e]);
				}
			}
			double best = level < Double.POSITIVE_INFINITY ? level : any;
			return best < Double.POSITIVE_INFINITY ? Math.max(0.0, best - SLACK) : Double.NaN;
		}
	}

	private static double envDouble(String name, double otherwise) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			return otherwise;
		}
		try {
			return Double.parseDouble(value.trim());
		} catch (NumberFormatException e) {
			return otherwise;
		}
	}
}
