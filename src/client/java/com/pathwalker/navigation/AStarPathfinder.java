package com.pathwalker.navigation;

import com.pathwalker.PathWalkerConfig;
import com.pathwalker.movement.MovementProfile;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;

/**
 * Time-optimal A*. Costs are in game ticks worked out from the player's live capabilities, so a detour over fast ground
 * can beat a shorter route through soul sand, and a jump only exists if this player can actually make it.
 * Search runs in budgeted slices on the client thread, which keeps block reads safe and the game responsive.
 */
public final class AStarPathfinder {
	public enum Status { RUNNING, FOUND, PARTIAL, FAILED }

	private static final double HEURISTIC_WEIGHT = 1.2;
	/**
	 * Keeping to paths (PathWalkerConfig.preferPaths): walking on a built surface is priced at this share of its real time
	 * and on any other ground at that one. The ratio, 1.75, is how much further by road a route will go rather than cut
	 * across. The estimate of what is left is scaled by their mean, so the search does about the same work as before.
	 */
	private static final double ON_PATH_FACTOR = 0.8;
	private static final double OFF_PATH_FACTOR = 1.4;
	private static final double PATH_HEURISTIC_SCALE = (ON_PATH_FACTOR + OFF_PATH_FACTOR) / 2.0;
	private static final double FAR_WEIGHT_BONUS = 0.3;
	private static final double FAR_WEIGHT_DISTANCE = 300.0;
	/** Splashing in costs momentum, and getting out means a jump and building speed back up. */
	private static final double WATER_ENTRY_TICKS = 3.0;
	private static final double WATER_EXIT_TICKS = 8.0;
	private static final double CLIMB_ESTIMATE_TICKS = 4.0;
	private static final double MIN_ESCAPE_RISE = 3.0;
	private static final int MAX_NODES = 400_000;
	private static final long LEGACY_SEARCH_NANOS = 4_000_000_000L;
	private static final long MAX_SEARCH_COMPUTE_NANOS = 2_500_000_000L;
	/** About what the old one-second limit allowed on a typical machine, measured in nodes kept. */
	private static final int MAX_EXPANSIONS = 50_000;
	/**
	 * How much work this search may do before it settles for the best it has; MAX_EXPANSIONS unless told less. Volatile: the
	 * game thread may lower it while the search runs on the route-search thread (NavigationController.SearchRun).
	 */
	private volatile int workLimit = MAX_EXPANSIONS;

	/**
	 * Settles for the best found after this much work. For a search that cannot end at the destination anyway (its part of
	 * the world isn't loaded) and whose route is only wanted as a guide.
	 */
	public void limitWork(int expansions) {
		workLimit = Math.min(MAX_EXPANSIONS, expansions);
	}
	private static final int[][] DIRECTIONS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
	private static final double DIAGONAL = 1.41421356;
	private static final int MAX_GAP_DISTANCE = 24;
	private static final int MAX_RUN_UP_CHECK = 8;
	private static final double CLIMB_UP_TICKS = 8.5;
	private static final double CLIMB_DOWN_TICKS = 6.7;
	private static final double WATER_FACTOR = 2.6;
	private static final double MIN_TRIMMED_PROGRESS = 4.0;
	private static final double HIGH_FALL_LIMIT = 5.0;
	private static final double FALL_SLACK = 1.0;
	/** Horizontal clearance a jump arc needs above head height. */
	private static final double ARC_CLEARANCE = 0.6;
	/** Room over the head a jump up needs beyond the rise itself, as a jump up to the next block checks it. */
	private static final double JUMP_UP_HEADROOM = 0.05;
	/** Jumping out of water gets a fixed boost, so jump potions don't help climb out. */
	private static final double WATER_EXIT_RISE = 1.1;
	/** How far down driftLandsSafely looks for where a drifting player would come down. */
	private static final int DRIFT_SCAN_BLOCKS = 64;
	/** From the last block of a ladder or vine: climbed to its top, then a step (TransitionValidator.climbOffProblem). */
	private static final double CLIMB_TOP_RISE = 1.55;
	private static final double LEGACY_JUMP_CLEARANCE = 3.05;
	private static final double DEEP_SWIM_TICKS_PER_BLOCK = 5.0;
	private static final double SHALLOW_WATER_TICKS_PER_BLOCK = 9.0;
	private static final double FLOWING_WATER_EXTRA_TICKS = 2.0;
	private static final int OBSTACLE_LOOK_BLOCKS = 4;
	private static final double TAKE_OFF_EDGE_OFFSET = 0.8;
	private static final double ARC_MARGIN = 0.1;
	private static final double TIGHT_JUMP_MARGIN = 0.5;
	private static final double TIGHT_JUMP_COST = 15.0;
	private static final double SIDEWAYS_TAKE_OFF_COST = 30.0;
	// Development switches, each on unless its PATHWALKER_ variable is 0: a jump's tight-margin check uses the speed the player
	// arrives with, and a jump from where a drop comes down pays for the slowing the drop forces.
	private static final boolean ROUTE_RUNUP = !"0".equals(System.getenv("PATHWALKER_ROUTE_RUNUP"));
	private static final boolean DROP_TAKEOFF = !"0".equals(System.getenv("PATHWALKER_DROP_TAKEOFF"));
	// Experiment (PATHWALKER_FLIGHT_CREDIT=1, off otherwise): a jump is charged its whole flight, but with Jump Boost IV the
	// flight carries the player well past the block it lands on (a jump up one block is 20 ticks in the air and carries about
	// 7 blocks at full speed). Walked runs show the route pricing what a flight crosses at 32 to 39 ticks where the flight took
	// 18 to 20. With this on, a jump is credited the running time of the level ground straight on from its landing that its
	// flight would carry the player over.
	private static final boolean FLIGHT_CREDIT = "1".equals(System.getenv("PATHWALKER_FLIGHT_CREDIT"));
	private static final int FLIGHT_CREDIT_MAX_BLOCKS = 8;
	/**
	 * Cost added to a move the bot has already got stuck on this trip, once for each time it did. Once was meant to be large
	 * enough to prefer almost any way around, but on Galatea's west hill the way round a 4-block diagonal jump the walker kept
	 * refusing was longer than that, and the same jump was planned 22 times running until the walker gave up. Counted, the
	 * way round wins after a few tries.
	 */
	private static final double FAILED_MOVE_COST = 200.0;
	/** Ticks added to a drop into a pit: enough to prefer stairs a little longer, never enough to rule the pit out. */
	private static final double PIT_LANDING_COST = 12.0;
	/** Highest share of the jump's apex a jump across a gap may rise: 1 block of a 1.25 hop, about 3.5 of Jump Boost IV's 4.15. */
	private static final double GAP_APEX_FRACTION = 0.85;
	/** Jumps up higher than this are the ones that need the apex limit; below it an ordinary jump has room to spare. */
	private static final double BIG_JUMP_UP = 2.0;
	/** Ticks a climbing move costs for each 45 degrees it turns from the climb before it. */
	private static final double CLIMB_TURN_TICKS = 3.0;

	public static final class Node {
		public final int x, y, z;
		public final double standY;
		public MoveType via = MoveType.WALK;
		public Node parent;
		double g = Double.POSITIVE_INFINITY;
		double f;
		double h;
		boolean closed;
		/** How much room there is round this node, as roomAround counts it; 0 until it has been worked out. */
		byte room;

		Node(int x, int y, int z, double standY) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.standY = standY;
		}
	}

	/**
	 * Equal costs are common on blocky ground, and which one wins decides the route. So ties go to the node nearer the goal,
	 * then to the one queued first, never to the heap's internal order.
	 */
	private record QueueEntry(Node node, double f, long order) implements Comparable<QueueEntry> {
		@Override
		public int compareTo(QueueEntry other) {
			int byCost = Double.compare(f, other.f);
			if (byCost != 0) {
				return byCost;
			}
			int byGoal = Double.compare(node.h, other.node.h);
			return byGoal != 0 ? byGoal : Long.compare(order, other.order);
		}
	}

	private final WorldScanner scanner;
	private final PathWalkerConfig config;
	private final boolean keepToPaths;
	private final boolean keepToMiddle;
	private final MovementProfile profile;
	private final boolean legacy;
	private final double ticksPerBlock;
	private final double heuristicTicksPerBlock;
	private final double maxRise;
	private final double stepHeight;
	private final double maxFall;
	/**
	 * The furthest a jump may come down, measured from the top of its arc: the safe fall itself, the limit the movement
	 * planner holds every landing to. Infinite for the old controller, which never checked.
	 */
	private final double jumpFallLimit;
	private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
	private final PriorityQueue<QueueEntry> open = new PriorityQueue<>();
	private long queued;
	private final BlockPos goal;
	private final long startedAt = System.nanoTime();
	private Node best;
	private Node start;
	private Node highest;
	private Node reached;
	/**
	 * F1, PATHWALKER_FRONTIER_ROUTES (on; 0 off): a route that cannot reach the destination because the world there is not
	 * loaded ends at the frontier, the cheapest place by the search's own estimate (cost so far plus the estimate on) that
	 * borders unloaded world, and not at the place nearest the destination in a straight line. Any way on has to cross the
	 * edge of the loaded world; the nearest place need not be on one. far6-long-rt (10d4388, 6 chunks loaded): three of 22
	 * legs ended in "can't find a way any closer", each at the nearest place, where the search on from there closed 1, 24
	 * and 2033 places and none was nearer; Dwarven long 07 walked 627 blocks to one for a destination 128 away. With the
	 * destination unloaded the search ends at the first such place it closes (they are closed in order of that estimate);
	 * with it loaded but out of reach, at the end of the search. Not where the start is itself on the edge: the world
	 * beyond has yet to arrive, and the old answer (wait, look again) is the right one.
	 */
	private static final boolean FRONTIER_ROUTES = !"0".equals(System.getenv("PATHWALKER_FRONTIER_ROUTES"));
	/** Columns from a place to unloaded world for the place to count as on the frontier. */
	private static final int FRONTIER_COLUMNS = 2;
	private boolean goalUnloaded;
	private boolean startAtFrontier;
	private Node frontier;
	private boolean endsAtFrontier;
	/**
	 * F2: chunks the player has been close to this trip (NavigationController.SEEN_CHUNKS), with the trip tick each last was.
	 * A frontier whose unloaded side the player has never been close to is fresh: nothing is known of what lies beyond. One
	 * whose unloaded side they have been close to is stale: that world and what is round it was known when the trip was
	 * there, and the way chosen then led away from it. Close to, and not merely loaded: chunks at the edge of view load and
	 * unload as the player moves sideways, and counting those as known sent Dwarven long 04 (f3-far6-long-rt, 366a64e) away
	 * from the destination to the nearest never-loaded edge, 739 blocks walked for 380. Fresh comes
	 * first, and among stale ones the one seen longest ago. f1-far6-long-rt (f3e8549), Dwarven long 02: two frontier ends 175
	 * places apart, each the cheapest frontier from the other once its chunks had unloaded, walked between 34 times (2638
	 * blocks, 31 U-turns) until the leg timed out at 431 s.
	 */
	private Long2IntMap seenChunks;
	private boolean frontierStale;
	private int frontierSeenAt;
	private static final int NOT_FRONTIER = Integer.MAX_VALUE;
	private Status status = Status.RUNNING;
	private int expanded;
	private boolean exhausted;
	private long computeNanos;
	/** Blocks moved onto when the route failed this trip, with how many times: each costs FAILED_MOVE_COST that many times. */
	private final Long2IntMap failedMoves;
	/** Blocks round a jump, drop, swim or climb that failed this trip, with how many times: such a move landing on one costs the same. */
	private final Long2IntMap failedJumpAreas;
	/**
	 * Blocks the movement planner found nothing safe to do at, standing at the take-off of a jump or fall, with how many times:
	 * each makes a jump or fall from there cost FAILED_MOVE_COST again (avoidingTakeoffs).
	 */
	private Long2IntMap failedTakeoffs = new Long2IntOpenHashMap();
	/** This trip's route variety, which prices walking a little cheaper in some places than others; null when routes are not varied. */
	private final RouteVariety variety;

	/** Every search's expansions and time since resetTotals, on any thread: the benchmark's measure of all route searching in a trip. */
	private static final java.util.concurrent.atomic.LongAdder TOTAL_EXPANDED = new java.util.concurrent.atomic.LongAdder();
	private static final java.util.concurrent.atomic.LongAdder TOTAL_NANOS = new java.util.concurrent.atomic.LongAdder();
	private static final java.util.concurrent.atomic.LongAdder TOTAL_SEARCHES = new java.util.concurrent.atomic.LongAdder();

	public static void resetTotals() {
		TOTAL_EXPANDED.reset();
		TOTAL_NANOS.reset();
		TOTAL_SEARCHES.reset();
	}

	/** Nodes expanded by every search since resetTotals. */
	public static long totalExpanded() {
		return TOTAL_EXPANDED.sum();
	}

	/** Time spent in every search's steps since resetTotals, whichever thread ran them. */
	public static double totalSearchMillis() {
		return TOTAL_NANOS.sum() / 1.0E6;
	}

	/** Searches made since resetTotals: first searches, legs, repairs, loop searches. */
	public static long totalSearches() {
		return TOTAL_SEARCHES.sum();
	}

	public AStarPathfinder(WorldScanner scanner, PathWalkerConfig config, MovementProfile profile, BlockPos start, BlockPos goal, Long2IntMap failedMoves, Long2IntMap failedJumpAreas) {
		TOTAL_SEARCHES.increment();
		this.failedMoves = failedMoves;
		this.failedJumpAreas = failedJumpAreas;
		this.variety = config.legacyController ? null : RouteVariety.current();
		this.scanner = scanner;
		this.config = config;
		this.keepToPaths = config.keepsToPaths() && config.expertMovement && !config.legacyController;
		this.keepToMiddle = config.keepsToMiddle() && config.expertMovement && !config.legacyController;
		this.profile = profile;
		this.legacy = config.legacyController;
		this.goal = goal;
		this.ticksPerBlock = 1.0 / Math.max(0.001, profile.steadyMovePerTick());
		// Sprint jumping can beat running, so the estimate has to assume the faster of the two to stay honest.
		this.heuristicTicksPerBlock = legacy ? 2.8 : 0.98 / Math.max(0.001, profile.bestMovePerTick());
		this.maxRise = legacy ? 1.25 : Math.max(profile.stepHeight, profile.jumpApex() - 0.02);
		this.stepHeight = legacy ? 0.6 : profile.stepHeight;
		double safeFall = Math.max(0.0, profile.safeFallDistance - 3.0 + config.maxFallBlocks);
		// The movement planner refuses any fall over the safe height. A route that drops exactly that far leaves nothing for
		// carrying on past the edge, which at speed always happens, so every attempt comes out too far and the player just stands
		// at the edge. With a high limit, plan one block short of it so the drops on the route can really be taken.
		this.maxFall = legacy ? config.maxFallBlocks : safeFall >= HIGH_FALL_LIMIT ? safeFall - FALL_SLACK : safeFall;
		this.jumpFallLimit = legacy ? Double.POSITIVE_INFINITY : safeFall;

		Node first = nodeAt(start.getX(), start.getY(), start.getZ());
		if (first == null) {
			// Mid-air or inside a partial block: settle on the nearest standable block in this column.
			for (int offset = 1; offset <= 4 && first == null; offset++) {
				first = nodeAt(start.getX(), start.getY() - offset, start.getZ());
				if (first == null) {
					first = nodeAt(start.getX(), start.getY() + offset, start.getZ());
				}
			}
		}
		if (first == null) {
			status = Status.FAILED;
			return;
		}
		first.g = 0.0;
		first.h = heuristic(first);
		first.f = first.h;
		best = first;
		this.start = first;
		goalUnloaded = FRONTIER_ROUTES && !legacy && !scanner.isLoaded(goal.getX(), goal.getZ());
		startAtFrontier = FRONTIER_ROUTES && !legacy && frontierSeen(first.x, first.z) != NOT_FRONTIER;
		open.add(new QueueEntry(first, first.f, queued++));
	}

	public Status status() {
		return status;
	}

	/** Nodes held in memory, which is what a search's memory use scales with. */
	public int storedNodes() {
		return nodes.size();
	}

	public int expandedNodes() {
		return expanded;
	}

	/** True when every reachable place was searched, as opposed to the search running out of time or nodes. */
	public boolean searchedEverything() {
		return exhausted;
	}

	/** Time spent searching so far, for logs: with expandedNodes() it gives the cost of an expansion on this machine. */
	public double computeMillis() {
		return computeNanos / 1.0E6;
	}

	/**
	 * With this on, as in benchmarks, a step is cut only by its expansion budget and never by the clock, so a search takes the
	 * same number of ticks on every run and on every machine.
	 */
	public static void setDeterministic(boolean on) {
		deterministic = on;
	}

	public static boolean isDeterministic() {
		return deterministic;
	}

	private static volatile boolean deterministic;

	/**
	 * Runs the search for at most this many more expansions and returns where it got to. The budget is work, not time. How
	 * much of a search fits in a tick decides which tick its route arrives on, and while the player is moving that decides
	 * where the new route joins the one being followed. Cut by the clock, as steps used to be, the same trip came out
	 * differently from run to run on routes long enough to be planned in legs (Hub plaza to north village: 36.95 s one
	 * session, 37.40 s the next, on the same code). In normal play safetyNanos still ends a step early on a machine too
	 * slow to get through the budget in reasonable time.
	 */
	public Status step(int expansions, long safetyNanos) {
		long stepStart = System.nanoTime();
		int expandedBefore = expanded;
		try {
			return runSearch(expanded + expansions, stepStart + safetyNanos);
		} finally {
			long spent = System.nanoTime() - stepStart;
			computeNanos += spent;
			TOTAL_NANOS.add(spent);
			TOTAL_EXPANDED.add(expanded - expandedBefore);
		}
	}

	private Status runSearch(int expansionLimit, long deadline) {
		while (status == Status.RUNNING) {
			QueueEntry entry = open.poll();
			if (entry == null) {
				exhausted = true;
				finish();
				break;
			}
			Node node = entry.node();
			if (node.closed || entry.f() > node.f) {
				continue;
			}
			node.closed = true;
			expanded++;
			if (isGoal(node)) {
				reached = node;
				status = Status.FOUND;
				break;
			}
			if (node.h < best.h) {
				best = node;
			}
			if (FRONTIER_ROUTES && !legacy && (frontier == null || frontierStale) && !startAtFrontier && node.parent != null) {
				int seen = frontierSeen(node.x, node.z);
				if (seen < 0) {
					frontier = node;
					frontierStale = false;
					if (goalUnloaded) {
						finish();
						break;
					}
				} else if (seen != NOT_FRONTIER && (frontier == null || seen < frontierSeenAt)) {
					frontier = node;
					frontierStale = true;
					frontierSeenAt = seen;
				}
			}
			if (highest == null || node.standY > highest.standY) {
				highest = node;
			}
			expand(node);
			if (nodes.size() > MAX_NODES) {
				finish();
				break;
			}
			// Expert searches stop at a fixed amount of work rather than of time, so the same place always gives the same route
			// however busy the computer is.
			if (!legacy && config.expertMovement && expanded >= workLimit) {
				finish();
				break;
			}
			if (expanded >= expansionLimit) {
				break;
			}
			// The clock is read only now and then. Its limits are backstops for a slow machine, and the whole-search one counts
			// compute actually spent, so how a search is spread across ticks can't change how far it gets. Benchmarks ignore both.
			if ((expanded & 31) == 0) {
				long now = System.nanoTime();
				if (legacy ? now - startedAt > LEGACY_SEARCH_NANOS : !deterministic && computeNanos > MAX_SEARCH_COMPUTE_NANOS) {
					finish();
					break;
				}
				if (!deterministic && now > deadline) {
					break;
				}
			}
		}
		return status;
	}

	/**
	 * NOT_FRONTIER, or for a column within FRONTIER_COLUMNS of one that is not loaded, the trip tick that unloaded world was
	 * last seen loaded: -1 for never (fresh). Only columns near a chunk's edge can be on the frontier, so the rest cost nothing.
	 */
	private int frontierSeen(int x, int z) {
		int cx = x & 15;
		int cz = z & 15;
		int seen = NOT_FRONTIER;
		if (cx < FRONTIER_COLUMNS) {
			seen = Math.min(seen, seenBeyond(x - FRONTIER_COLUMNS, z));
		}
		if (cx > 15 - FRONTIER_COLUMNS) {
			seen = Math.min(seen, seenBeyond(x + FRONTIER_COLUMNS, z));
		}
		if (cz < FRONTIER_COLUMNS) {
			seen = Math.min(seen, seenBeyond(x, z - FRONTIER_COLUMNS));
		}
		if (cz > 15 - FRONTIER_COLUMNS) {
			seen = Math.min(seen, seenBeyond(x, z + FRONTIER_COLUMNS));
		}
		return seen;
	}

	private int seenBeyond(int x, int z) {
		if (scanner.isLoaded(x, z)) {
			return NOT_FRONTIER;
		}
		return seenChunks == null ? -1 : seenChunks.getOrDefault(chunkKey(x >> 4, z >> 4), -1);
	}

	/** A chunk's key in the map of chunks seen. */
	public static long chunkKey(int chunkX, int chunkZ) {
		return (chunkX & 0xFFFFFFFFL) | (chunkZ & 0xFFFFFFFFL) << 32;
	}

	/** The chunks seen loaded this trip (F2), by chunkKey, with the trip tick each was last seen. */
	public AStarPathfinder rememberingSeen(Long2IntMap seen) {
		this.seenChunks = seen;
		if (this.start != null) {
			startAtFrontier = FRONTIER_ROUTES && !legacy && frontierSeen(this.start.x, this.start.z) != NOT_FRONTIER;
		}
		return this;
	}

	/** True where this column is on the frontier of the loaded world and what lies beyond has never been seen this trip. */
	public boolean freshFrontierAt(int x, int z) {
		return FRONTIER_ROUTES && frontierSeen(x, z) < 0;
	}

	/** True when the route found ends at the frontier of the loaded world (F1) and not at the destination. */
	public boolean endsAtFrontier() {
		return endsAtFrontier;
	}

	private void finish() {
		if (frontier != null && (goalUnloaded || exhausted)) {
			reached = frontier;
			endsAtFrontier = true;
			status = Status.PARTIAL;
			return;
		}
		// A partial route gets the player closer so the rest can be planned once more chunks load.
		if (best != null && best.parent != null) {
			reached = best;
			status = Status.PARTIAL;
		} else {
			status = Status.FAILED;
		}
	}

	public List<Node> result() {
		List<Node> path = new ArrayList<>();
		for (Node node = reached; node != null; node = node.parent) {
			path.add(node);
		}
		Collections.reverse(path);
		// "Closest to the goal so far" can easily be the bottom of a hole. A partial route mustn't end by dropping somewhere it
		// can't climb back from, because the next leg has to start there and it may have nowhere to go.
		if (status == Status.PARTIAL && !legacy) {
			// Nor should it end out in water: planning the next leg from the shore lets it look for a way round. On a lake too big to
			// see across, though, that leaves nowhere to go, and swimming on is the only way of getting any closer.
			List<Node> untrimmed = new ArrayList<>(path);
			trimEnd(path, config.expertMovement);
			if (config.expertMovement && goalDistance(path.get(path.size() - 1)) > goalDistance(path.get(0)) - MIN_TRIMMED_PROGRESS) {
				trimEnd(untrimmed, false);
				return untrimmed;
			}
		}
		return path;
	}

	private void trimEnd(List<Node> path, boolean trimWater) {
		while (path.size() > 2) {
			Node last = path.get(path.size() - 1);
			Node previous = path.get(path.size() - 2);
			boolean inWater = trimWater && scanner.floorCell(last.x, last.y, last.z).water();
			if (previous.standY - last.standY <= maxRise && !inWater) {
				break;
			}
			path.remove(path.size() - 1);
		}
	}

	private double goalDistance(Node node) {
		double dx = node.x - goal.getX();
		double dz = node.z - goal.getZ();
		return Math.sqrt(dx * dx + dz * dz);
	}

	private boolean isGoal(Node node) {
		return node.x == goal.getX() && node.z == goal.getZ() && Math.abs(node.y - goal.getY()) <= 1;
	}

	private double heuristic(Node node) {
		double dx = node.x - goal.getX();
		double dz = node.z - goal.getZ();
		double distance = Math.sqrt(dx * dx + dz * dz);
		// Far from the goal, getting a good route quickly matters much more than proving it's the very best one.
		// It stays continuous with distance, so nothing about the search changes suddenly as the goal gets near.
		if (legacy || !config.expertMovement) {
			return distance * heuristicTicksPerBlock * HEURISTIC_WEIGHT + Math.abs(node.y - goal.getY()) * 0.5;
		}
		double weight = HEURISTIC_WEIGHT + Math.min(FAR_WEIGHT_BONUS, distance / FAR_WEIGHT_DISTANCE);
		// Being well below the destination means a long climb still to come, which is what keeps a route out of ravines it
		// can't get back out of. Being above just means dropping down, which is quick.
		double below = goal.getY() - node.y;
		double vertical = below > 0.0 ? below * CLIMB_ESTIMATE_TICKS : -below * 0.5;
		return distance * heuristicTicksPerBlock * weight * (keepToPaths ? PATH_HEURISTIC_SCALE : 1.0) + vertical;
	}

	/**
	 * The route to the highest place this search reached, for when nothing reachable gets any closer to the goal. That usually
	 * means being down in a hole, and getting up to see more of the world is the way out. Null if there's nowhere higher.
	 */
	public List<Node> escapeRoute() {
		if (highest == null || start == null || highest.standY < start.standY + MIN_ESCAPE_RISE) {
			return null;
		}
		List<Node> route = new ArrayList<>();
		for (Node node = highest; node != null; node = node.parent) {
			route.add(node);
		}
		Collections.reverse(route);
		return route;
	}

	/**
	 * Take-offs refused this trip (NavigationController.rememberRefusedTakeoff). Marking only where a refused fall lands put
	 * the same price on every way down into the same pool, so the nearest still won: on Galatea 23 routes in a row went off a
	 * giant mushroom's cap at the same spot, and the player stood there each time.
	 */
	public AStarPathfinder avoidingTakeoffs(Long2IntMap takeoffs) {
		this.failedTakeoffs = takeoffs;
		return this;
	}

	/**
	 * The player's motion at the start, when on the ground (the game keeps it after friction, so the next tick's move adds a
	 * tick's push to it). A route planned again while running along a ledge knows the player is already at speed there.
	 */
	public AStarPathfinder arrivingWith(double vx, double vz, boolean onGround) {
		startMoving = onGround && vx * vx + vz * vz > 1.0E-4;
		startVx = vx;
		startVz = vz;
		return this;
	}

	private boolean startMoving;
	private double startVx, startVz;

	/** A move the player leaves the ground for and can't take back: a gap jump, or a drop, swim or climb more than a block down. */
	static boolean isTakeoff(MoveType via, double fall) {
		return via == MoveType.GAP_JUMP || (via == MoveType.DROP || via == MoveType.SWIM || via == MoveType.CLIMB) && fall > TAKEOFF_FALL_BLOCKS;
	}

	private static final double TAKEOFF_FALL_BLOCKS = 1.0;

	private Node nodeAt(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		Node node = nodes.get(key);
		if (node != null) {
			return node;
		}
		double standY = scanner.standHeight(x, y, z);
		if (Double.isNaN(standY) || !scanner.fits(x, z, standY)) {
			return null;
		}
		node = new Node(x, y, z, standY);
		nodes.put(key, node);
		return node;
	}

	private void relax(Node from, Node to, MoveType via, double cost) {
		if (variety != null && via == MoveType.WALK) {
			cost *= variety.walkCostFactor(to.x, to.z);
		}
		long key = BlockPos.asLong(to.x, to.y, to.z);
		int failures = Math.max(failedMoves.get(key), via != MoveType.WALK ? failedJumpAreas.get(key) : 0);
		double g = from.g + cost + FAILED_MOVE_COST * failures;
		if (!failedTakeoffs.isEmpty() && isTakeoff(via, from.standY - to.standY)) {
			g += FAILED_MOVE_COST * failedTakeoffs.get(BlockPos.asLong(from.x, from.y, from.z));
		}
		if (config.expertMovement && !legacy && GuidanceField.QUALITY_COSTS && WorldScanner.CONFINE_TICKS > 0.0) {
			// exp/quality: closed-in places cost as they do in the field (WorldScanner.closedIn).
			g += WorldScanner.CONFINE_TICKS * scanner.hemmedIn(to.x, to.z, to.standY);
		}
		if (config.expertMovement && !legacy) {
			boolean fromWater = scanner.floorCell(from.x, from.y, from.z).water();
			boolean toWater = scanner.floorCell(to.x, to.y, to.z).water();
			if (fromWater != toWater) {
				g += toWater ? WATER_ENTRY_TICKS : WATER_EXIT_TICKS;
			}
		}
		if (g >= to.g || to.closed) {
			return;
		}
		to.g = g;
		to.parent = from;
		to.via = via;
		to.h = heuristic(to);
		to.f = g + to.h;
		open.add(new QueueEntry(to, to.f, queued++));
	}

	private void expand(Node node) {
		if (scanner.cell(node.x, node.y, node.z).climbable()) {
			addClimbMoves(node);
		}
		for (int[] direction : DIRECTIONS) {
			int dx = direction[0];
			int dz = direction[1];
			boolean walkedFlat = addStepMove(node, dx, dz);
			if (config.allowParkour && !walkedFlat) {
				if (legacy) {
					if (dx == 0 || dz == 0) {
						addLegacyGapJumps(node, dx, dz);
					}
				} else {
					addGapJumps(node, dx, dz);
				}
			}
			if (config.allowParkour && config.expertMovement && !legacy && (dx == 0 || dz == 0)) {
				addObstacleJump(node, dx, dz);
			}
		}
	}

	/** exp/quality: a climb's ticks a block as the search prices them (WorldScanner.CLIMB_FACTOR; the legacy search unchanged). */
	private double climbTicks(double ticks) {
		return config.expertMovement && !legacy ? ticks * WorldScanner.CLIMB_FACTOR : ticks;
	}

	private void addClimbMoves(Node node) {
		if (scanner.cell(node.x, node.y + 1, node.z).climbable()) {
			Node up = nodeAt(node.x, node.y + 1, node.z);
			if (up != null) {
				relax(node, up, MoveType.CLIMB, climbTicks(CLIMB_UP_TICKS));
			}
		}
		Node down = nodeAt(node.x, node.y - 1, node.z);
		if (down != null && node.standY - down.standY <= 1.01) {
			relax(node, down, MoveType.CLIMB, climbTicks(CLIMB_DOWN_TICKS));
		}
	}

	/** Walks, steps, jumps up or drops into the neighbouring column. Returns true when the ground stays level enough to walk. */
	private boolean addStepMove(Node node, int dx, int dz) {
		boolean diagonal = dx != 0 && dz != 0;
		int nx = node.x + dx;
		int nz = node.z + dz;
		double distance = diagonal ? DIAGONAL : 1.0;
		double s = node.standY;
		boolean onLadder = scanner.cell(node.x, node.y, node.z).climbable();
		boolean inWater = scanner.floorCell(node.x, node.y, node.z).water();
		// Hanging on a ladder or vine there is no jumping, potion or not: climbing takes the feet to the top of the last block of
		// it and a step up is all there is from there. On Galatea's west hill, with Jump Boost IV, a route climbed a vine that
		// ends two blocks under the ledge it stepped off onto, and the player bobbed at the top for seven seconds. Standing on
		// the ground in a ladder or vine block, the player can jump as usual.
		boolean hanging = onLadder && !standsOnFloor(node);
		double riseLimit = inWater ? Math.min(maxRise, WATER_EXIT_RISE)
			: hanging ? Math.max(Math.min(maxRise, CLIMB_TOP_RISE), WATER_EXIT_RISE)
			: onLadder ? Math.max(maxRise, WATER_EXIT_RISE)
			: maxRise;
		int top = node.y + (int) Math.ceil(riseLimit);
		int lowest = node.y - 64;
		double height = scanner.playerHeight();
		for (int y = top; y >= lowest; y--) {
			double landing = scanner.standHeight(nx, y, nz);
			if (Double.isNaN(landing)) {
				if (scanner.cell(nx, y, nz).hazard() && scanner.cell(nx, y, nz).loaded()) {
					return false;
				}
				if (!scanner.cell(nx, y, nz).loaded()) {
					return false;
				}
				continue;
			}
			double rise = landing - s;
			if (rise > riseLimit) {
				continue;
			}
			// A ladder cell overhead isn't something to jump to: the same ladder is reachable at ground level.
			if (rise > 0.0 && scanner.cell(nx, y, nz).climbable()) {
				continue;
			}
			// Same limit as for gaps: a jump up to within a few tenths of the jump's peak has to be timed almost perfectly. Allowed
			// for jumps up, it replaced a forbidden gap jump on the Hub's way to the north village with a 4-block jump up that
			// Jump Boost IV only just reaches; the player fell short and took five extra seconds climbing back round.
			// Only for big jumps: an ordinary hop clears its small rises with a safe margin, and capping those changed routes
			// that were fine.
			if (!legacy && rise > BIG_JUMP_UP && rise > profile.jumpApex() * GAP_APEX_FRACTION) {
				continue;
			}
			if (rise > stepHeight) {
				// A ledge with room to stand under it is an overhang, not a step: running at it, the player ends up underneath
				// with the ledge over their head and can't jump at all.
				if (!legacy && scanner.clear(nx, nz, s, height)) {
					continue;
				}
				double clearance = legacy ? LEGACY_JUMP_CLEARANCE : rise + height + JUMP_UP_HEADROOM;
				if (cornersClear(node, dx, dz, s, clearance)
					&& scanner.clear(node.x, node.z, s, clearance)
					&& scanner.clear(nx, nz, landing, Math.max(height, s + clearance - landing))) {
					Node target = nodeAt(nx, y, nz);
					if (target != null) {
						if (onLadder) {
							relax(node, target, MoveType.CLIMB, distance * ticksPerBlock + rise * climbTicks(CLIMB_UP_TICKS));
						} else {
							double airtime = legacy ? 3.0 : Math.max(2.0, profile.ticksToRise(rise) * 0.6 + 1.0);
							if (config.expertMovement && !legacy) {
								// A player only lands while falling, so going up onto something takes the whole flight, not just the rise.
								// And with nowhere to go next, they also have to shed speed in mid-air.
								double walk = distance * ticksPerBlock * terrainFactor(target);
								double flight = Math.max(walk, Math.max(profile.airTicks(rise), walk) - flightCredit(target, dx, dz, rise, distance)) + 1.0;
								relax(node, target, MoveType.JUMP_UP, flight + hazardPenalty(target) + runOutPenalty(target, dx, dz) + climbTurnPenalty(node, dx, dz)
									+ dropTakeOffPenalty(node));
							} else {
								relax(node, target, MoveType.JUMP_UP, distance * ticksPerBlock * terrainFactor(target) + airtime + hazardPenalty(target));
							}
						}
					}
				}
				continue;
			}
			double fall = -rise;
			boolean toWater = scanner.cell(nx, y, nz).water();
			boolean toLadder = scanner.cell(nx, y, nz).climbable();
			double headTop = Math.max(s, landing) + height;
			if (!scanner.clear(nx, nz, landing, headTop - landing)
				|| !scanner.clear(node.x, node.z, s, headTop - s)
				|| !cornersClear(node, dx, dz, Math.max(s, landing), height)) {
				return false;
			}
			if (fall > maxFall && !toWater && !toLadder) {
				return false;
			}
			// Water makes a long fall safe only if the player comes down in it. Off a ledge they drift on, and into a one-block
			// shaft on Galatea's giant mushroom there was no speed slow enough to land in it: the player jumped the shaft instead,
			// onto a ledge with no way on.
			if (toWater && fall > maxFall && !driftLandsSafely(nx + dx, nz + dz, s)) {
				return false;
			}
			Node target = nodeAt(nx, y, nz);
			if (target == null) {
				return false;
			}
			double cost = distance * ticksPerBlock * terrainFactor(target) + hazardPenalty(target) + turnPenalty(node, dx, dz);
			if (toWater) {
				relax(node, target, MoveType.SWIM, cost);
				return true;
			}
			if (toLadder && fall > stepHeight) {
				// Not hanging on one vine down onto the vine beside it, for the same reason as the level move below: there is no
				// ground to step from. On Galatea, where vines had spread beside a climb, a route went from the top of the climb
				// diagonally down onto the next vine; the climber let go at the top, fell back onto the vine and climbed again,
				// over and over, for 2 s until the stuck check planned again.
				if (!hanging) {
					relax(node, target, MoveType.CLIMB, cost + fall * climbTicks(CLIMB_DOWN_TICKS));
				}
				return false;
			}
			if (fall <= stepHeight) {
				// Not sideways from one ladder to the ladder beside it. It reads as a level walk, but it is done hanging in the
				// air: on the double ladder up from the Forge in the Dwarven Mines a route changed ladders half-way up, the
				// planner had no ground to plan on, and the player came off and fell eight blocks.
				if (onLadder && toLadder) {
					return false;
				}
				relax(node, target, MoveType.WALK, cost);
				return true;
			}
			double fallCost = legacy ? Math.sqrt(fall) * 6.0 * 0.35 : profile.fallTicks(fall) * 0.35;
			if (config.expertMovement && !legacy && isPit(target)) {
				fallCost += PIT_LANDING_COST;
			}
			relax(node, target, MoveType.DROP, cost + fallCost);
			return fall < 1.0;
		}
		return false;
	}

	/**
	 * Jumps across gaps of any width this player can actually clear, in any direction. Reach comes from the live profile:
	 * it depends on the running speed that the available run-up can build, and on the height difference to the landing.
	 */
	private void addGapJumps(Node node, int dx, int dz) {
		boolean diagonal = dx != 0 && dz != 0;
		double unit = diagonal ? DIAGONAL : 1.0;
		double s = node.standY;
		double height = scanner.playerHeight();
		double arcClearance = height + ARC_CLEARANCE;
		if (scanner.floorCell(node.x, node.y, node.z).water() || scanner.cell(node.x, node.y, node.z).climbable()) {
			return;
		}
		if (!scanner.clear(node.x, node.z, s, arcClearance)) {
			return;
		}
		double runUpMove = profile.moveAfterRunUp(availableRunUp(node, dx, dz));
		// The speed the player brings to the take-off, for how tight the jump is (not for whether it can be made).
		double arrivingMove = ROUTE_RUNUP ? Math.max(runUpMove, arrivingMove(node, dx, dz)) : runUpMove;
		int riseTop = (int) Math.ceil(maxRise);
		double farthest = profile.jumpReach(-Math.min(maxFall, 3.0), profile.steadyMovePerTick());
		int maxDistance = Math.min(MAX_GAP_DISTANCE, (int) ((farthest + 0.6) / unit) + 2);
		for (int distance = 1; distance <= maxDistance; distance++) {
			int cx = node.x + dx * distance;
			int cz = node.z + dz * distance;
			if (distance >= 2) {
				double gap = (distance - 1) * unit;
				for (int y = node.y + riseTop; y >= node.y - (int) Math.ceil(maxFall); y--) {
					double landing = scanner.standHeight(cx, y, cz);
					if (Double.isNaN(landing)) {
						continue;
					}
					double rise = landing - s;
					if (rise > maxRise || -rise > maxFall) {
						continue;
					}
					// A jump comes down from the top of its arc, not from the take-off, so the landing falls the drop and the jump's
					// height together. The drop alone was held to the safe fall, and the movement planner refuses the whole: on
					// Galatea's west hill a jump 2 blocks down falls 3.25, and the player ran to the edge, found nothing safe, backed
					// off for a run-up that couldn't help, and planned again, every time. Water takes any fall.
					if (profile.jumpApex() - rise > jumpFallLimit && !scanner.cell(cx, y, cz).water()) {
						continue;
					}
					// Across a gap, a landing right at the top of the jump has to be hit almost exactly while still moving
					// forward. With Jump Boost IV a 4-block rise over a gap on the Barn was missed again and again.
					if (!legacy && rise > profile.jumpApex() * GAP_APEX_FRACTION) {
						continue;
					}
					double reach = profile.jumpReach(rise, runUpMove);
					// The player can leave from just past the edge and arrive just short of the next block.
					if (Double.isNaN(reach) || reach < gap - profile.width + config.safetyMargin) {
						continue;
					}
					double headTop = Math.max(s, landing) + height;
					if (!scanner.clear(cx, cz, landing, headTop - landing)) {
						continue;
					}
					// Diagonally, the last step into the landing passes the corners of the two blocks beside it, and a body 0.6
					// wide brushes both. The corners of the blocks crossed before it are checked on the way past them, but not
					// this last pair: on Galatea a 3-block diagonal jump clipped a wall's corner there, fell short into the gap,
					// and after a run-up went into the same corner again, a walker trying to go through the wall.
					if (!legacy && diagonal && !cornersClearAt(cx - dx, cz - dz, dx, dz, landing, headTop - landing)) {
						continue;
					}
					// Up onto something higher, the head has to rise the whole height of the climb, over the take-off block and
					// over everything the jump crosses on the way, as a jump up to the next block has to. The arc's own check
					// above looks only 0.6 over a standing player's head. With Jump Boost IV, on Galatea's west hill, a route went
					// up a tree in 2-block jumps between its leaves with a leaf a block over the head: the jump stopped there, a
					// block short, and the player fell back through the branches and ran into the trunk, again and again.
					if (!legacy && !headroomAlong(node, dx, dz, distance, s, rise + height + JUMP_UP_HEADROOM)) {
						continue;
					}
					Node target = nodeAt(cx, y, cz);
					if (target == null) {
						continue;
					}
					// A ladder is somewhere to climb from the bottom, not somewhere to land. A jump aimed at the middle of one
					// caught the ladder on the way past and hung there, with a route that said it was still in the air.
					if (scanner.cell(cx, y, cz).climbable()) {
						continue;
					}
					double airTime = profile.airTicks(rise);
					// How tight the jump is goes by the speed the player really has at the take-off. Worked out for a standing jump,
					// a jump the route runs into at full speed 45 degrees off was "tight" by 15 ticks: on Galatea's west hill that
					// sent the route down a block onto a one-block ledge to jump from, and the player coasted at the lip every time.
					double arrivingReach = profile.jumpReach(rise, arrivingMove);
					double tightReach = Double.isNaN(arrivingReach) ? reach : Math.max(reach, arrivingReach);
					double walk = distance * unit * ticksPerBlock;
					double cost = Math.max(walk, Math.max(airTime, walk) - flightCredit(target, dx, dz, rise, distance * unit)) + 2.0 + hazardPenalty(target) * 2.0 + runOutPenalty(target, dx, dz)
						+ takeOffPenalty(node, dx, dz, rise, tightReach, gap - profile.width + config.safetyMargin) + dropTakeOffPenalty(node);
					relax(node, target, MoveType.GAP_JUMP, cost);
					// The bottom of a pit or the top of a wall is a landing too, but neither may stop the search for the far side.
					if (Math.abs(rise) <= stepHeight) {
						return;
					}
					break;
				}
			}
			boolean flatPass = scanner.clear(cx, cz, s, arcClearance) && (!diagonal || cornersClearAt(node.x + dx * (distance - 1), node.z + dz * (distance - 1), dx, dz, s, arcClearance));
			if (!flatPass && !(config.expertMovement && !diagonal && arcClearsColumn(cx, cz, s, distance, runUpMove, height))) {
				return;
			}
		}
	}

	/**
	 * A jump over something in the way. Take-off has to come a few blocks before the obstacle, on ground that's still perfectly
	 * walkable, so this looks ahead for one. It's what lets a strong jumper clear a wall in one continuous arc rather than
	 * landing on top of it or going the long way round.
	 */
	private void addObstacleJump(Node node, int dx, int dz) {
		double s = node.standY;
		double height = scanner.playerHeight();
		if (scanner.floorCell(node.x, node.y, node.z).water() || scanner.cell(node.x, node.y, node.z).climbable()) {
			return;
		}
		if (!scanner.clear(node.x, node.z, s, height + ARC_CLEARANCE)) {
			return;
		}
		double farthest = profile.jumpReach(0.0, profile.steadyMovePerTick());
		if (Double.isNaN(farthest)) {
			return;
		}
		double runUpMove = profile.moveAfterRunUp(availableRunUp(node, dx, dz));
		int maxDistance = Math.min(MAX_GAP_DISTANCE, (int) (farthest + 1.0));
		boolean passedObstacle = false;
		for (int distance = 1; distance <= maxDistance; distance++) {
			int cx = node.x + dx * distance;
			int cz = node.z + dz * distance;
			boolean open = scanner.clear(cx, cz, s, height);
			if (!open) {
				if (!arcClearsColumn(cx, cz, s, distance, runUpMove, height)) {
					return;
				}
				passedObstacle = true;
				continue;
			}
			if (!passedObstacle) {
				// Too far from anything to be worth jumping for yet.
				if (distance >= OBSTACLE_LOOK_BLOCKS) {
					return;
				}
				continue;
			}
			double landing = scanner.standHeight(cx, node.y, cz);
			if (Double.isNaN(landing) || Math.abs(landing - s) > stepHeight || profile.jumpApex() - (landing - s) > jumpFallLimit) {
				continue;
			}
			double reach = profile.jumpReach(landing - s, runUpMove);
			if (Double.isNaN(reach) || reach < distance - 1 - profile.width + config.safetyMargin) {
				return;
			}
			Node target = nodeAt(cx, node.y, cz);
			if (target != null && !scanner.cell(cx, node.y, cz).climbable()) {
				double cost = Math.max(profile.airTicks(landing - s), distance * ticksPerBlock) + 2.0 + hazardPenalty(target) * 2.0;
				relax(node, target, MoveType.GAP_JUMP, cost);
			}
			return;
		}
	}

	/**
	 * Whether a jump across a gap has room for the head to rise this far above the take-off: over the take-off block, and over
	 * each block it crosses before the landing (with the corners between them, going diagonally). A block crossed with something
	 * under the arc (an obstacle jumped over) was already held to the arc's own height, so only open ones are looked at here.
	 */
	private boolean headroomAlong(Node node, int dx, int dz, int distance, double s, double clearance) {
		double arcClearance = scanner.playerHeight() + ARC_CLEARANCE;
		if (clearance <= arcClearance) {
			return true;
		}
		if (!scanner.clear(node.x, node.z, s, clearance)) {
			return false;
		}
		for (int k = 1; k < distance; k++) {
			int x = node.x + dx * k;
			int z = node.z + dz * k;
			if (scanner.clear(x, z, s, arcClearance) && !scanner.clear(x, z, s, clearance)) {
				return false;
			}
			if (!cornersClearAt(node.x + dx * (k - 1), node.z + dz * (k - 1), dx, dz, s, clearance)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Follows the real jump curve across this column, from the earliest and latest points the player could leave the take-off
	 * block. If an obstacle is lower than the curve the whole way, and anything overhead is higher, the jump passes over it.
	 */
	private boolean arcClearsColumn(int x, int z, double s, int distance, double startMove, double height) {
		double half = profile.width / 2.0;
		double low = Double.POSITIVE_INFINITY;
		double high = Double.NEGATIVE_INFINITY;
		for (double takeOff : new double[] {0.0, TAKE_OFF_EDGE_OFFSET}) {
			double[] arc = profile.arcHeightBetween(distance - 0.5 - half - takeOff, distance + 0.5 + half - takeOff, startMove);
			if (arc == null) {
				return false;
			}
			low = Math.min(low, arc[0]);
			high = Math.max(high, arc[1]);
		}
		return scanner.clear(x, z, s + low + ARC_MARGIN, high - low + height);
	}

	/**
	 * Run-up space behind a take-off only helps if the player is already moving that way. Arriving from the side means
	 * stopping and backing up first, which takes real time. A jump near the limit of this player's reach also leaves little
	 * room for error, so both cost extra, which steers routes away from them unless they're really worth it.
	 */
	private double takeOffPenalty(Node node, int dx, int dz, double rise, double reach, double needed) {
		double penalty = reach - needed < TIGHT_JUMP_MARGIN ? TIGHT_JUMP_COST : 0.0;
		if (node.parent == null) {
			// Starting here, standing still, there is no speed going the wrong way to lose first.
			return penalty;
		}
		// Lined up means the whole run-up the jump needs goes its way, not just the last step: on Galatea's west hill a route
		// came down a drop heading south, took one diagonal step and then a 4-block diagonal jump, and in the Dwarven Mines one
		// ran west and jumped south-west. Moving the wrong way at the edge, no jump the walker could make landed, so it stopped
		// there (once sliding off the edge as it braked), backed up and tried again: it looked as if it lost its nerve.
		int runUp = runUpNeeded(rise, needed);
		return runUp == 0 || stepsTowards(node, dx, dz, runUp) >= runUp ? penalty : penalty + SIDEWAYS_TAKE_OFF_COST;
	}

	/** The fewest blocks of run-up that make a jump this long, 0 when a standing jump does. */
	private int runUpNeeded(double rise, double needed) {
		for (int blocks = 0; blocks < MAX_RUN_UP_CHECK; blocks++) {
			double reach = profile.jumpReach(rise, profile.moveAfterRunUp(blocks));
			if (!Double.isNaN(reach) && reach >= needed) {
				return blocks;
			}
		}
		return MAX_RUN_UP_CHECK;
	}

	/** How many of the steps that led to this node, up to this many, went this way. */
	private static int stepsTowards(Node node, int dx, int dz, int wanted) {
		int count = 0;
		Node at = node;
		while (count < wanted && at.parent != null && Integer.signum(at.x - at.parent.x) == dx && Integer.signum(at.z - at.parent.z) == dz) {
			count++;
			at = at.parent;
		}
		return count;
	}

	/**
	 * A landing spot with at most one neighbour at its own level is a pit: a one-block nook or shaft. Dropping into one with
	 * momentum lands beside it as often as in it (the Hub's spiral stairwell), and the player then has to turn round and try again.
	 */
	private boolean isPit(Node target) {
		int level = 0;
		int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] side : sides) {
			double beside = scanner.standHeight(target.x + side[0], target.y, target.z + side[1]);
			if (!Double.isNaN(beside) && Math.abs(beside - target.standY) <= stepHeight) {
				level++;
			}
		}
		return level <= 1;
	}

	/**
	 * Whether a player who comes off a ledge into a long fall to water and drifts one column too far (bx, bz) still lands safely:
	 * a wall there at the ledge's height stops the drift, or the first place to come down in that column is water or no further
	 * below the ledge than a safe fall. Leaving a ledge, the player carries on about eleven times their speed at the lip, so a
	 * one-block shaft can't be hit from a walk.
	 */
	private boolean driftLandsSafely(int bx, int bz, double ledge) {
		int from = (int) Math.floor(ledge + 1.0E-4);
		for (int y = from; y <= from + 1; y++) {
			WorldScanner.Cell cell = scanner.cell(bx, y, bz);
			if (cell.loaded() && !cell.empty() && !cell.climbable() && !cell.hazard()) {
				return true;
			}
		}
		for (int y = from; y >= from - DRIFT_SCAN_BLOCKS; y--) {
			WorldScanner.Cell cell = scanner.cell(bx, y, bz);
			if (!cell.loaded() || cell.hazard()) {
				return false;
			}
			double landing = scanner.standHeight(bx, y, bz);
			if (!Double.isNaN(landing)) {
				return cell.water() || ledge - landing <= maxFall;
			}
		}
		return false;
	}

	/**
	 * FLIGHT_CREDIT: the ticks of running a jump's flight saves past its landing block. A flight at full speed lands
	 * jumpReach(rise) from the take-off; what lies past the landing block, along the jump's line, is ground the route would
	 * otherwise pay to run across after it. Only level, open ground straight on counts, up to where it stops, and only if the
	 * route goes on that way: a route that turns there can't use the flight's carry, and the credit assumes it doesn't.
	 */
	private double flightCredit(Node target, int dx, int dz, double rise, double distance) {
		if (!FLIGHT_CREDIT || legacy || !config.expertMovement) {
			return 0.0;
		}
		double reach = profile.jumpReach(rise, profile.steadyMovePerTick());
		if (Double.isNaN(reach) || reach <= distance) {
			return 0.0;
		}
		double unit = dx != 0 && dz != 0 ? DIAGONAL : 1.0;
		double height = scanner.playerHeight();
		double carried = 0.0;
		for (int k = 1; k <= FLIGHT_CREDIT_MAX_BLOCKS && carried < reach - distance; k++) {
			int x = target.x + dx * k;
			int z = target.z + dz * k;
			double ground = scanner.standHeight(x, target.y, z);
			if (Double.isNaN(ground) || Math.abs(ground - target.standY) > 0.01 || !scanner.clear(x, z, ground, height)
				|| dx != 0 && dz != 0 && !cornersClearAt(x - dx, z - dz, dx, dz, ground, height)) {
				break;
			}
			carried = Math.min(reach - distance, k * unit);
		}
		return carried * ticksPerBlock;
	}

	/** A landing with nothing beyond it is harder at speed, because the player must shed momentum before they arrive. */
	private double runOutPenalty(Node target, int dx, int dz) {
		double beyond = scanner.standHeight(target.x + dx, target.y, target.z + dz);
		if (!Double.isNaN(beyond)) {
			return 0.0;
		}
		return profile.steadyMovePerTick() * 12.0;
	}

	/** Sprint jumps over 1 to 3 block gaps, with fixed vanilla limits. Only the v1 comparison controller uses this. */
	private void addLegacyGapJumps(Node node, int dx, int dz) {
		double s = node.standY;
		if (!scanner.clear(node.x, node.z, s, LEGACY_JUMP_CLEARANCE)) {
			return;
		}
		int runUp = Math.min(3, availableRunUp(node, dx, dz));
		for (int distance = 1; distance <= 4; distance++) {
			int cx = node.x + dx * distance;
			int cz = node.z + dz * distance;
			if (distance >= 2) {
				for (int y = node.y + 1; y >= node.y - 2; y--) {
					double landing = scanner.standHeight(cx, y, cz);
					if (Double.isNaN(landing)) {
						continue;
					}
					double rise = landing - s;
					if (rise > 1.0 || rise < -config.maxFallBlocks) {
						continue;
					}
					int required = distance + (rise > 0.1 ? 1 : 0) + (rise < -0.5 ? -1 : 0);
					if (required > 4 || required == 4 && runUp < 2 || required == 3 && runUp < 1) {
						continue;
					}
					Node target = nodeAt(cx, y, cz);
					if (target == null) {
						continue;
					}
					relax(node, target, MoveType.GAP_JUMP, distance * ticksPerBlock * 0.95 + 2.0 + hazardPenalty(target) * 2.0);
					return;
				}
			}
			if (!scanner.clear(cx, cz, s, LEGACY_JUMP_CLEARANCE)) {
				return;
			}
		}
	}

	/** Level ground behind the take-off. The bot can use it whichever way it arrived, backing up first if it has to. */
	private int availableRunUp(Node node, int dx, int dz) {
		int count = 0;
		while (count < MAX_RUN_UP_CHECK) {
			int x = node.x - dx * (count + 1);
			int z = node.z - dz * (count + 1);
			double stand = scanner.standHeight(x, node.y, z);
			if (Double.isNaN(stand) || Math.abs(stand - node.standY) > 0.01 || !scanner.fits(x, z, stand)) {
				break;
			}
			count++;
		}
		return count;
	}

	/**
	 * Move per tick the player brings to a take-off along the route itself: level walking steps on the way in that go within
	 * 45 degrees of the jump (on the ground the speed turns that far within a tick or two), and, where those steps go back to
	 * the search's start, the player's own speed that way.
	 */
	private double arrivingMove(Node node, int dx, int dz) {
		int steps = 0;
		Node at = node;
		while (steps < MAX_RUN_UP_CHECK && at.parent != null && at.via == MoveType.WALK && Math.abs(at.parent.standY - node.standY) <= 0.01) {
			int sx = Integer.signum(at.x - at.parent.x);
			int sz = Integer.signum(at.z - at.parent.z);
			// Of the eight directions, those within 45 degrees of the jump's have a positive dot product with it.
			if (sx * dx + sz * dz <= 0) {
				break;
			}
			steps++;
			at = at.parent;
		}
		double move = profile.moveAfterRunUp(steps);
		if (at.parent == null && startMoving && Math.abs(at.standY - node.standY) <= 0.01) {
			double along = (startVx * dx + startVz * dz) / Math.sqrt(dx * dx + dz * dz);
			if (along >= Math.sqrt(startVx * startVx + startVz * startVz) * 0.7) {
				move = Math.max(move, Math.min(profile.steadyMovePerTick(), along + profile.groundAccelPerTick()));
			}
		}
		return move;
	}

	/**
	 * Ticks lost slowing down so that a drop comes down where the next jump leaves from. The jump has to wait for the drop to
	 * land, and off a ledge at running speed the player carries on about the fall's ticks times that speed before landing. With
	 * less level ground than that ahead of the landing, the player has to slow at the lip, and the fall goes by at the lower
	 * speed. On Galatea's west hill a route dropped a block onto a one-block ledge and jumped up from it: the player coasted at
	 * the lip from 14 to about 4 b/s, every time, while a direct jump from the ledge above went to the same place.
	 */
	private double dropTakeOffPenalty(Node node) {
		if (!DROP_TAKEOFF || legacy || node.parent == null || node.via != MoveType.DROP) {
			return 0.0;
		}
		double fall = node.parent.standY - node.standY;
		if (fall <= stepHeight) {
			return 0.0;
		}
		int dx = Integer.signum(node.x - node.parent.x);
		int dz = Integer.signum(node.z - node.parent.z);
		int ahead = 0;
		while (ahead < MAX_RUN_UP_CHECK) {
			int x = node.x + dx * (ahead + 1);
			int z = node.z + dz * (ahead + 1);
			double stand = scanner.standHeight(x, node.y, z);
			if (Double.isNaN(stand) || Math.abs(stand - node.standY) > 0.01 || !scanner.fits(x, z, stand)) {
				break;
			}
			ahead++;
		}
		double room = (ahead + 1) * (dx != 0 && dz != 0 ? DIAGONAL : 1.0);
		double ticks = profile.fallTicks(fall);
		double carry = profile.steadyMovePerTick() * ticks;
		return carry <= room ? 0.0 : ticks * (1.0 - room / carry);
	}

	/** Whether there is a floor under a node's feet to jump from: a full block, not a ladder, vine or water. */
	private boolean standsOnFloor(Node node) {
		WorldScanner.Cell below = scanner.cell(node.x, node.y - 1, node.z);
		return below.loaded() && !below.empty() && !below.climbable() && below.maxY() >= 0.99F;
	}

	private boolean cornersClear(Node node, int dx, int dz, double fromY, double height) {
		return cornersClearAt(node.x, node.z, dx, dz, fromY, height);
	}

	private boolean cornersClearAt(int x, int z, int dx, int dz, double fromY, double height) {
		if (dx == 0 || dz == 0) {
			return true;
		}
		return scanner.clear(x + dx, z, fromY, height) && scanner.clear(x, z + dz, fromY, height);
	}

	/**
	 * Ticks a block of water at the surface takes: swimming where it is deep enough, wading where it isn't, and more where it
	 * flows. The smoother holds a straightened swim to the same prices, so a line across a lake doesn't cut over the shallows.
	 */
	static double waterTicksPerBlock(WorldScanner scanner, int x, int y, int z) {
		boolean deep = scanner.cell(x, y - 1, z).water();
		return (deep ? DEEP_SWIM_TICKS_PER_BLOCK : SHALLOW_WATER_TICKS_PER_BLOCK) + (scanner.floorCell(x, y, z).flowing() ? FLOWING_WATER_EXTRA_TICKS : 0.0);
	}

	private double terrainFactor(Node node) {
		WorldScanner.Cell floor = scanner.floorCell(node.x, node.y, node.z);
		if (floor.water()) {
			if (config.expertMovement && !legacy) {
				// Swim speed doesn't change with Speed effects at all, so its time has to be absolute, not a share of running
				// time. Priced as a multiple of a fast runner's pace, water looks far cheaper than it really is.
				return waterTicksPerBlock(scanner, node.x, node.y, node.z) / ticksPerBlock;
			}
			return floor.flowing() ? WATER_FACTOR + 1.0 : WATER_FACTOR;
		}
		double factor = floor.speedFactor() < 1.0F ? 1.0 / floor.speedFactor() : 1.0;
		if (floor.avoid()) {
			factor += 3.0;
		}
		if (keepToPaths) {
			factor *= scanner.pathArea(node.x, node.y, node.z) ? ON_PATH_FACTOR : OFF_PATH_FACTOR;
		}
		return keepToMiddle ? factor * (1.0 + EDGE_COST[roomAround(node)]) : factor;
	}

	/**
	 * How many blocks of the same ground lie round this node in every direction before something else begins, from 1 (right
	 * beside it) to 4 (three clear blocks all round). Something else is a wall, a drop, a hazard or anywhere the player
	 * could not just step to; and for a node on a built path, ground that is not path. So the middle of a corridor, a
	 * walkway or a track counts as roomier than its sides, and pricing the sides higher (EDGE_COST) puts the route down the
	 * middle. Without it the fastest line is the shortest one, which runs along the inside wall of every bend and down the
	 * edge of every track.
	 */
	private int roomAround(Node node) {
		if (node.room != 0) {
			return node.room;
		}
		boolean onPath = keepToPaths && scanner.pathArea(node.x, node.y, node.z);
		int room = ROOM_CHECKED + 1;
		search:
		for (int r = 1; r <= ROOM_CHECKED; r++) {
			for (int[] way : EIGHT_WAYS) {
				if (!isSameGround(node.x + way[0] * r, node.z + way[1] * r, node.standY, r, onPath)) {
					room = r;
					break search;
				}
			}
		}
		node.room = (byte) room;
		return room;
	}

	/** Whether a player r blocks away at height standY could have walked to this column: ground at about that height (a step a block), with room to stand. */
	private boolean isSameGround(int x, int z, double standY, int r, boolean mustBePath) {
		int base = (int) Math.floor(standY);
		int reach = r == 1 ? 1 : 2;
		for (int y = base + reach; y >= base - reach; y--) {
			double stand = scanner.standHeight(x, y, z);
			if (Double.isNaN(stand) || Math.abs(stand - standY) > stepHeight * r + 0.01) {
				continue;
			}
			if (!scanner.fits(x, z, stand)) {
				return false;
			}
			WorldScanner.Cell floor = scanner.floorCell(x, y, z);
			return !floor.water() && !floor.avoid() && (!mustBePath || scanner.pathArea(x, y, z));
		}
		return false;
	}

	private static final int ROOM_CHECKED = 3;
	private static final int[][] EIGHT_WAYS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
	/** Extra share of walking time by how much room a node has (index 1 to 4): right at an edge, one block in, two in, open. */
	private static final double[] EDGE_COST = {0.0, 0.45, 0.2, 0.07, 0.0};

	private double hazardPenalty(Node node) {
		return scanner.hazardNear(node.x, node.y, node.z) ? 6.0 * config.hazardCostNow : 0.0;
	}

	/**
	 * Turning between one climbing move and the next costs time in proportion to the turn. On a rough slope the route used to
	 * zigzag (diagonal, then straight, then the other diagonal) and the player's momentum carried them into the side of the
	 * next step: most Deep Caverns ascent collisions happened in the air during jumps up, while still moving along the route.
	 * A jump up pays only when the move before it also went up, whatever kind of move that was (a jump, or a walk up a slab
	 * or stair), so flat ground, a single step and jumps across gaps are unaffected.
	 */
	private double climbTurnPenalty(Node node, int dx, int dz) {
		if (legacy || !config.expertMovement || node.parent == null || node.standY <= node.parent.standY + 0.01) {
			return 0.0;
		}
		double px = Integer.signum(node.x - node.parent.x);
		double pz = Integer.signum(node.z - node.parent.z);
		double previous = Math.sqrt(px * px + pz * pz);
		double next = Math.sqrt(dx * dx + dz * dz);
		if (previous < 1.0E-6 || next < 1.0E-6) {
			return 0.0;
		}
		double cos = Math.max(-1.0, Math.min(1.0, (px * dx + pz * dz) / (previous * next)));
		return CLIMB_TURN_TICKS * Math.toDegrees(Math.acos(cos)) / 45.0;
	}

	private static double turnPenalty(Node node, int dx, int dz) {
		if (node.parent == null) {
			return 0.0;
		}
		return Integer.signum(node.x - node.parent.x) == dx && Integer.signum(node.z - node.parent.z) == dz ? 0.0 : 0.25;
	}
}
