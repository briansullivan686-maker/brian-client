package com.pathwalker.navigation;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import com.pathwalker.movement.MovementController;
import com.pathwalker.movement.MovementProfile;
import com.pathwalker.safety.RecoveryController;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import com.pathwalker.testing.TripLog;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/** Owns the trip: destination, state, planning, following, recovery and trip statistics. */
public final class NavigationController {
	public enum State { IDLE, PLANNING, FOLLOWING, WAITING_FOR_WORLD, SETTLING, PAUSED, ARRIVED, FAILED }

	/**
	 * Search work allowed per tick, in node expansions (see AStarPathfinder.step for why it isn't time). With no route yet
	 * the player is standing still, so the search can have most of the tick; once they're running on an old route it has to
	 * leave room for the movement planner. The figures are the old time budgets (6 ms and 30 ms here, 15 ms and 30 ms for
	 * legs, 15 ms for a repair) at the rate measured on the development machine: 19,027 expansions in 556 ms on the Hub,
	 * about 34 a millisecond.
	 */
	private static final int PLANNING_EXPANSIONS = 200;
	private static final int WAITING_PLANNING_EXPANSIONS = 1000;
	/**
	 * In normal play a search step also ends once it has taken this long, so a machine too slow for the budgets above
	 * doesn't lose its frame rate to them. About twice what the budget takes on the machine they were measured on.
	 * Benchmarks ignore it.
	 */
	private static final long PLANNING_SAFETY_NANOS = 12_000_000L;
	private static final long WAITING_PLANNING_SAFETY_NANOS = 60_000_000L;
	/**
	 * A search from a standstill run on its own thread (SearchRun) goes in steps this size, so a newer search or a stop is
	 * noticed within a few milliseconds. Each step still has the safety limit, and the whole search the same compute limit.
	 */
	private static final int THREAD_STEP_EXPANSIONS = 250;
	private static final long THREAD_STEP_SAFETY_NANOS = 60_000_000L;
	/** How long after a trip starts its ticks are watched for a hitch on the game thread (noteStartTick): three seconds. */
	private static final int START_WATCH_TICKS = 60;
	private static final double ARRIVAL_RADIUS = 0.6;
	private static final double NEAR_ARRIVAL_RADIUS = 1.0;
	/** Sliding past the destination by more than this while stopping means walking back rather than giving up. */
	private static final double SETTLE_RADIUS = 2.0;
	private static final double PAST_END_RADIUS = 4.0;
	private static final double PAST_END_TOLERANCE = 0.05;
	private static final double SETTLED_SPEED = 0.02;
	private static final double REPLAN_BEFORE_PARTIAL_END = 6.0;
	private static final double PARTIAL_END_SECONDS = 40.0;
	private static final int ESCAPE_AFTER_WAIT_TICKS = 40;
	private static final int MAX_ESCAPE_ROUTES = 6;
	private static final int LOADED_CHECK_CHUNKS = 2;
	/** The next leg's search, per tick: while there is still route ahead, and once the player has run out of it. */
	private static final int LEG_PLANNING_EXPANSIONS = 500;
	private static final int LEG_LATE_EXPANSIONS = 1000;
	private static final long LEG_PLANNING_SAFETY_NANOS = 30_000_000L;
	private static final long LEG_LATE_SAFETY_NANOS = 60_000_000L;
	private static final double LEG_LOOKAHEAD_TICKS = 90.0;
	private static final double LEG_LOOKAHEAD_MIN_BLOCKS = 24.0;
	private static final int LEG_RETRY_TICKS = 20;
	private static final double LEG_JOIN_SEARCH_BLOCKS = 16.0;
	/** How far along a module's laid-out route the player is looked for when a leg is joined to it. */
	private static final double LOOP_JOIN_BLOCKS = 12.0;
	private static final int REPAIR_AHEAD_NODES = 12;
	private static final int REPAIR_SAME_SPOT_BLOCKS = 3;
	/** A local repair gets one step: a way round has to be found within this much search or it isn't a short way round. */
	private static final int REPAIR_EXPANSIONS = 500;
	private static final long REPAIR_SAFETY_NANOS = 30_000_000L;
	private static final int REPAIR_MAX_STRETCH = 2;
	private static final int REPAIR_SLACK_NODES = 6;
	private static final int STALL_WINDOW_TICKS = 40;
	private static final double STALL_MIN_BLOCKS = 1.0;
	/** Development switch (PATHWALKER_FUTILE_JUMP_REPLAN=0 turns it off): a forced jump found futile means a replan at once. */
	private static final boolean FUTILE_JUMP_REPLAN = !"0".equals(System.getenv("PATHWALKER_FUTILE_JUMP_REPLAN"));
	private static final int MAX_PARTIAL_LEGS = 512;
	private static final int MIN_TICKS_BETWEEN_LEGS = 20;
	private static final int NOTHING_SAFE_REPLAN_TICKS = 6;
	private static final int PLAY_WARM_UP_PLANS = 60;
	private static final long PLAY_WARM_UP_MILLIS = 300L;
	private static final double JOIN_HEIGHT_WEIGHT = 4.0;
	private static final double JOIN_MAX_HEIGHT_GAP = 1.2;
	private static final int WORLD_WAIT_RETRY_TICKS = 20;
	private static final int WORLD_WAIT_LIMIT_TICKS = 600;
	private static final double WORLD_CHECK_MIN_BLOCKS = 8.0;
	private static final double WORLD_CHECK_TICKS = 30.0;
	private static final int STOP_DETECT_TICKS = 4;
	private static final double STOPPED_MOVE = 0.01;
	private static final int SPEED_WINDOW_TICKS = 20;
	private static final int CORRECTION_WINDOW_TICKS = 200;
	private static final int MAX_CORRECTIONS_IN_WINDOW = 10;
	private static final double GOAL_PROGRESS_FOR_LEG = 1.0;
	/**
	 * Development switch (PATHWALKER_LEG_LOOP=0 turns it off): a joined leg that comes back to beside the route ahead gets a way
	 * straight across the gap, if there is a shorter one (noteLoop), F019.
	 */
	private static final boolean LEG_LOOP = !"0".equals(System.getenv("PATHWALKER_LEG_LOOP"));
	/** Across, how near a leg's node has to come to a node of the route ahead to count as back beside it. */
	private static final double LOOP_REACH_BLOCKS = 3.0;
	/** How much longer the way round has to be than the gap it closes. */
	private static final double LOOP_MIN_DETOUR_BLOCKS = 12.0;
	/** How much shorter the way across a loop's gap has to be to take the place of the way round. */
	private static final double LOOP_MIN_SAVING_BLOCKS = 2.0;
	private static final int MAX_LOOP_SEARCHES = 3;
	/** The most work a search across a loop's gap may take: it is a few blocks, and one that can't be made would search the island. */
	private static final int LOOP_SEARCH_EXPANSIONS = 4000;
	private static final int FAILED_MOVE_NODES = 2;
	/** A jump or fall starting within this far (squared, across) of a player held at an edge is the one they were refused. */
	private static final double REFUSED_TAKEOFF_REACH_SQUARED = 1.5 * 1.5;
	/** Within this height of the route counts as on it, for where the player last had footing (footingSegment). */
	private static final double FOOTING_HEIGHT_BLOCKS = 1.5;

	private final Minecraft minecraft;
	private final PathWalkerConfig config;
	private final MovementController movement;
	private final RecoveryController recovery = new RecoveryController();
	private final double[] speedWindow = new double[SPEED_WINDOW_TICKS];
	/** Blocks moved onto when the route failed this trip, with how many times (rememberFailedMoves). */
	private final Long2IntOpenHashMap failedMoves = new Long2IntOpenHashMap();
	/** Around each jump, drop, swim or climb that failed this trip: blocks no such move should land on again (rememberFailedMoves). */
	private final Long2IntOpenHashMap failedJumpAreas = new Long2IntOpenHashMap();
	/** Take-offs where the movement planner found nothing safe, with how many times (rememberRefusedTakeoff). */
	private final Long2IntOpenHashMap failedTakeoffs = new Long2IntOpenHashMap();
	/** Where the gap that last got a run-up (nothing safe in front of it) is jumped from, so each gap only gets one. */
	private BlockPos runUpTriedAt;

	private State state = State.IDLE;
	private BlockPos destination;
	private WorldScanner scanner;
	private AStarPathfinder search;
	/** The search above while it runs on the route-search thread, and whether this search runs there (beginPlanning). */
	private SearchRun searchRun;
	private boolean searchOnThread;
	/** Set if a search on the thread ever failed: from then on searches run on the game thread, as they did before. */
	private static volatile boolean searchThreadBroken;
	/** The longest tick in the first START_WATCH_TICKS of the trip, the route work in it, and this tick's route work so far. */
	private long startLongestTickNanos;
	private long startLongestRouteNanos;
	private long routeWorkNanos;
	private boolean startLogged;
	private AStarPathfinder legSearch;
	/**
	 * F2, PATHWALKER_ROLLING_ROUTE (on; 0 off): while the destination is beyond the loaded world the way on is searched again
	 * each time the player enters another chunk (new world has loaded), from a place on the route a little ahead of them
	 * (ROLLING_JOIN_BLOCKS, or ROLLING_JOIN_TICKS of travel), and not only from the route's end once they are near it. Up to
	 * the join the route stays as it is; beyond it the route is replaced when the search reaches the destination, or goes
	 * another way and the route's own end is no longer on a fresh frontier (what loaded since shows it leads nowhere new).
	 * A way on that only extends the route (the same but for its last ROLLING_TAIL_BLOCKS) is taken when the player nears
	 * the end, as before. The user, 2026-12-10: "it goes the route then it changes and does like a 180 or completely other
	 * direction"; "make it update it in real time like 20 blocks away".
	 */
	private static final boolean ROLLING = !"0".equals(System.getenv("PATHWALKER_ROLLING_ROUTE"));
	private static final double ROLLING_JOIN_BLOCKS = 20.0;
	private static final double ROLLING_JOIN_TICKS = 30.0;
	private static final double ROLLING_TAIL_BLOCKS = 16.0;
	/**
	 * F5: every chunk that has been loaded at some time this trip. Another way replaces the route in use only where it leads
	 * to world that has never been loaded (or reaches the destination, or the route in use is running out): a way that leads
	 * only to world seen before was passed over when that world was known, and is the cheapest now only because it has
	 * unloaded. f4-far6-long-rt (0cc5837), Dwarven long 02: the player went to and fro across a chunk border, each crossing
	 * unloading the row that showed the near way to be no way on: another way at ticks 208, 224 and 234, then a route that
	 * began a ledge away and a stop to plan again, every 124 ticks, 1000 blocks walked for 695.
	 */
	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet loadedChunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	private static final int LOADED_CHUNKS = 20;
	private long legSearchChunk = Long.MIN_VALUE;
	private AStarPathfinder.Node legJoin;
	private boolean legEndFresh;
	private int rollingScale = 1;
	/** Chunks the player has been within SEEN_CHUNKS of this trip, by AStarPathfinder.chunkKey, with the trip tick each last was (see AStarPathfinder, F2). */
	private final Long2IntOpenHashMap seenChunks = new Long2IntOpenHashMap();
	private int seenNotedAt = -1000;
	private static final int SEEN_EVERY_TICKS = 10;
	private static final int SEEN_CHUNKS = 3;
	private WorldScanner legScanner;
	private int legRetryAt;
	/**
	 * Where the route ahead comes back to beside itself (noteLoop): the node it leaves from and the one it comes back to, while
	 * a search for a way straight across from the one to the other is waiting or running; else null.
	 */
	private AStarPathfinder.Node loopStart;
	private AStarPathfinder.Node loopEnd;
	private int loopSearches;
	/**
	 * The way across a loop's gap (noteLoop), waiting for the player to be standing before it is joined. In the air, the route's
	 * node nearest the player can be the one above them: on Mushroom Desert a join made in a jump up from 76 began the route at
	 * the loop's start at 81, with nothing between, and the player stood against the step below it.
	 */
	private List<AStarPathfinder.Node> loopLeg;
	private AStarPathfinder.Node loopLegFrom;
	private AStarPathfinder.Node loopLegTo;
	private int loopLegAt;
	private boolean returnedToEnd;
	private boolean discardRouteOnReplan;
	private int escapeRoutes;
	private FollowPath path;
	private FollowPath.Projection projection;
	/**
	 * The section of path the player last stood, climbed or swam on at the route's own height (footingPath, the route it is
	 * a section of). A fall goes on being projected onto the route ahead, so it is this, not the projection, that says which
	 * move failed (rememberFailedMoves).
	 */
	private int footingSegment = -1;
	private FollowPath footingPath;
	private String statusMessage = "Idle";
	/**
	 * A status that only says what is happening for a moment (going round, a run-up, an overshoot), and the trip tick it went
	 * up: PASSING_STATUS_TICKS later, if nothing has replaced it, the status goes back to "Following". Nothing cleared these:
	 * on Galatea the HUD read "Going round, missed a jump, finding a way back" for the last 12 s of a trip that had been back
	 * on its way since a moment after the miss.
	 */
	private String passingStatus;
	private int passingStatusAt;
	private static final int PASSING_STATUS_TICKS = 40;
	private boolean announce = true;
	private boolean replanWhenLanded;
	private MovementProfile plannedProfile;

	private int tripTicks;
	private int arrivalTicks = -1;
	private int peakSearchNodes;
	private int localRepairs;
	private int invalidTransitions;
	private BlockPos lastRepairAt;
	private int replans;
	private int partialLegs;
	private int legPlannedAt;
	private final Vec3[] progressWindow = new Vec3[STALL_WINDOW_TICKS];
	private int stalledTicks;
	private int stallEvents;
	private boolean wasStalled;
	private int waterTicks;
	private double waterDistance;
	private int collisions;
	private int stops;
	private int stoppedTicks;
	private int worldWaitTicks;
	private int totalWorldWaitTicks;
	private int profileChanges;
	private int correctionsInWindow;
	private int correctionWindowStart;
	private double travelled;
	private double lastTickDistance;
	private double maxSpeed;
	private double recentSpeed;
	private double planMillis;
	private static final int LOOP_SAMPLE_TICKS = 20;
	private static final int LOOP_MIN_AGE_TICKS = 200;
	private static final double LOOP_RADIUS = 1.5;
	private static final double LOOP_AWAY_BLOCKS = 4.0;
	private final List<Vec3> breadcrumbs = new java.util.ArrayList<>();
	private int loops;
	private int lastLoopAt;
	private ProgressiveRoute progressive;
	private int progressiveInvalidCounted;
	private int startupTicks = -1;
	/** Ticks this trip the player didn't move, the wait for the first route included. */
	private int stillTicks;
	private int optimiseAccepted;
	private int optimiseRejected;
	private long optimiseNanos;
	private long optimiseSlowestNanos;
	private double endError = Double.NaN;
	private double legStartGoalDistance = Double.POSITIVE_INFINITY;
	private Vec3 lastPosition;
	private boolean wasColliding;
	private boolean movedThisTrip;

	public NavigationController(Minecraft minecraft, PathWalkerConfig config) {
		this.minecraft = minecraft;
		this.config = config;
		this.movement = new MovementController(config);
	}

	public void start(BlockPos goal) {
		start(goal, true);
	}

	public void start(BlockPos goal, boolean announce) {
		LocalPlayer player = minecraft.player;
		if (player == null) {
			return;
		}
		if (!com.pathwalker.PathWalkerClient.pathfindingOn()) {
			this.announce = announce;
			message(com.pathwalker.PathWalkerClient.PATHFINDING_OFF, true);
			return;
		}
		this.announce = announce;
		destination = goal;
		tripTicks = 0;
		clearGuidance();
		TripLog.newTrip("from", player.position(), "to", goal, "expertMovement", config.expertMovement, "legacy", config.legacyController,
			"horizonTicks", config.horizonTicks);
		loggedState = null;
		loggedPath = null;
		loggedStatus = "";
		lastRouteLogTick = Integer.MIN_VALUE / 2;
		returnedToEnd = false;
		flights = 0;
		flightTries = 0;
		flightAgainIn = 0;
		flightTeleports = 0;
		flying = false;
		flightInControl = false;
		holding = false;
		walkingOn = false;
		walkedTicks = 0;
		walkingBecause = "the trip has only just begun";
		if (flight != null) {
			flight.beginTrip();
			if (config.useAotv && !config.legacyController && com.pathwalker.aotv.AotvTravel.hasItem(player)) {
				// A trip the pilot will make: watched against its route from the first tick to the last.
				flight.audit().begin(player, goal, "trip");
			}
		}
		arrivalTicks = -1;
		replans = 0;
		replansAvoided = 0;
		replansNeeded = 0;
		rebuildPending = false;
		avoidStreak = 0;
		partialLegs = 0;
		legPlannedAt = 0;
		collisions = 0;
		stops = 0;
		stoppedTicks = 0;
		worldWaitTicks = 0;
		totalWorldWaitTicks = 0;
		profileChanges = 0;
		correctionsInWindow = 0;
		correctionWindowStart = 0;
		travelled = 0.0;
		lastTickDistance = 0.0;
		maxSpeed = 0.0;
		recentSpeed = 0.0;
		planMillis = 0.0;
		progressive = null;
		startupTicks = -1;
		stillTicks = 0;
		AStarPathfinder.resetTotals();
		breadcrumbs.clear();
		loops = 0;
		lastLoopAt = -LOOP_MIN_AGE_TICKS;
		optimiseAccepted = 0;
		optimiseRejected = 0;
		optimiseNanos = 0L;
		optimiseSlowestNanos = 0L;
		peakSearchNodes = 0;
		localRepairs = 0;
		lastRepairAt = null;
		endError = Double.NaN;
		legStartGoalDistance = Double.POSITIVE_INFINITY;
		java.util.Arrays.fill(speedWindow, 0.0);
		lastPosition = player.position();
		wasColliding = false;
		movedThisTrip = false;
		path = null;
		projection = null;
		// Nothing the last trip was still working on may reach this one: a section search or a pending replan left over from it
		// would be joined onto, or replace, a route it was never planned for.
		cancelSearchRun();
		search = null;
		legSearch = null;
		legScanner = null;
		legRetryAt = 0;
		loopStart = null;
		loopSearches = 0;
		loopLeg = null;
		replanWhenLanded = false;
		startLongestTickNanos = 0L;
		startLongestRouteNanos = 0L;
		startLogged = false;
		failedMoves.clear();
		failedJumpAreas.clear();
		failedTakeoffs.clear();
		seenChunks.clear();
		seenNotedAt = -1000;
		legSearchChunk = Long.MIN_VALUE;
		legJoin = null;
		legFromEnd = false;
		PathSmoother.keepShape = false;
		rollingScale = 1;
		loadedChunks.clear();
		// A seed of its own for the whole trip: a route planned again part way keeps to the same choices.
		RouteVariety.newTrip(config);
		invalidTransitions = 0;
		runUpTriedAt = null;
		discardRouteOnReplan = false;
		escapeRoutes = 0;
		java.util.Arrays.fill(progressWindow, null);
		stalledTicks = 0;
		stallEvents = 0;
		wasStalled = false;
		waterTicks = 0;
		waterDistance = 0.0;
		recovery.resetForNewTrip();
		movement.resetStats();
		movement.engage(player, minecraft);
		beginPlanning(player);
		message("Heading to " + goal.toShortString(), false);
	}

	/**
	 * A trip along a route given whole, with no search: for replaying a moment of a test run (testing/Replay) on the route the
	 * walker was following then. The route's own A* nodes aren't kept in the trip log, so each corner stands in for one; that
	 * is enough for the repairs and later legs that read them. Everything else is as start() leaves it.
	 */
	public void startOnRoute(BlockPos goal, List<Vec3> points, List<MoveType> types, boolean complete) {
		start(goal, false);
		LocalPlayer player = minecraft.player;
		if (player == null || state != State.PLANNING) {
			return;
		}
		cancelSearchRun();
		search = null;
		List<AStarPathfinder.Node> nodes = new java.util.ArrayList<>(points.size());
		for (int i = 0; i < points.size(); i++) {
			Vec3 p = points.get(i);
			AStarPathfinder.Node node = new AStarPathfinder.Node(Mth.floor(p.x), replayNodeY(p.y), Mth.floor(p.z), p.y);
			// How each node is reached: the section into it. A leg joined on is typed from the nodes it keeps, and these were all
			// walks, so in a replay of Mushroom Desert the jumps up the stair before the join became walks after it, the route's
			// ledge rules never held, and the player stood at the stair's foot until a replan sent them round.
			if (i > 0 && i - 1 < types.size()) {
				node.via = types.get(i - 1);
			}
			nodes.add(node);
		}
		path = adopt(new Prepared(new FollowPath(points, types, nodes, complete), null));
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, 8.0);
		recovery.resetForNewPath();
		startupTicks = 0;
		legPlannedAt = tripTicks;
		state = State.FOLLOWING;
		statusMessage = "Following (a replay)";
		TripLog.event("replay", "sections", points.size() - 1, "complete", complete);
	}

	/**
	 * The block a route point stands in, as the route search numbers it (WorldScanner.standHeight): a floor up to 0.6 high
	 * (a slab, a carpet) is in the block itself, and a higher one (mud, a dirt path, farmland) is the top of the block below.
	 * The replay rebuilt every point into the block its height falls in, so a point on Galatea's mud at 93.875 became the mud
	 * block, where nothing can stand; the recovery's look down the route called that blocked every 10 ticks, and the replay
	 * threw the route away and searched again as the player landed in the water.
	 */
	private static int replayNodeY(double standY) {
		int below = Mth.floor(standY + 1.0E-3);
		return standY - below > REPLAY_FLOOR_IN_BLOCK + 1.0E-3 ? below + 1 : below;
	}

	/** WorldScanner.standHeight's limit for a floor counted in its own block (a slab, at most 0.6 high). */
	private static final double REPLAY_FLOOR_IN_BLOCK = 0.6;

	/** Changes where the bot is going while keeping any trip in progress running. */
	public void setDestination(BlockPos goal) {
		if (isActive()) {
			destination = goal;
			path = null;
			projection = null;
			if (minecraft.player != null) {
				beginPlanning(minecraft.player);
			}
		} else {
			start(goal);
		}
	}

	/**
	 * Goes on to another destination without stopping at this one: the route in hand becomes a part of the way, and the way
	 * on from it is searched in the background and joined ahead of the player, as the legs of a far route are. For a caller
	 * that walks a tour (the Sand Miner): it gives the next point while the player is still running to this one. False when
	 * there is no route being followed to go on from.
	 */
	/** Set by continueTo for the rest of the trip: ways on are searched from the route's end, not from a join ahead of the player. */
	private boolean legFromEnd;

	public boolean continueTo(BlockPos goal) {
		if (state != State.FOLLOWING || path == null || !usesBackgroundLegs() || loopLeg != null || loopStart != null) {
			return false;
		}
		destination = goal;
		path.reopen();
		legSearch = null;
		legRetryAt = 0;
		// The way on is added at the route's end, however far ahead that is: the caller laid the route out, and it is kept.
		legFromEnd = true;
		PathSmoother.keepShape = true;
		TripLog.event("continue", "to", goal.toShortString());
		return true;
	}

	/** How far there is still to go along the route in hand, in blocks (a great many when there is none). */
	public double routeLeft() {
		return path == null || projection == null ? 1.0E9 : path.length() - projection.distance();
	}

	public boolean routeComplete() {
		return path != null && path.isComplete();
	}

	public void stop() {
		previewOnly = false;
		finish(State.IDLE, "Stopped", false);
	}

	/**
	 * Finds the walking route to a place from where the player stands and leaves it drawn, without walking it: the whole
	 * route is smoothed at once, as it would be walked, and the walker then sits paused on it. resume walks it.
	 */
	public void preview(BlockPos goal) {
		start(goal, false);
		previewOnly = state == State.PLANNING;
		if (flight != null) {
			flight.audit().discard();
		}
	}

	private boolean previewOnly;
	/** Paused only because a route was being shown (preview), not a trip paused part way. */
	private boolean routeShownOnly;

	/**
	 * Teleporting. With an Aspect of the Void in the hotbar the trip is the pilot's (aotv/AotvTravel): it teleports from
	 * the first tick to the last, through the air where the air is open and from block to block along the ground where it
	 * isn't. The walker is what is left over. It walks the last step onto the destination's own block when the last click
	 * set the player down beside it, and it walks on from a place the pilot has just said no click can be made from, for
	 * as long as that stays true: the pilot looks again every few ticks and takes the trip back the moment it can.
	 *
	 * The walker never sets off while the pilot is still making up its mind. Its route on foot is found meanwhile, for the
	 * pilot to hop along where the air is closed, but the player stands still until the pilot has said how the trip goes:
	 * walking in the meantime sent the player off along the route on foot, which need not be the way the teleports go.
	 * The two never act in the same tick.
	 */
	private com.pathwalker.aotv.AotvTravel flight;
	private boolean flying;
	private int flights;
	private int flightAgainIn;
	private int flightTeleports;
	private static final int FAR_GUIDE_EXPANSIONS = 15_000;
	/**
	 * While the pilot stands waiting for that guide, having found nothing of its own to fly, the look is shorter still. What
	 * it wants is the way out of where it is (a cave, a room); the rest of the trip it finds from the air once it is out.
	 */
	private static final int WAITED_FOR_GUIDE_EXPANSIONS = 8_000;
	/** Whether the search under way is such a guide: one that can't end at the destination, wanted only for the pilot. */
	private boolean guideOnly;
	/** Closer than this there is nothing left to teleport: the last step is walked. */
	private static final double MIN_FLIGHT_BLOCKS = 4.0;
	/** How many times one trip may hand itself to the pilot, and how long the walker walks before the pilot looks again. */
	private static final int MAX_FLIGHTS = 400;
	private static final int FLIGHT_AGAIN_TICKS = 12;
	/** After a flight that got somewhere and then handed back, the next look comes sooner: the awkward bit is usually short. */
	private static final int FLIGHT_SOON_TICKS = 6;
	/** The pilot is looking for its way and hasn't yet said whether it can teleport from here: the walker may plan but not move. */
	private boolean holding;
	/** The pilot has said no click can be made from where the player was, so the walker walks until one can. */
	private boolean walkingOn;
	/** Ticks the walker has moved the player on this trip while they carried the item, for the result line and the log. */
	private int walkedTicks;
	private String walkingBecause = "the trip has only just begun";
	/** Whether the flight has been given the walking route, and whether it has taken the trip over yet. */
	private boolean flightHasRoute;
	private boolean flightInControl;
	private int flightTries;

	public void useFlight(com.pathwalker.aotv.AotvTravel travel) {
		flight = travel;
	}

	/** Teleports made on this trip, for result lines. */
	public String flightSummary() {
		return String.format("%d teleports in %d flights, %.1f s walked", flightTeleports, flights, walkedTicks / 20.0);
	}

	/** Whether the route on foot is the one being used just now: not while the pilot is still deciding how the trip goes. */
	public boolean showsWalk() {
		return !holding;
	}

	private boolean shouldFly(LocalPlayer player) {
		if (flight == null || !config.useAotv || config.legacyController || previewOnly || destination == null || flightTries >= MAX_FLIGHTS || flightAgainIn > 0
			|| flight.isActive() || !player.onGround() || player.isInWater() || player.onClimbable() || !com.pathwalker.aotv.AotvTravel.hasItem(player)) {
			return false;
		}
		double dx = destination.getX() + 0.5 - player.getX();
		double dy = destination.getY() - player.getY();
		double dz = destination.getZ() + 0.5 - player.getZ();
		return dx * dx + dy * dy + dz * dz >= MIN_FLIGHT_BLOCKS * MIN_FLIGHT_BLOCKS;
	}

	/** One tick of the flight's part. Returns true when the flight has the trip this tick and the walker should do nothing. */
	private boolean tickFlight(LocalPlayer player) {
		holding = false;
		if (flightAgainIn > 0) {
			flightAgainIn--;
		}
		if (flying) {
			if (flight.isFinding() && flightInControl) {
				// Looking again in the middle of its trip, between two clicks: the trip is still the flight's.
				tripTicks++;
				return true;
			}
			if (flight.isFinding()) {
				// It is still looking for its way, and the walker carries on meanwhile: planning, or walking. The walker's route
				// is passed on as soon as there is one, for the flight to use where the air doesn't lead all the way.
				if (!flightHasRoute && state == State.FOLLOWING && path != null) {
					flight.walkingRoute(walkingRoute());
					flightHasRoute = true;
				} else if (!flightHasRoute && state != State.PLANNING && state != State.FOLLOWING) {
					flight.walkingRoute(null);
					flightHasRoute = true;
				}
				if (guideOnly && search != null && flight.isWaitingForRoute()) {
					search.limitWork(WAITED_FOR_GUIDE_EXPANSIONS);
				}
				// Until the pilot has said how the trip goes from here, the player stands where they are.
				holding = !walkingOn;
				return false;
			}
			if (flight.isTravelling()) {
				if (!flightInControl) {
					flightInControl = true;
					walkingOn = false;
					flights++;
					PathWalkerClient.LOGGER.info("[flight] {} takes over at {} (try {}, trip tick {}, walker was {})", flights, player.blockPosition().toShortString(), flightTries, tripTicks, state);
					if (!flightHasRoute) {
						// The walker plans nothing while the pilot has the trip, so no route on foot is coming: a later search
						// of the pilot's mustn't stand waiting for one (it waited three seconds).
						flight.walkingRoute(null);
						flightHasRoute = true;
					}
					movement.release(player, minecraft);
				}
				tripTicks++;
				statusMessage = "Teleporting: " + flight.status();
				return true;
			}
			if (flightInControl && !player.onGround() && !player.isInWater() && !player.onClimbable() && ++flightLandingTicks <= 60) {
				// Handed back in the air: the walk is planned from where the player comes down, not from the middle of a fall.
				tripTicks++;
				return true;
			}
			flightLandingTicks = 0;
			flying = false;
			int made = flight.teleports();
			flightTeleports += made;
			flightAgainIn = flight.succeeded() ? 0 : made > 0 ? FLIGHT_SOON_TICKS : FLIGHT_AGAIN_TICKS;
			if (!flightInControl) {
				// It found no click to make from here and never took the trip: the walker walks on, and the pilot looks again shortly.
				walkingOn = true;
				walkingBecause = flight.result();
				return false;
			}
			flightInControl = false;
			// Arrived, the last step is the walker's. Handed back, the walker walks on until the pilot can click again.
			walkingOn = true;
			walkingBecause = flight.result();
			if (!flight.succeeded()) {
				flight.audit().handedBack(flight.result() + ", after " + made + " teleports");
			}
			PathWalkerClient.LOGGER.info("[flight] {}: {} ({} teleports) at {}, {}, next try in {} ticks", flight.succeeded() ? "arrived" : "handed back", flight.result(), made,
				player.blockPosition().toShortString(), path != null && flight.endedOnWalkingRoute() ? "on the walking route: walking on along it" : "off the walking route: planning afresh", flightAgainIn);
			movement.engage(player, minecraft);
			if (made > 0) {
				if (path != null && flight.endedOnWalkingRoute()) {
					// Set down on the route the walker already has: it walks on along it from here while the route is planned
					// afresh, instead of standing still for the plan.
					projection = path.project(player.getX(), player.getY(), player.getZ(), nearestSegment(player), 4.0);
					recovery.resetForNewPath();
				} else {
					// The player is somewhere else now: whatever was planned on foot was planned from where they were.
					path = null;
					projection = null;
				}
				beginPlanning(player);
				if (path == null) {
					movement.idle(player, "Planning");
					return true;
				}
			}
			return false;
		}
		if (state != State.PLANNING && state != State.FOLLOWING || !shouldFly(player)) {
			return false;
		}
		boolean known = state == State.FOLLOWING && path != null;
		if (flight.startQuietly(destination, known ? walkingRoute() : null, !known) != null) {
			flightAgainIn = FLIGHT_AGAIN_TICKS;
			return false;
		}
		flightTries++;
		flying = true;
		flightHasRoute = known;
		flightInControl = false;
		holding = !walkingOn;
		return false;
	}

	private int flightLandingTicks;

	/** The blocks stood in along the route on foot, for the flight to hop along where it can't fly. */
	private List<BlockPos> walkingRoute() {
		List<BlockPos> blocks = new java.util.ArrayList<>();
		for (AStarPathfinder.Node node : path.rawNodes()) {
			blocks.add(new BlockPos(node.x, node.y, node.z));
		}
		return blocks;
	}

	/** The section of the route nearest the player, wherever along it that is. */
	private int nearestSegment(LocalPlayer player) {
		Vec3 at = player.position();
		int best = 0;
		double bestSquared = Double.POSITIVE_INFINITY;
		for (int i = 0; i + 1 < path.size(); i++) {
			Vec3 a = path.point(i);
			Vec3 along = path.point(i + 1).subtract(a);
			double lengthSquared = along.lengthSqr();
			double t = lengthSquared < 1.0E-9 ? 0.0 : Mth.clamp(at.subtract(a).dot(along) / lengthSquared, 0.0, 1.0);
			double squared = a.add(along.scale(t)).distanceToSqr(at);
			if (squared < bestSquared) {
				bestSquared = squared;
				best = i;
			}
		}
		return best;
	}

	public void pause() {
		if (isActive()) {
			if (flying && flight != null) {
				flying = false;
				flightInControl = false;
				flightTeleports += flight.teleports();
				flight.stop("Paused");
			}
			routeShownOnly = false;
			cancelSearchRun();
			state = State.PAUSED;
			movement.release(minecraft.player, minecraft);
			statusMessage = "Paused";
			message("Paused - use resume to continue", false);
		}
	}

	public void resume() {
		if (state == State.PAUSED && destination != null && minecraft.player != null) {
			movement.engage(minecraft.player, minecraft);
			lastPosition = minecraft.player.position();
			beginPlanning(minecraft.player);
			message("Resumed", false);
		}
	}

	public boolean isActive() {
		return state == State.PLANNING || state == State.FOLLOWING || state == State.WAITING_FOR_WORLD || state == State.SETTLING;
	}

	private boolean searchWhileStanding;

	private void beginPlanning(LocalPlayer player) {
		searchWhileStanding = false;
		MovementProfile live = movement.updateProfile(player);
		plannedProfile = config.legacyController ? MovementProfile.vanilla() : live;
		// H7: what a place beside a wall costs a route: a share of the time a block takes to walk, so the charge weighs the
		// same at any speed (WorldScanner.WALL_SHARE).
		WorldScanner.WALL_TICKS = WorldScanner.WALL_TICKS_SET >= 0.0 ? WorldScanner.WALL_TICKS_SET
			: config.humanWalking ? WorldScanner.WALL_SHARE * Mth.clamp(config.wallDistance, 0.0, 1.5) / Math.max(0.05, plannedProfile.steadyMovePerTick()) : 0.0;
		cancelSearchRun();
		scanner = new WorldScanner(player.level(), plannedProfile.height, !config.legacyController);
		// With no route to keep running on, the search goes on a thread of its own (SearchRun). It gets copies of the failed
		// moves: the game thread may note another while it runs.
		searchOnThread = path == null && !config.legacyController && !AStarPathfinder.isDeterministic() && !searchThreadBroken;
		noteSeenChunks(player);
		search = new AStarPathfinder(scanner, config, plannedProfile, resolveStart(scanner, player), resolveGoal(scanner, destination),
			searchOnThread ? new Long2IntOpenHashMap(failedMoves) : failedMoves, searchOnThread ? new Long2IntOpenHashMap(failedJumpAreas) : failedJumpAreas)
			.avoidingTakeoffs(searchOnThread ? new Long2IntOpenHashMap(failedTakeoffs) : failedTakeoffs)
			.rememberingSeen(searchOnThread ? new Long2IntOpenHashMap(seenChunks) : seenChunks)
			.arrivingWith(player.getDeltaMovement().x, player.getDeltaMovement().z, player.onGround());
		guideOnly = false;
		if (flight != null && config.useAotv && !config.legacyController && !previewOnly && com.pathwalker.aotv.AotvTravel.hasItem(player)
			&& !player.level().getChunkSource().hasChunk(destination.getX() >> 4, destination.getZ() >> 4)) {
			// The pilot makes this trip and stands waiting for this route, to know which way the ground goes where the air is
			// closed. The destination's part of the world isn't loaded, so the search can only ever end part of the way
			// there: a shorter look gives the pilot its guide in a third of the time (it stood two and a half seconds).
			search.limitWork(FAR_GUIDE_EXPANSIONS);
			guideOnly = true;
		}
		legSearch = null;
		legRetryAt = 0;
		loopStart = null;
		loopLeg = null;
		replanWhenLanded = false;
		state = State.PLANNING;
		statusMessage = "Planning";
		TripLog.event("search", "from", player.position(), "to", destination, "ownThread", searchOnThread, "guideOnly", guideOnly,
			"failedMoves", failedMoves.size(), "failedJumpAreas", failedJumpAreas.size(), "failedTakeoffs", failedTakeoffs.size());
		startExploringFirst(player);
	}

	/** NG2: the trip's explorer set going toward the player for this plan (EXPLORE_FIRST), where it can be. */
	private void startExploringFirst(LocalPlayer player) {
		firstField = null;
		if (!EXPLORE_FIRST || previewOnly || guideOnly || minecraft.level == null || destination == null
			|| !ADAPT && (!failedMoves.isEmpty() || !failedJumpAreas.isEmpty() || !failedTakeoffs.isEmpty())) {
			return;
		}
		BlockPos goalBlock = resolveGoal(scanner, destination);
		double stand = scanner.standHeight(goalBlock.getX(), goalBlock.getY(), goalBlock.getZ());
		if (Double.isNaN(stand)) {
			TripLog.event("field-first-skipped", "why", "no floor at the destination");
			return;
		}
		Vec3 goal = new Vec3(goalBlock.getX() + 0.5, stand, goalBlock.getZ() + 0.5);
		MovementProfile profile = plannedProfile;
		double fall = safeFall();
		double maxFall = fall >= 5.0 ? fall - 1.0 : fall;
		WorldScanner fieldScanner = new WorldScanner(minecraft.level, profile.height, true);
		FieldExplorer ex = explorerFor(goal, fieldScanner, profile, maxFall, minecraft.level.getMinY(), minecraft.level.getMaxY());
		Vec3 at = player.position();
		Adapt a = adapt;
		firstFieldAsked = tripTicks;
		firstField = GUIDANCE_THREAD.submit(() -> explored(ex, a, at, null, ADAPT_FIRST));
	}

	/**
	 * NG2: the explored field's way from the player becomes the trip's route, as a route the block search found would
	 * (prepared, adopted), and the field is the one guiding it. False where the field has no way from here.
	 */
	private boolean takeFieldRoute(LocalPlayer player, GuidanceField field) {
		GuidanceField.Way way = field.way(player.getX(), player.getY(), player.getZ(), 4000);
		if (way.isEmpty() || minecraft.level == null || plannedProfile == null) {
			return false;
		}
		List<AStarPathfinder.Node> nodes = wayNodes(way);
		Prepared found = prepare(nodes, true, new WorldScanner(minecraft.level, plannedProfile.height, true));
		cancelSearchRun();
		search = null;
		legPlannedAt = tripTicks;
		path = adopt(found);
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, 8.0);
		recovery.resetForNewPath();
		if (startupTicks < 0) {
			startupTicks = tripTicks;
		}
		worldWaitTicks = 0;
		guidance = field;
		guidanceRoute = path;
		fieldOwner = ownerOf(path);
		derivedPath = path;
		derivedProgressive = progressive;
		lastDerivedTick = tripTicks;
		derivations++;
		logGuidance(field, path);
		TripLog.event("field-route", "why", "explored first", "places", nodes.size(), "length", path.length(), "jumps", way.jumps(),
			"ticks", way.ticks(), "complete", true);
		state = State.FOLLOWING;
		statusMessage = "Following";
		return true;
	}

	/** A player's centre can overhang a drop while their feet are still on a ledge, so check every column they touch. */
	private static BlockPos resolveStart(WorldScanner scanner, LocalPlayer player) {
		BlockPos center = player.blockPosition();
		double half = player.getBbWidth() / 2.0;
		BlockPos best = center;
		double bestScore = Double.POSITIVE_INFINITY;
		for (double offsetX : new double[] {0.0, -half, half}) {
			for (double offsetZ : new double[] {0.0, -half, half}) {
				int x = Mth.floor(player.getX() + offsetX);
				int z = Mth.floor(player.getZ() + offsetZ);
				for (int y = center.getY() - 1; y <= center.getY() + 1; y++) {
					double stand = scanner.standHeight(x, y, z);
					if (Double.isNaN(stand) || !scanner.fits(x, z, stand)) {
						continue;
					}
					double dx = x + 0.5 - player.getX();
					double dz = z + 0.5 - player.getZ();
					double score = Math.abs(stand - player.getY()) * 4.0 + Math.sqrt(dx * dx + dz * dz);
					if (score < bestScore) {
						bestScore = score;
						best = new BlockPos(x, y, z);
					}
				}
			}
		}
		// On the bottom of a pool nothing under the body is a place to stand, since the search only swims at the surface: start
		// from the surface over the player, where holding jump takes them. On Galatea a drop into a pool three blocks deep left
		// the player on the mud at the bottom, and the plan from there found "nothing reachable" and ended the trip.
		if (bestScore == Double.POSITIVE_INFINITY && player.isInWater()) {
			for (int y = Mth.floor(player.getY() + 0.5); y <= center.getY() + START_SURFACE_BLOCKS; y++) {
				if (!scanner.cell(center.getX(), y, center.getZ()).water()) {
					break;
				}
				double stand = scanner.standHeight(center.getX(), y, center.getZ());
				if (!Double.isNaN(stand) && scanner.fits(center.getX(), center.getZ(), stand)) {
					return new BlockPos(center.getX(), y, center.getZ());
				}
			}
		}
		// Nothing under the body counts as room to stand (the player on a block the planner reads differently, a ledge it
		// thinks too narrow): start from the nearest place round them that does, a step away, rather than end the trip. In the
		// Dwarven Mines a player stopped on a drop's landing ledge got "No route": the search had no node to start from.
		for (int r = 1; r <= START_SEARCH_RADIUS && bestScore == Double.POSITIVE_INFINITY; r++) {
			for (int x = center.getX() - r; x <= center.getX() + r; x++) {
				for (int z = center.getZ() - r; z <= center.getZ() + r; z++) {
					if (Math.max(Math.abs(x - center.getX()), Math.abs(z - center.getZ())) != r) {
						continue;
					}
					for (int y = center.getY() - 2; y <= center.getY() + 1; y++) {
						double stand = scanner.standHeight(x, y, z);
						if (Double.isNaN(stand) || !scanner.fits(x, z, stand)) {
							continue;
						}
						double dx = x + 0.5 - player.getX();
						double dz = z + 0.5 - player.getZ();
						double score = Math.abs(stand - player.getY()) * 4.0 + Math.sqrt(dx * dx + dz * dz);
						if (score < bestScore) {
							bestScore = score;
							best = new BlockPos(x, y, z);
						}
					}
				}
			}
		}
		return best;
	}

	/** How far round the player a start is looked for when nothing under them will do (resolveStart). */
	private static final int START_SEARCH_RADIUS = 2;

	/** How far up through water a start at the surface is looked for, from a player under it (resolveStart). */
	private static final int START_SURFACE_BLOCKS = 12;

	/** A destination in mid-air or inside a block snaps to the nearest place in that column someone can stand. */
	private static BlockPos resolveGoal(WorldScanner scanner, BlockPos goal) {
		for (int offset = 0; offset <= 16; offset++) {
			for (int sign : new int[] {-1, 1}) {
				int y = goal.getY() + sign * offset;
				double stand = scanner.standHeight(goal.getX(), y, goal.getZ());
				if (!Double.isNaN(stand) && scanner.fits(goal.getX(), goal.getZ(), stand)) {
					return new BlockPos(goal.getX(), y, goal.getZ());
				}
			}
		}
		return goal;
	}

	/** Called at the start of each client tick, before the player moves. */
	public void tick() {
		long before = System.nanoTime();
		routeWorkNanos = 0L;
		tickTrip();
		updateGuidance();
		drainAdaptLog();
		noteStartTick(System.nanoTime() - before);
		if (TripLog.ENABLED) {
			logChanges();
		}
	}

	/**
	 * exp/guidance: the guidance field (GuidanceField) is built for each route taken, off the game thread, when
	 * PATHWALKER_GUIDANCE=1 (or PATHWALKER_GUIDANCE_BUILD=1, which only builds, logs and shows it). Each build is logged in
	 * the trip log ("guidance"): the field's size and time, and the route found by the block search priced by the field's
	 * model against the field's own way from the player.
	 */
	public static final boolean GUIDANCE_BUILD = "1".equals(com.pathwalker.Switches.env("PATHWALKER_GUIDANCE")) || "1".equals(System.getenv("PATHWALKER_GUIDANCE_BUILD"));
	/**
	 * PATHWALKER_GUIDANCE=1 (G2): the field guides. The trajectory search is charged by it (TrajectoryPlanner.useGuide),
	 * recovery doesn't replan a player standing where it has a way on (RecoveryController.useGuide), and the route's
	 * projection is moved on past route points the field puts behind the player (fieldPassedPoint), so a way that leaves the
	 * line and joins it further on is followed from where it joins, not pulled back to the points it skipped.
	 */
	public static final boolean GUIDE = "1".equals(com.pathwalker.Switches.env("PATHWALKER_GUIDANCE"));
	/** A route point is behind the player when the field puts it this many ticks further from the destination. */
	private static final double FIELD_PASSED_TICKS = 3.0;
	/** How far along the route past the projection points are looked at for that, in blocks. */
	private static final double FIELD_PASSED_AHEAD = 32.0;
	private int fieldSkips;
	private static final java.util.concurrent.ExecutorService GUIDANCE_THREAD = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "PathWalker guidance field");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});
	private volatile GuidanceField guidance;
	private FollowPath guidanceRoute;
	private FollowPath guidanceBuilding;
	private java.util.concurrent.Future<GuidanceField> guidanceBuild;

	/** The guidance field for the route being followed, or null (none built, or not yet). */
	public GuidanceField guidance() {
		return legFromEnd ? null : guidance;
	}

	/** The route the guidance field was built round, or null. */
	public FollowPath guidanceRoute() {
		return guidanceRoute;
	}

	/**
	 * GUIDE: the last route point, in order from the projection's segment on, that the guidance field puts behind a player
	 * standing on the ground (FIELD_PASSED_TICKS further from the destination than they are), or -1. Never the route's last
	 * point, and only within FIELD_PASSED_AHEAD blocks along.
	 */
	private int fieldPassedPoint(LocalPlayer player, int fromSegment) {
		GuidanceField field = fieldForRoute();
		if (field == null || path == null || !player.onGround()) {
			return -1;
		}
		double here = field.ticks(player.getX(), player.getY(), player.getZ());
		if (Double.isNaN(here)) {
			return -1;
		}
		int passed = -1;
		double start = path.distanceAtPoint(Math.min(fromSegment, path.size() - 1));
		for (int i = fromSegment + 1; i < path.size() - 1; i++) {
			if (path.distanceAtPoint(i) - start > FIELD_PASSED_AHEAD) {
				break;
			}
			Vec3 p = path.point(i);
			double there = field.ticks(p.x, p.y, p.z);
			if (Double.isNaN(there) || there < here + FIELD_PASSED_TICKS) {
				break;
			}
			passed = i;
		}
		return passed;
	}

	/**
	 * G1b, PATHWALKER_GUIDANCE_ROUTE (on with PATHWALKER_GUIDANCE=1; 0 turns it off): the route followed is the guidance
	 * field's way from where the player is, prepared as any route is (cleaned, then smoothed and checked window by window),
	 * once the field is built, and again whenever the player stands on the field but off the route's line
	 * (REDERIVE_LATERAL) or below its floor, instead of replanning. Everything that measures against the route (E13's
	 * window, waypoints and corridor, the movement planner's aims and its "below the route" check, recovery) then measures
	 * against the way the field goes, not the block search's line it was built round.
	 */
	public static final boolean GUIDE_ROUTE = GUIDE && !"0".equals(System.getenv("PATHWALKER_GUIDANCE_ROUTE"));
	/**
	 * NG1, PATHWALKER_FIELD=explore (with PATHWALKER_GUIDANCE=1): the guidance field is explored outward from the destination
	 * (FieldExplorer) over any ground the player can use, instead of built in a band round the block search's route. The
	 * search goes on from where it stopped each time it is asked for another place (a replan, or the player standing where it
	 * hasn't reached), so it grows where the player goes and not everywhere. For a complete route only, so far; where the
	 * explorer can't reach the player (unloaded ground, its budget, no floor at the destination) the band is built as before.
	 */
	public static final boolean EXPLORE = GUIDE && ("explore".equals(com.pathwalker.Switches.env("PATHWALKER_FIELD")) || "explore-first".equals(com.pathwalker.Switches.env("PATHWALKER_FIELD")));
	/**
	 * NG2, PATHWALKER_FIELD=explore-first (with PATHWALKER_GUIDANCE=1; includes NG1): each plan also sets the trip's explorer
	 * going toward the player, alongside the block search. The plan waits for the explorer first: when it reaches the player
	 * the trip follows its way and the block search is dropped; only when it can't (unloaded ground, its budget, no floor at
	 * the destination) is the block search's answer taken. Not while the trip remembers failed moves: the explorer doesn't
	 * know them yet, and would send the player the same way again.
	 */
	/**
	 * exp/adaptive (PATHWALKER_ADAPT=1, with explore-first): a jump that came down short is judged by the failure memory
	 * (impossible, run-up, execution, prediction), what it rules out is banned and the field repaired round it, the way's
	 * jumps are flown by the flight check before they are walked, and the trip starts on the explorer's first answer.
	 */
	public static final boolean ADAPT = "1".equals(com.pathwalker.Switches.env("PATHWALKER_ADAPT")) && "explore-first".equals(com.pathwalker.Switches.env("PATHWALKER_FIELD"))
		&& "1".equals(com.pathwalker.Switches.env("PATHWALKER_GUIDANCE"));
	static final boolean ADAPT_VERIFY = ADAPT && !"0".equals(System.getenv("PATHWALKER_ADAPT_VERIFY"));
	static final boolean ADAPT_FIRST = ADAPT && !"0".equals(System.getenv("PATHWALKER_ADAPT_FIRST"));
	static final int ADAPT_ROUNDS = 12;

	/** exp/adaptive: one destination's failure memory, its bans, the flights flown, and failures waiting for the guidance thread. */
	static final class Adapt {
		final FailureMemory memory = new FailureMemory();
		final LongOpenHashSet bans = new LongOpenHashSet();
		final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap flown = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
		final FlightCheck flight;
		/** A fresh explorer for this destination (lifting avoidances needs one: repair only handles bans added). */
		java.util.function.Supplier<FieldExplorer> make;
		/** Lifted once a trip; the explorer that lifting made, for the game thread to take with its field. */
		boolean lifted;
		volatile FieldExplorer replacement;
		final java.util.concurrent.ConcurrentLinkedQueue<FailureMemory.Attempt> pending = new java.util.concurrent.ConcurrentLinkedQueue<>();
		/** Take-offs of jumps that failed for want of a run-up, to be retried from one (RUN_UP, RETRY_CHANGED). */
		final java.util.concurrent.ConcurrentLinkedQueue<Vec3> runUps = new java.util.concurrent.ConcurrentLinkedQueue<>();
		/** Trip log lines from the guidance thread, written on the game thread. */
		final java.util.concurrent.ConcurrentLinkedQueue<Object[]> log = new java.util.concurrent.ConcurrentLinkedQueue<>();
		volatile int failures, impossible, runUp, execution, prediction, repeatsOnLink, unchanged, verifies, verifyBans;

		Adapt(FlightCheck flight) {
			this.flight = flight;
		}

		/** On GUIDANCE_THREAD: judges the failures waiting, bans what they rule out, and repairs the explorer's field round them. */
		void absorb(FieldExplorer ex) {
			FailureMemory.Attempt a;
			while ((a = pending.poll()) != null) {
				// The route's points are the field's places (or tidied a little off them): the explorer's own place under each.
				FieldExplorer.Step jump = ex.jumpNear(a.from(), a.to());
				Vec3 from = jump != null ? jump.from() : ex.placeUnder(a.from()), to = jump != null ? jump.to() : ex.placeUnder(a.to());
				if (from == null || to == null) {
					log.add(new Object[] {"jump-failure-unplaced", "from", a.from(), "to", a.to()});
					continue;
				}
				if (jump == null) {
					// A jump of a route the block search made: judged and remembered at the places under it all the same.
					log.add(new Object[] {"jump-failure-not-the-explorers", "from", from, "to", to});
				}
				FailureMemory.Attempt placed = new FailureMemory.Attempt(from, to, a.takeoff(), a.velocity(), a.predicted(), a.path(), a.hitAt(), a.landed(), a.capability(),
					a.environment(), a.tick());
				FailureMemory.Failure f = memory.failed(placed, flight);
				if (f.decision() == FailureMemory.Decision.BAN) {
					ex.suspect(to, flight, flown);
				}
				if (f.cause() == FailureMemory.Cause.RUN_UP && f.decision() == FailureMemory.Decision.RETRY_CHANGED) {
					runUps.add(a.from());
				}
				failures = memory.failures().size();
				impossible = memory.count(FailureMemory.Cause.IMPOSSIBLE);
				runUp = memory.count(FailureMemory.Cause.RUN_UP);
				execution = memory.count(FailureMemory.Cause.EXECUTION);
				prediction = memory.count(FailureMemory.Cause.PREDICTION);
				repeatsOnLink = memory.repeatsOnLink();
				unchanged = memory.unchangedRepeats();
				log.add(new Object[] {"jump-failure", "cause", f.cause(), "decision", f.decision(), "onLink", f.onLink(), "unchanged", f.unchanged(), "summary",
					f.summary()});
			}
			LongOpenHashSet added = new LongOpenHashSet();
			for (long k : memory.bans()) {
				if (bans.add(k)) {
					added.add(k);
				}
			}
			if (!added.isEmpty()) {
				ex.repair(added);
				log.add(new Object[] {"field-repaired", "bans", added.size(), "invalidated", ex.invalidated(), "reopened", ex.reopened()});
			}
		}
	}

	private Adapt adapt;

	/** exp/quality: the progress monitor and the places the ways that failed this trip went through (see avoidAhead). */
	private static final boolean QUALITY_WALK = com.pathwalker.movement.MovementController.QUALITY_WALK;
	/** Ticks a place on a way that failed costs the field for the rest of the trip, each time. */
	private static final float AVOID_TICKS = 60.0F;
	private final ProgressMonitor monitor = new ProgressMonitor();
	/**
	 * R3, PATHWALKER_MONITOR_FACE (on; 0 off): the progress monitor does not count ticks pressed to a face while rising on
	 * a jump as running into something. q19-tours-rt, Galatea southwest corner to southeast meadow, tick 72: 12 ticks up
	 * the face of a 4-block ledge (98 to 102) made "against something 15 of 30 ticks", the way was called not working
	 * just after the ledge was climbed, 32 places ahead were avoided, the field explored again (1.9 s) and the planner
	 * left with no way on: 18 ticks at under 4 b/s and a recovery.
	 */
	private static final boolean MONITOR_FACE = !"0".equals(System.getenv("PATHWALKER_MONITOR_FACE"));
	private FollowPath monitorPath;
	private final it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap avoidedPlaces = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();
	/** The explorer's field has the way that just failed: the next plan makes a new one that avoids it (memory kept). */
	private boolean explorerStale;
	/** Places whose avoidance went up since the explorer last had the map: a rebuild repairs round them (avoidMore). */
	private final LongOpenHashSet avoidAdded = new LongOpenHashSet();
	/** When the rebuild round failed places began: a failure on the unchanged way meanwhile isn't counted towards a search. */
	private int rebuildTick;
	/** How long a rebuild may keep failures from counting, in ticks. */
	private static final int REBUILD_WAIT_TICKS = 40;

	/**
	 * exp/quality: the way ahead failed (the progress monitor, or the stuck timer): the places on it, from the segment the
	 * player is on to three on and a block round each, cost the field AVOID_TICKS more for the rest of the trip, and the
	 * explorer is made again with them. Without this the field gave the same way back at once: on long-13 the route search
	 * found a way out of the vine shaft (up and round by the water) and ten ticks later the field's way down the shaft
	 * replaced it ("field ready").
	 */
	private void avoidAhead(String why) {
		if (path == null || projection == null) {
			return;
		}
		int seg = projection.segment();
		int last = Math.min(path.size() - 1, seg + 3);
		it.unimi.dsi.fastutil.longs.LongOpenHashSet keys = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		for (int i = seg; i <= last; i++) {
			Vec3 p = path.point(i);
			int x = Mth.floor(p.x), y = Mth.floor(p.y + 0.01), z = Mth.floor(p.z);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					keys.add(BlockPos.asLong(x + dx, y, z + dz));
				}
			}
		}
		keys.forEach((long k) -> avoidedPlaces.addTo(k, AVOID_TICKS));
		avoidAdded.addAll(keys);
		explorerStale = true;
		TripLog.event("avoid-ahead", "why", why, "places", keys.size(), "from", seg, "to", last, "avoided", avoidedPlaces.size());
	}

	/** exp/quality: the field and its ways dropped (not the explorer's memory), so the next plan doesn't take the failed way from it. */
	private void dropField() {
		guidance = null;
		guidanceRoute = null;
		guidanceBuilding = null;
		guidanceBuild = null;
		derivedPath = null;
		derivedProgressive = null;
		fieldOwner = null;
		buildingOwner = null;
		firstField = null;
	}
	/** Take-offs to retry from a run-up (from Adapt.runUps), on the game thread. */
	private final java.util.List<Vec3> retryRunUps = new java.util.ArrayList<>();

	/**
	 * RUN_UP, RETRY_CHANGED: standing (or near it) at the take-off of a jump that failed for want of a run-up, the walker backs
	 * off for one before the jump rather than jumping from a standstill again (the same try as the one that failed).
	 */
	private void maybeRetryRunUp(LocalPlayer player) {
		Adapt a = adapt;
		if (a == null) {
			retryRunUps.clear();
			return;
		}
		Vec3 v;
		while ((v = a.runUps.poll()) != null) {
			retryRunUps.add(v);
		}
		if (retryRunUps.isEmpty() || !player.onGround() || player.getDeltaMovement().horizontalDistance() > 0.15) {
			return;
		}
		for (java.util.Iterator<Vec3> it = retryRunUps.iterator(); it.hasNext();) {
			Vec3 t = it.next();
			if (Math.hypot(t.x - player.getX(), t.z - player.getZ()) <= 1.2 && Math.abs(t.y - player.getY()) <= 0.6) {
				it.remove();
				movement.startRunUp();
				statusMessage = "Taking a run-up (the jump failed without one)";
				markPassingStatus();
				TripLog.event("retry-run-up", "at", t);
				return;
			}
		}
	}

	/** The explorer that lifting avoidances made on the guidance thread becomes the trip's (its field is the one just built). */
	private void takeReplacementExplorer() {
		Adapt a = adapt;
		FieldExplorer fresh = a == null ? null : a.replacement;
		if (fresh != null) {
			a.replacement = null;
			explorer = fresh;
			TripLog.event("field-explorer-replaced", "why", "avoided jumps lifted");
		}
	}

	/** Writes the guidance thread's trip log lines. */
	private void drainAdaptLog() {
		Adapt a = adapt;
		if (a == null) {
			return;
		}
		Object[] e;
		while ((e = a.log.poll()) != null) {
			TripLog.event((String) e[0], java.util.Arrays.copyOfRange(e, 1, e.length));
		}
	}

	/** A jump that came down short: queued for the failure memory. False where there is no memory or no way to place it. */
	private boolean noteMissedJump(MovementController.JumpOutcome j) {
		Adapt a = adapt;
		if (a == null || j.from() == null || j.aim() == null || j.takeoff() == null) {
			return false;
		}
		a.pending.add(new FailureMemory.Attempt(j.from(), j.aim(), j.takeoff(), j.velocity(), null, j.path(), j.hitAt(), j.end(), "game", String.valueOf(j.type()),
			tripTicks));
		TripLog.event("jump-failure-noted", "from", j.from(), "aim", j.aim(), "takeoff", j.takeoff(), "end", j.end(), "hit", j.hitAt(), "belowAim", j.belowAim(),
			"offAim", j.offAim(), "airTicks", j.airTicks());
		return true;
	}

	/** exp/adaptive: once the first answer is taken, the explorer goes on to the slack's bound; its fuller field guides the same way. */
	private void completeFirstAnswer(LocalPlayer player) {
		FieldExplorer ex = explorer;
		Adapt a = adapt;
		if (!ADAPT_FIRST || ex == null || guidanceBuild != null || path == null) {
			return;
		}
		Vec3 at = player.position();
		guidanceBuilding = path;
		buildingOwner = ownerOf(path);
		guidanceBuild = GUIDANCE_THREAD.submit(() -> explored(ex, a, at, null, false));
	}

	public static final boolean EXPLORE_FIRST = GUIDE && "explore-first".equals(com.pathwalker.Switches.env("PATHWALKER_FIELD"));
	private java.util.concurrent.Future<GuidanceField> firstField;
	private int firstFieldAsked;
	/** Made on the game thread for the trip's destination; used only by builds on GUIDANCE_THREAD, one at a time. */
	private FieldExplorer explorer;
	private Vec3 explorerGoal;
	private MovementProfile explorerProfile;
	/** What the last build was, for the trip log: set by the build, read once its field is installed. */
	private volatile String buildNote = "band";
	private int lastRetargetTick = -1000;
	private static final int RETARGET_COOLDOWN_TICKS = 20;
	private static final double REDERIVE_LATERAL = 2.0;
	private static final int REDERIVE_COOLDOWN_TICKS = 10;
	/** Under the route by this much, the route is made again even while a trajectory plan plays (E13 throws out states 2.5 under). */
	private static final double REDERIVE_BELOW_ON_PLAN = 2.0;
	private FollowPath derivedPath;
	private ProgressiveRoute derivedProgressive;
	private int lastDerivedTick = -1000;
	private int derivations;

	/** A field's way as route nodes, each with the move that reaches it. */
	private List<AStarPathfinder.Node> wayNodes(GuidanceField.Way way) {
		List<AStarPathfinder.Node> nodes = new java.util.ArrayList<>(way.points().size());
		for (int i = 0; i < way.points().size(); i++) {
			Vec3 p = way.points().get(i);
			AStarPathfinder.Node node = new AStarPathfinder.Node(Mth.floor(p.x), replayNodeY(p.y), Mth.floor(p.z), p.y);
			if (i > 0) {
				node.via = way.types().get(i - 1);
			}
			nodes.add(node);
		}
		return nodes;
	}

	/** The field's way from the player as the route (G1b). False where the field has no way from here. */
	private boolean deriveFromField(LocalPlayer player, String why) {
		GuidanceField field = guidance;
		if (field == null || path == null || plannedProfile == null || minecraft.level == null) {
			return false;
		}
		int invalidBefore = GuidanceField.invalidWays.get();
		GuidanceField.Way way = field.way(player.getX(), player.getY(), player.getZ(), 4000);
		if (way.isEmpty()) {
			if (GuidanceField.invalidWays.get() != invalidBefore) {
				TripLog.event("field-way-invalid", "why", why, "detail", GuidanceField.lastInvalidWay);
			}
			return false;
		}
		List<AStarPathfinder.Node> nodes = wayNodes(way);
		boolean complete = path.isComplete();
		path = adopt(prepare(nodes, complete, new WorldScanner(minecraft.level, plannedProfile.height, true)));
		derivedPath = path;
		derivedProgressive = progressive;
		fieldOwner = ownerOf(path);
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, LEG_JOIN_SEARCH_BLOCKS);
		recovery.resetForNewPath();
		lastDerivedTick = tripTicks;
		derivations++;
		TripLog.event("field-route", "why", why, "places", nodes.size(), "length", path.length(), "jumps", way.jumps(), "ticks", way.ticks(),
			"complete", complete);
		return true;
	}

	/**
	 * G1b: on the ground, on the field, and off the route's line or below its floor: the route is made again from the field
	 * where the player is (at most once every REDERIVE_COOLDOWN_TICKS).
	 */
	private void maybeRederive(LocalPlayer player) {
		GuidanceField field = fieldForRoute();
		if (!GUIDE_ROUTE || field == null || projection == null || !player.onGround() || tripTicks - lastDerivedTick < REDERIVE_COOLDOWN_TICKS) {
			return;
		}
		if (Double.isNaN(field.ticks(player.getX(), player.getY(), player.getZ()))) {
			maybeRetarget(player);
			return;
		}
		// A new route resets the trajectory planner (its plan in play is dropped and the movement planner drives a run-in):
		// g1b-smoke jumped from 0.07 blocks a tick two ticks after one. So while a plan is being played the route is only
		// made again when the player is far enough under it that the next search would throw every state out as below it.
		double under = path.pointAtDistance(projection.distance()).y - player.getY();
		boolean onPlan = movement.trajectoryFollowed(player, path);
		boolean off = !onPlan && projection.lateral() > REDERIVE_LATERAL;
		boolean below = under > (onPlan ? REDERIVE_BELOW_ON_PLAN : 1.2);
		if (off || below) {
			deriveFromField(player, off ? String.format(java.util.Locale.ROOT, "%.1f off the line", projection.lateral()) : "below the route");
		}
	}

	/**
	 * NG1: the player stands where the explored field doesn't reach (they left the ways it covered): the explorer goes on from
	 * where it stopped until it reaches them, and the route is made from the field again once it has. Only while the route
	 * followed ends at the explorer's destination.
	 */
	private void maybeRetarget(LocalPlayer player) {
		FieldExplorer ex = explorer;
		if (!EXPLORE || ex == null || explorerGoal == null || guidanceBuild != null || path == null || !path.isComplete()
			|| path.end().distanceToSqr(explorerGoal) > 2.25 || tripTicks - lastRetargetTick < RETARGET_COOLDOWN_TICKS) {
			return;
		}
		lastRetargetTick = tripTicks;
		Vec3 at = player.position();
		guidanceBuilding = path;
		buildingOwner = ownerOf(path);
		TripLog.event("field-retarget", "at", at);
		Adapt a = adapt;
		guidanceBuild = GUIDANCE_THREAD.submit(() -> explored(ex, a, at, null, false));
	}

	/** The trip's explorer for this destination and profile, made if there is none for them yet. */
	private FieldExplorer explorerFor(Vec3 goal, WorldScanner scanner, MovementProfile profile, double maxFall, int minY, int maxY) {
		// Profiles are compared by what they can do: each plan makes a new profile object (beginPlanning), and a new explorer
		// every replan lost its field and, with it, the failure memory and the failures that replan had just queued.
		String why = explorer == null ? "first" : explorerGoal == null || explorerGoal.distanceToSqr(goal) > 2.25 ? "new destination"
			: explorerProfile == null || explorerProfile.differsSignificantly(profile) ? "movement changed"
			: explorerStale ? "avoiding where the way failed" : null;
		if (why != null) {
			if (explorer != null) {
				TripLog.event("field-explorer-new", "why", why, "avoided", avoidedPlaces.size());
			}
			// The memory of failed jumps is the trip's to this destination: kept when only the places to avoid changed.
			boolean keepMemory = explorer != null && "avoiding where the way failed".equals(why);
			explorer = new FieldExplorer(scanner, profile, goal, maxFall, minY, maxY);
			it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap avoid = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(avoidedPlaces);
			explorer.avoid(avoid);
			explorerStale = false;
			avoidAdded.clear();
			explorerGoal = goal;
			explorerProfile = profile;
			if (!keepMemory) {
				adapt = ADAPT ? new Adapt(new FlightCheck(scanner, profile)) : null;
			}
			if (adapt != null) {
				explorer.banJumps(adapt.bans);
				adapt.make = () -> {
					FieldExplorer fresh = new FieldExplorer(scanner, profile, goal, maxFall, minY, maxY);
					fresh.avoid(avoid);
					return fresh;
				};
			}
		}
		return explorer;
	}

	/** On GUIDANCE_THREAD: the explorer's field once it has reached at; otherwise the band, or null with none to build. */
	private GuidanceField explored(FieldExplorer ex, Adapt a, Vec3 at, java.util.concurrent.Callable<GuidanceField> band, boolean first) throws Exception {
		FieldExplorer.Outcome outcome;
		if (a != null) {
			a.absorb(ex);
		}
		if (a != null && ADAPT_VERIFY) {
			// Lazy validation: the jumps on the way found are flown, those no approach lands banned and the field repaired.
			FieldExplorer.Verified v = FieldExplorer.verifyRepaired(ex, at, a.flight, a.bans, a.flown, ADAPT_ROUNDS, first);
			outcome = v.outcome();
			a.verifies++;
			a.verifyBans += v.banned();
			FailureMemory.Standing standing = a.memory.standing(outcome, ex.refusedBans(), outcome == FieldExplorer.Outcome.REACHED);
			a.log.add(new Object[] {"field-verified", "outcome", outcome, "standing", standing, "rounds", v.rounds(), "banned", v.banned(), "flown", v.flown(), "ms",
				v.millis(), "first", first});
			if (standing == FailureMemory.Standing.UNAVAILABLE && !a.lifted && a.make != null) {
				// The only ways left run through jumps avoided this trip, none proved impossible: each is tried once more,
				// changed, rather than handing the trip to the block search. What physics ruled out stays banned.
				a.lifted = true;
				int lifted = a.memory.liftAvoided();
				LongOpenHashSet keep = new LongOpenHashSet(a.memory.bans());
				a.flown.forEach((long k, byte r) -> {
					if (r == 2) {
						keep.add(k);
					}
				});
				a.bans.clear();
				a.bans.addAll(keep);
				FieldExplorer fresh = a.make.get();
				fresh.banJumps(a.bans);
				FieldExplorer.Verified again = FieldExplorer.verifyRepaired(fresh, at, a.flight, a.bans, a.flown, ADAPT_ROUNDS, first);
				a.log.add(new Object[] {"field-lifted", "lifted", lifted, "kept", keep.size(), "outcome", again.outcome(), "ms", again.millis()});
				if (again.outcome() == FieldExplorer.Outcome.REACHED) {
					a.replacement = fresh;
					buildNote = "explored after lifting " + lifted + " avoided jumps: " + fresh.summary();
					return fresh.field();
				}
			}
		} else {
			outcome = first ? ex.exploreFirst(at) : ex.explore(at);
		}
		if (outcome == FieldExplorer.Outcome.REACHED) {
			buildNote = (first ? "explored, first answer: " : "explored: ") + ex.summary();
			return ex.field();
		}
		buildNote = "band; explorer " + ex.summary();
		return band == null ? null : band.call();
	}

	/**
	 * Drops the guidance field and anything made from it: when navigation stops, and when a trip to a new destination starts
	 * (g1b-smoke: the last leg's field, whose destination is where the new leg starts, put every point of the new route
	 * behind the player, and the projection ran 130 segments to its end in five ticks). A build still running is for the old
	 * trip: its field is never installed.
	 */
	private void clearGuidance() {
		if (guidance != null || guidanceBuild != null) {
			com.pathwalker.movement.TrajectoryPlanner.useGuide(null);
			recovery.useGuide(null);
		}
		guidance = null;
		guidanceRoute = null;
		guidanceBuilding = null;
		guidanceBuild = null;
		rebuildPending = false;
		derivedPath = null;
		derivedProgressive = null;
		lastDerivedTick = -1000;
		fieldOwner = null;
		buildingOwner = null;
		installedGuide = null;
		explorer = null;
		explorerGoal = null;
		explorerProfile = null;
		adapt = null;
		retryRunUps.clear();
		avoidedPlaces.clear();
		avoidAdded.clear();
		explorerStale = false;
		monitorPath = null;
		firstField = null;
		lastRetargetTick = -1000;
		buildNote = "band";
	}

	/**
	 * The field and the route belong together. A route the block search found after the field was built (a replan, a
	 * partial route carried on as more world loads) is not the field's: for a partial route the field's destination is the
	 * old route's end. Until the field for the new route is built (after its tidying), nothing is guided by the old one:
	 * g1b-smoke, crimson-north-to-south-town, passed 26 and 39 points of new routes the moment they were taken.
	 */
	private Object fieldOwner;
	private Object buildingOwner;
	private GuidanceField installedGuide;

	/** What a route belongs to: the progressive route it is being tidied by, or itself. */
	private Object ownerOf(FollowPath route) {
		return progressive != null && progressive.path() == route ? progressive : route;
	}

	/** The guidance field, if it was built for the route being followed (or the route was made from it); otherwise null. */
	private GuidanceField fieldForRoute() {
		// A route laid out point by point (continueTo) is followed as laid: the field knows only the quickest way to its end,
		// and by that every loop of such a route is a detour to be passed over.
		GuidanceField field = legFromEnd ? null : guidance;
		return field != null && path != null && fieldOwner != null && ownerOf(path) == fieldOwner ? field : null;
	}

	/**
	 * R1, PATHWALKER_FIELD_ON_LANDING (on; 0 off): a field that is ready while the body is in the air on a jump is taken
	 * up when it lands. The field and its way were worked out from where the player stood, and the jump under way was
	 * aimed by what guided it at the take-off: swapping guides in the air had the planner pull the flight back off
	 * its landing. Regression moments trunk-pit-757706 and trunk-pond-20261202 (Galatea, the jump to the 96 ledge): the
	 * field arrived 3 ticks into the jump, its way ran along the ground below, the flight was steered back and down
	 * onto it and a second jump made from there: 42 and 46 ticks to the destination where the jump as begun took 33
	 * and 34. Not waited for beyond FIELD_LANDING_WAIT ticks (a long fall).
	 */
	private static final boolean FIELD_ON_LANDING = !"0".equals(System.getenv("PATHWALKER_FIELD_ON_LANDING"));
	private static final int FIELD_LANDING_WAIT = 40;
	private int fieldWaitTicks;

	private boolean fieldWaitsForLanding() {
		LocalPlayer player = minecraft.player;
		if (!FIELD_ON_LANDING || player == null || state != State.FOLLOWING || player.onGround() || player.isInWater() || player.onClimbable()) {
			return false;
		}
		if (fieldWaitTicks == 0) {
			TripLog.event("field-waits", "for", "the landing");
		}
		return ++fieldWaitTicks <= FIELD_LANDING_WAIT;
	}

	private void updateGuidance() {
		if (legFromEnd) {
			// A route laid out point by point is followed as laid: no field is built for it, and none of its ways replaces it.
			return;
		}
		if (!GUIDANCE_BUILD) {
			return;
		}
		if (state == State.IDLE) {
			clearGuidance();
			return;
		}
		if (guidanceBuild != null && guidanceBuild.isDone() && fieldWaitsForLanding()) {
			// R1: taken up on landing (below).
		} else if (guidanceBuild != null && guidanceBuild.isDone()) {
			fieldWaitTicks = 0;
			try {
				GuidanceField built = guidanceBuild.get();
				takeReplacementExplorer();
				if (built == null) {
					// NG1: a retarget that didn't reach the player; the field there was keeps guiding.
					TripLog.event("guidance-kept", "why", buildNote);
				} else {
					guidance = built;
					guidanceRoute = guidanceBuilding;
					fieldOwner = buildingOwner;
					logGuidance(built, guidanceBuilding);
					// G1b: the field's way becomes the route, if the route it was built round is still the one followed (or, with
					// NO_REPLAN, it was explored again round failed places: its way is taken whatever was followed meanwhile).
					if (GUIDE_ROUTE && (path == guidanceBuilding || rebuildPending) && minecraft.player != null && state == State.FOLLOWING) {
						deriveFromField(minecraft.player, rebuildPending ? "field rebuilt round where the way failed" : "field ready");
					}
					rebuildPending = false;
				}
			} catch (Exception e) {
				TripLog.event("guidance-failed", "error", String.valueOf(e.getCause() != null ? e.getCause() : e));
			}
			guidanceBuild = null;
		}
		// The planner and recovery are guided only by the field for the route being followed.
		GuidanceField fit = fieldForRoute();
		if (GUIDE && fit != installedGuide) {
			com.pathwalker.movement.TrajectoryPlanner.useGuide(fit);
			recovery.useGuide(fit);
			installedGuide = fit;
		}
		boolean tidying = progressive != null && path == progressive.path() && !progressive.isFullyOptimised();
		// A route made from the field (G1b) is not built round again: the field it came from is the one for it.
		boolean derived = path != null && (path == derivedPath || progressive != null && progressive == derivedProgressive);
		if (guidanceBuild != null || path == null || path == guidanceBuilding || derived || tidying || minecraft.level == null || plannedProfile == null) {
			return;
		}
		List<Vec3> points = new java.util.ArrayList<>(path.size());
		for (int i = 0; i < path.size(); i++) {
			points.add(path.point(i));
		}
		Vec3 goal = path.end();
		MovementProfile profile = plannedProfile;
		double fall = safeFall();
		// As the route search has it (AStarPathfinder: HIGH_FALL_LIMIT, FALL_SLACK).
		double maxFall = fall >= 5.0 ? fall - 1.0 : fall;
		WorldScanner scanner = new WorldScanner(minecraft.level, profile.height, true);
		int minY = minecraft.level.getMinY(), maxY = minecraft.level.getMaxY();
		guidanceBuilding = path;
		buildingOwner = ownerOf(path);
		if (EXPLORE && path.isComplete() && minecraft.player != null) {
			FieldExplorer ex = explorerFor(goal, scanner, profile, maxFall, minY, maxY);
			Vec3 at = minecraft.player.position();
			Adapt a = adapt;
			guidanceBuild = GUIDANCE_THREAD.submit(() -> explored(ex, a, at,
				() -> GuidanceField.build(scanner, profile, points, goal, GuidanceField.WIDTH, maxFall, minY, maxY), false));
			return;
		}
		buildNote = "band";
		guidanceBuild = GUIDANCE_THREAD.submit(() -> GuidanceField.build(scanner, profile, points, goal, GuidanceField.WIDTH, maxFall, minY, maxY));
	}

	private void logGuidance(GuidanceField field, FollowPath route) {
		LocalPlayer player = minecraft.player;
		if (player == null || route == null) {
			return;
		}
		GuidanceField.Way way = field.way(player.getX(), player.getY(), player.getZ(), 4000);
		int routeJumps = 0;
		for (int i = 0; i + 1 < route.size(); i++) {
			if (route.segmentType(i).needsJump()) {
				routeJumps++;
			}
		}
		FollowPath.Projection on = route.project(player.getX(), player.getY(), player.getZ(), 0, route.length());
		TripLog.event("guidance", "source", buildNote, "nodes", field.nodes, "reached", field.reached, "longLinks", field.longLinks, "ms", field.millis,
			"fromPlayer", field.ticks(player.getX(), player.getY(), player.getZ()), "wayTicks", way.ticks(), "wayLength", way.length(),
			"wayJumps", way.jumps(), "wayPoints", way.points().size(), "routeLength", route.length(), "routeAlong", on == null ? 0.0 : on.distance(),
			"routeTicks", GuidanceField.priceRoute(route, plannedProfile), "routeJumps", routeJumps, "complete", route.isComplete());
	}

	private State loggedState;
	private FollowPath loggedPath;
	private String loggedStatus = "";
	private int lastRouteLogTick;

	/**
	 * For the trip log: the navigation state, the status line and the route, each time one changes. While the route is being
	 * tidied up a window a tick after it is taken, the whole route goes in at most every ROUTE_LOG_TICKS and once it is done.
	 */
	private void logChanges() {
		if (state != loggedState) {
			TripLog.event("state", "from", loggedState, "to", state, "status", statusMessage);
			loggedState = state;
		}
		if (!java.util.Objects.equals(statusMessage, loggedStatus)) {
			TripLog.event("status", "text", statusMessage);
			loggedStatus = statusMessage;
		}
		if (path != loggedPath) {
			boolean tidying = progressive != null && path == progressive.path() && !progressive.isFullyOptimised();
			if (path == null) {
				TripLog.event("route-dropped");
				loggedPath = null;
			} else if (!tidying || tripTicks - lastRouteLogTick >= ROUTE_LOG_TICKS) {
				logRoute(tidying ? "tidying" : "taken");
				loggedPath = path;
				lastRouteLogTick = tripTicks;
			}
		}
	}

	private static final int ROUTE_LOG_TICKS = 20;

	private void logRoute(String why) {
		List<double[]> points = new java.util.ArrayList<>(path.size());
		List<String> types = new java.util.ArrayList<>(Math.max(0, path.size() - 1));
		for (int i = 0; i < path.size(); i++) {
			Vec3 p = path.point(i);
			points.add(new double[] {p.x, p.y, p.z});
			if (i < path.size() - 1) {
				types.add(path.segmentType(i).name());
			}
		}
		TripLog.event("route", "why", why, "segments", path.size() - 1, "length", path.length(), "complete", path.isComplete(), "types", types, "points", points);
	}

	/**
	 * Keeps the longest tick in the first START_WATCH_TICKS of a trip, and how much of it was route work (searching, smoothing),
	 * and logs them once: what decides whether setting off makes the game stutter.
	 */
	private void noteStartTick(long nanos) {
		if (startLogged || !isActive() || tripTicks < 1) {
			return;
		}
		if (nanos > startLongestTickNanos) {
			startLongestTickNanos = nanos;
			startLongestRouteNanos = routeWorkNanos;
		}
		if (tripTicks >= START_WATCH_TICKS) {
			startLogged = true;
			PathWalkerClient.LOGGER.info("[start] longest walker tick in the first {} ticks: {} ms, {} ms of it route work; search on its own thread {}",
				START_WATCH_TICKS, String.format("%.1f", startLongestTickNanos / 1.0E6), String.format("%.1f", startLongestRouteNanos / 1.0E6),
				!config.legacyController && !AStarPathfinder.isDeterministic() && !searchThreadBroken);
		}
	}

	private void tickTrip() {
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null) {
			if (isActive()) {
				state = State.IDLE;
				statusMessage = "Stopped: left the world";
				movement.release(null, minecraft);
			}
			return;
		}
		if (!isActive()) {
			return;
		}
		if (player.isDeadOrDying()) {
			finish(State.FAILED, "Stopped: the player died", true);
			return;
		}
		if (player.isPassenger()) {
			finish(State.FAILED, "Stopped: the player is riding something", true);
			return;
		}
		if (config.pauseOnManualInput && minecraft.gui.screen() == null && isMovementKeyDown()) {
			pause();
			return;
		}

		if (tickFlight(player)) {
			return;
		}
		movement.engage(player, minecraft);
		tripTicks++;
		movement.observe(player);
		boolean corrected = movement.consumeCorrection();
		recordMotion(player, corrected);

		MovementProfile live = movement.updateProfile(player);
		if (!config.legacyController && plannedProfile != null && live.differsSignificantly(plannedProfile)) {
			// Capabilities changed mid-route, so what was fast or even possible may not be any more.
			profileChanges++;
			movement.onProfileChanged();
			plannedProfile = live;
			if (state == State.FOLLOWING) {
				recovery.resetForNewPath();
				replan(player, "Movement changed, replanning");
			}
		}
		if (corrected && !config.legacyController && handleCorrection(player)) {
			return;
		}

		switch (state) {
			case PLANNING -> {
				long before = System.nanoTime();
				tickPlanning(player);
				routeWorkNanos += System.nanoTime() - before;
			}
			case WAITING_FOR_WORLD -> tickWaiting(player);
			case SETTLING -> tickSettling(player);
			default -> {
			}
		}
		if (state == State.FOLLOWING && holding) {
			movement.idle(player, "Looking for a teleport");
		} else if (state == State.FOLLOWING) {
			if (flight != null && config.useAotv && com.pathwalker.aotv.AotvTravel.hasItem(player) && lastTickDistance > 0.02) {
				flight.audit().walking(walkingBecause);
			}
			if (flight != null && config.useAotv && com.pathwalker.aotv.AotvTravel.hasItem(player) && lastTickDistance > 0.02 && walkedTicks++ % 20 == 0) {
				PathWalkerClient.LOGGER.info("[flight] walking at {}, {} from the destination (trip tick {}): {}", player.blockPosition().toShortString(),
					String.format("%.1f", Math.sqrt(destination.distSqr(player.blockPosition()))), tripTicks, walkingBecause);
			}
			tickFollowing(player);
		} else if (state == State.PLANNING) {
			if (path != null && !holding) {
				// Keep running on the old path while the new one is computed, so momentum isn't lost.
				projection = path.project(player.getX(), player.getY(), player.getZ(), projection == null ? 0 : projection.segment(), searchAhead(player));
				movement.follow(player, path, projection);
			} else {
				// The first trips of a session warm the planner up, so its first real plans aren't cut short by a cold JVM: a plan
				// a tick while the search runs, rather than all at once at the start of the trip (it held the game 300 ms).
				if (!config.legacyController) {
					movement.warmUpStep(player, PLAY_WARM_UP_PLANS, PLAY_WARM_UP_MILLIS);
				}
				movement.idle(player, "Planning");
			}
		}
	}

	private static double searchAhead(LocalPlayer player) {
		return Math.max(6.0, player.getDeltaMovement().horizontalDistance() * 4.0);
	}

	/** Returns true if the trip ended. A server correction is nobody's fault, so it replans without using up any retries. */
	/** A server move this short is rejoined from the trip's field rather than planned for (PATHWALKER_REJOIN=0 for the old). */
	static final boolean REJOIN_AFTER_CORRECTION = !"0".equals(System.getenv("PATHWALKER_REJOIN"));
	private static final double REJOIN_MAX_BLOCKS = 8.0;

	/** How far to the side of the route, and above or below it, a server move can leave the player for the route to be kept. */
	private static final double REJOIN_LATERAL = 4.0;
	private static final double REJOIN_HEIGHT = 1.25;

	/**
	 * Where on the route in hand the player is after a server move, or null when it isn't theirs to steer back to: too far to
	 * the side, on another floor, or (by the trip's field) somewhere the way back to the route is much longer than the gap,
	 * such as the other side of a wall.
	 */
	private FollowPath.Projection rejoinProjection(LocalPlayer player, FollowPath.Projection before, double moved) {
		if (path == null || before == null) {
			return null;
		}
		// Looked for from a little behind where the player was to a little past where the move could have taken them.
		int from = before.segment();
		while (from > 0 && path.distanceAtPoint(from) > before.distance() - moved - 1.0) {
			from--;
		}
		double reach = before.distance() - path.distanceAtPoint(from) + moved + 3.0;
		FollowPath.Projection back = path.project(player.getX(), player.getY(), player.getZ(), from, reach);
		if (back == null || back.lateral() > REJOIN_LATERAL) {
			return null;
		}
		Vec3 on = path.pointAtDistance(back.distance());
		if (Math.abs(on.y - player.getY()) > REJOIN_HEIGHT) {
			return null;
		}
		GuidanceField field = fieldForRoute();
		if (field != null) {
			double here = field.ticks(player.getX(), player.getY(), player.getZ());
			double there = field.ticks(on.x, on.y, on.z);
			if (Double.isNaN(here) || !Double.isNaN(there) && here > there + 4.0 * back.lateral() + 8.0) {
				return null;
			}
		}
		return back;
	}

	private boolean handleCorrection(LocalPlayer player) {
		if (tripTicks - correctionWindowStart > CORRECTION_WINDOW_TICKS) {
			correctionWindowStart = tripTicks;
			correctionsInWindow = 0;
		}
		correctionsInWindow++;
		if (correctionsInWindow > MAX_CORRECTIONS_IN_WINDOW) {
			finish(State.FAILED, "Stopped: the server keeps moving the player back (" + MAX_CORRECTIONS_IN_WINDOW + " corrections in 10s)", true);
			return true;
		}
		if (state == State.FOLLOWING || state == State.SETTLING) {
			FollowPath.Projection before = projection;
			projection = null;
			recovery.resetForNewPath();
			if (state == State.SETTLING) {
				state = State.FOLLOWING;
			}
			// A small move by the server (a lag-back, a push through a wall, a nudge a few blocks aside) leaves the player in
			// the same place as far as the trip goes: the way on is taken from where they now stand out of the trip's own field
			// (replan -> continueWithoutReplan -> deriveFromField), as after a knockback, with no search and no stop. Only a
			// bigger move, or one the field has no way from, is planned for afresh. (SkyBlockLab disturbance tour, 2026-12-12:
			// a 2-block teleport searched for 7 s, and its route arrived mid-jump and put the player off course.)
			double moved = movement.lastCorrectionBlocks();
			if (REJOIN_AFTER_CORRECTION && moved <= REJOIN_MAX_BLOCKS) {
				// First the route already in hand: it is tidied, so the player steers back onto its line as after a knockback.
				// A new route from the field starts blocky (it is tidied over the next ticks), and the view swung one way along
				// its first blocks and back when the tidied one came in (+50 then -45 degrees in half a second).
				FollowPath.Projection back = rejoinProjection(player, before, moved);
				if (back != null) {
					projection = back;
					TripLog.event("correction-rejoin", "moved", moved, "how", "same route", "lateral", back.lateral());
					return false;
				}
				TripLog.event("correction-rejoin", "moved", moved, "how", "from the field");
				replan(player, "Moved by the server, rejoining");
			} else {
				replan(player, "Server moved the player, replanning");
			}
		}
		return false;
	}

	private boolean isMovementKeyDown() {
		return minecraft.options.keyUp.isDown()
			|| minecraft.options.keyDown.isDown()
			|| minecraft.options.keyLeft.isDown()
			|| minecraft.options.keyRight.isDown()
			|| minecraft.options.keyJump.isDown();
	}

	/** Speed always comes from real displacement between ticks. Stored velocity reads low because friction was already applied. */
	private void recordMotion(LocalPlayer player, boolean corrected) {
		Vec3 position = player.position();
		lastTickDistance = 0.0;
		double verticalMove = lastPosition == null ? 0.0 : Math.abs(position.y - lastPosition.y);
		if (lastPosition != null && !corrected) {
			double dx = position.x - lastPosition.x;
			double dz = position.z - lastPosition.z;
			lastTickDistance = Math.sqrt(dx * dx + dz * dz);
			travelled += lastTickDistance;
		}
		lastPosition = position;
		recordProgress(player, position, corrected);
		if (state == State.FOLLOWING) {
			recordLoops(position);
		}
		speedWindow[tripTicks % SPEED_WINDOW_TICKS] = lastTickDistance;
		double sum = 0.0;
		for (double distance : speedWindow) {
			sum += distance;
		}
		recentSpeed = sum / Math.min(SPEED_WINDOW_TICKS, Math.max(1, tripTicks));
		maxSpeed = Math.max(maxSpeed, lastTickDistance * 20.0);

		boolean colliding = player.horizontalCollision && !player.minorHorizontalCollision;
		if (colliding && !wasColliding) {
			collisions++;
		}
		wasColliding = colliding;

		if (!corrected && lastTickDistance < STOPPED_MOVE && verticalMove < STOPPED_MOVE) {
			stillTicks++;
		}
		// A stop only counts mid-route. Starting off, waiting for chunks and the final stop aren't unnecessary.
		if (lastTickDistance > 0.05) {
			movedThisTrip = true;
		}
		if (state == State.FOLLOWING && movedThisTrip && lastTickDistance < STOPPED_MOVE && verticalMove < STOPPED_MOVE) {
			stoppedTicks++;
			if (stoppedTicks == STOP_DETECT_TICKS) {
				stops++;
			}
		} else {
			stoppedTicks = 0;
		}
	}

	/**
	 * "Stalled" means under a block of net movement in 2 seconds. The stop counter misses this: someone jittering against a wall
	 * or shuffling back and forth isn't stationary, but to anyone watching, they're stuck.
	 */
	private void recordProgress(LocalPlayer player, Vec3 position, boolean corrected) {
		if (player.isInWater()) {
			waterTicks++;
			waterDistance += lastTickDistance;
		}
		if (corrected) {
			java.util.Arrays.fill(progressWindow, null);
		}
		int slot = tripTicks % STALL_WINDOW_TICKS;
		Vec3 windowStart = progressWindow[slot];
		progressWindow[slot] = position;
		boolean stalled = (state == State.FOLLOWING || state == State.PLANNING) && windowStart != null && windowStart.distanceTo(position) < STALL_MIN_BLOCKS;
		if (stalled) {
			stalledTicks++;
			if (!wasStalled) {
				stallEvents++;
				TripLog.anomaly("stall", player.level(), position, "state", state, "windowTicks", STALL_WINDOW_TICKS);
			}
		}
		wasStalled = stalled;
	}

	public int stalledTicks() {
		return stalledTicks;
	}

	public int stallEvents() {
		return stallEvents;
	}

	/**
	 * Times the player came back within LOOP_RADIUS blocks (at the same height) of where they stood at least LOOP_MIN_AGE_TICKS
	 * of following earlier, having been more than LOOP_AWAY_BLOCKS away in between: going round in a circle rather than along
	 * the route. Floors of a spiral stair or switchback are more than a block and a half apart, so they don't count. Positions
	 * are sampled once a second and only while following, so time spent planning or waiting for the world doesn't age them.
	 */
	public int loops() {
		return loops;
	}

	private void recordLoops(Vec3 position) {
		if (tripTicks % LOOP_SAMPLE_TICKS != 0) {
			return;
		}
		int newest = breadcrumbs.size() - LOOP_MIN_AGE_TICKS / LOOP_SAMPLE_TICKS;
		if (tripTicks - lastLoopAt >= LOOP_MIN_AGE_TICKS) {
			for (int i = 0; i < newest; i++) {
				Vec3 old = breadcrumbs.get(i);
				if (Math.abs(old.y - position.y) >= LOOP_RADIUS || square(old.x - position.x) + square(old.z - position.z) > LOOP_RADIUS * LOOP_RADIUS) {
					continue;
				}
				boolean wentAway = false;
				for (int j = i + 1; j < breadcrumbs.size() && !wentAway; j++) {
					wentAway = breadcrumbs.get(j).distanceTo(old) > LOOP_AWAY_BLOCKS;
				}
				if (wentAway) {
					loops++;
					lastLoopAt = tripTicks;
					PathWalkerClient.LOGGER.info("[loop] back at {} after {} s", BlockPos.containing(position).toShortString(), (breadcrumbs.size() - i) * LOOP_SAMPLE_TICKS / 20);
					break;
				}
			}
		}
		breadcrumbs.add(position);
	}

	/** Blocks per second while in water, measured from real movement. */
	public double waterSpeed() {
		return waterTicks == 0 ? 0.0 : waterDistance / waterTicks * 20.0;
	}

	public int waterTicks() {
		return waterTicks;
	}

	private void tickPlanning(LocalPlayer player) {
		if (firstField != null) {
			// NG2: the explorer is waited for first; the block search goes on meanwhile where it has a thread of its own.
			if (searchOnThread && search != null && (searchRun == null || searchRun.search != search)) {
				cancelSearchRun();
				searchRun = new SearchRun(search, optimiserForThread());
				SEARCH_THREAD.execute(searchRun);
			}
			if (!firstField.isDone()) {
				return;
			}
			GuidanceField field = null;
			try {
				field = firstField.get();
			} catch (Exception e) {
				TripLog.event("guidance-failed", "error", String.valueOf(e.getCause() != null ? e.getCause() : e));
			}
			firstField = null;
			takeReplacementExplorer();
			TripLog.event("field-first", "source", buildNote, "waitedTicks", tripTicks - firstFieldAsked, "taken", field != null);
			if (field != null && takeFieldRoute(player, field)) {
				completeFirstAnswer(player);
				return;
			}
			if (search == null) {
				return;
			}
		}
		AStarPathfinder.Status status;
		ProgressiveRoute optimisedOnThread = null;
		if (searchOnThread) {
			if (searchRun == null || searchRun.search != search) {
				cancelSearchRun();
				searchRun = new SearchRun(search, optimiserForThread());
				SEARCH_THREAD.execute(searchRun);
			}
			if (!searchRun.done) {
				return;
			}
			SearchRun finished = searchRun;
			searchRun = null;
			if (finished.error != null) {
				PathWalkerClient.LOGGER.warn("[plan] the route search on its own thread failed; searching on the game thread from now on", finished.error);
				searchThreadBroken = true;
				beginPlanning(player);
				return;
			}
			status = finished.status;
			planMillis += search.computeMillis();
			optimisedOnThread = finished.optimised;
			if (optimisedOnThread != null) {
				noteOptimiseTime(finished.optimiseNanos);
			}
		} else {
			long before = System.nanoTime();
			// With no route yet the player is just standing there, so the search can have most of the tick. Once they're running on
			// an old route the search has to leave room for the movement planner.
			status = path == null || searchWhileStanding
				? search.step(WAITING_PLANNING_EXPANSIONS, WAITING_PLANNING_SAFETY_NANOS)
				: search.step(PLANNING_EXPANSIONS, PLANNING_SAFETY_NANOS);
			planMillis += (System.nanoTime() - before) / 1.0E6;
		}
		peakSearchNodes = Math.max(peakSearchNodes, search.storedNodes());
		switch (status) {
			case RUNNING -> {
			}
			case FOUND, PARTIAL -> {
				List<AStarPathfinder.Node> nodes = search.result();
				// Prepared only: this route may yet be set aside to wait for the world, and the one in use must keep its own state.
				Prepared found = optimisedOnThread != null ? new Prepared(optimisedOnThread.path(), optimisedOnThread)
					: prepare(nodes, status == AStarPathfinder.Status.FOUND, scanner);
				boolean sawUnloaded = scanner.sawUnloadedChunk();
				boolean searchedEverything = search.searchedEverything();
				boolean frontierEnd = search.endsAtFrontier();
				List<AStarPathfinder.Node> escape = search.escapeRoute();
				PathWalkerClient.LOGGER.info("[plan] {} from {}: {} sections, {} nodes stored, unloaded chunks seen {}, searched everything {}, "
					+ "{} expanded in {} ms, trip tick {}",
					status, player.blockPosition().toShortString(), found.path().size() - 1, search.storedNodes(), sawUnloaded, searchedEverything,
					search.expandedNodes(), String.format("%.1f", search.computeMillis()), tripTicks);
				TripLog.event("search-done", "status", status, "sections", found.path().size() - 1, "length", found.path().length(), "stored", search.storedNodes(),
					"expanded", search.expandedNodes(), "computeMs", search.computeMillis(), "unloadedSeen", sawUnloaded, "searchedEverything", searchedEverything,
					"frontier", frontierEnd);
				search = null;
				if (status == AStarPathfinder.Status.PARTIAL && !config.legacyController) {
					if (searchedEverything && !sawUnloaded) {
						// Everything reachable is loaded and none of it is the destination, so walking closer wouldn't help.
						finish(State.FAILED, "No route to " + destination.toShortString() + ": nothing reachable leads there from here", true);
						return;
					}
					// F1: a route to the frontier of the loaded world is progress wherever it ends.
					if (!frontierEnd && !improvesOnCurrentPosition(player, found.path())) {
						// Give chunks a moment to arrive first. If that's not the problem, the player is probably down in a hole,
						// and climbing to the highest reachable point beats standing still.
						boolean waitedLongEnough = worldWaitTicks >= ESCAPE_AFTER_WAIT_TICKS;
						if (config.expertMovement && waitedLongEnough && isWorldLoadedAround(player) && escape != null && escapeRoutes < MAX_ESCAPE_ROUTES) {
							escapeRoutes++;
							worldWaitTicks = 0;
							found = prepare(escape, false, scanner);
						} else if (sawUnloaded || waitedLongEnough || config.expertMovement) {
							startWaiting(player);
							return;
						}
					}
				}
				legPlannedAt = tripTicks;
				path = adopt(found);
				projection = path.project(player.getX(), player.getY(), player.getZ(), 0, 8.0);
				recovery.resetForNewPath();
				if (startupTicks < 0) {
					startupTicks = tripTicks;
				}
				worldWaitTicks = 0;
				if (previewOnly) {
					// Only being shown: the route stays drawn and the walker stays out of it, exactly as when paused.
					previewOnly = false;
					routeShownOnly = true;
					state = State.PAUSED;
					movement.release(player, minecraft);
					statusMessage = "Showing the route";
					message(String.format("Walking route: %.0f blocks%s. /pathwalker resume walks it, /pathfind clear removes it.", path.length(),
						status == AStarPathfinder.Status.FOUND ? "" : " (only part of the way: more world has to load)"), true);
					return;
				}
				state = State.FOLLOWING;
				statusMessage = status == AStarPathfinder.Status.FOUND ? "Following" : "Following (partial route, more world to load)";
			}
			case FAILED -> {
				boolean sawUnloaded = scanner.sawUnloadedChunk();
				// None expanded means there was nowhere to start from: the player was standing somewhere the planner can't.
				PathWalkerClient.LOGGER.info("[plan] FAILED from {}: {} nodes stored, unloaded chunks seen {}, {} expanded, trip tick {}",
					player.blockPosition().toShortString(), search.storedNodes(), sawUnloaded, search.expandedNodes(), tripTicks);
				TripLog.event("search-done", "status", "FAILED", "stored", search.storedNodes(), "expanded", search.expandedNodes(), "unloadedSeen", sawUnloaded);
				search = null;
				if (sawUnloaded && !config.legacyController) {
					startWaiting(player);
				} else {
					String goalText = destination.toShortString();
					finish(State.FAILED, "No route to " + goalText + ": nothing reachable leads there from here", true);
				}
			}
		}
	}

	/**
	 * The search for a route from a standstill, run on the route-search thread so the game keeps drawing meanwhile. On the game
	 * thread it held each tick for 30 to 34 ms (1,000 expansions) for over a second at the start of every long route, the
	 * game's frame rate dropping to about 25 for that second: the lag at the start of a route. Here it runs flat out, so the
	 * route also comes sooner.
	 *
	 * It reads the world as the game thread changes it, as a search spread over ticks always has between its steps; the block
	 * reads it makes are ones Minecraft's client makes safely from its own worker threads. Everything else it uses is its own
	 * (its scanner, copies of the failed moves) until done is set, and the game thread reads its results only after that. Only
	 * a search with no route to keep running on goes here, and never in tests (AStarPathfinder.isDeterministic), where the
	 * tick a route arrives on has to be the same every run.
	 */
	private static final class SearchRun implements Runnable {
		private final AStarPathfinder search;
		/** Optimises the route found, whole, on this thread too (optimiserForThread); null leaves that to prepare. */
		private final java.util.function.BiFunction<List<AStarPathfinder.Node>, Boolean, ProgressiveRoute> optimiser;
		private volatile boolean cancelled;
		private volatile boolean done;
		private volatile AStarPathfinder.Status status;
		private volatile ProgressiveRoute optimised;
		private volatile long optimiseNanos;
		private volatile Throwable error;

		SearchRun(AStarPathfinder search, java.util.function.BiFunction<List<AStarPathfinder.Node>, Boolean, ProgressiveRoute> optimiser) {
			this.search = search;
			this.optimiser = optimiser;
		}

		@Override
		public void run() {
			try {
				AStarPathfinder.Status reached = AStarPathfinder.Status.RUNNING;
				while (!cancelled && reached == AStarPathfinder.Status.RUNNING) {
					reached = search.step(THREAD_STEP_EXPANSIONS, THREAD_STEP_SAFETY_NANOS);
				}
				status = reached;
				if (optimiser != null && !cancelled && (reached == AStarPathfinder.Status.FOUND || reached == AStarPathfinder.Status.PARTIAL)) {
					long before = System.nanoTime();
					optimised = optimiser.apply(search.result(), reached == AStarPathfinder.Status.FOUND);
					optimiseNanos = System.nanoTime() - before;
				}
			} catch (Throwable thrown) {
				error = thrown;
			} finally {
				done = true;
			}
		}
	}

	private static final java.util.concurrent.ExecutorService SEARCH_THREAD = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "PathWalker route search");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});

	/**
	 * What the search thread does with the route it finds: the same as prepare and stepProgressive between them, the route
	 * optimised a window at a time, but every window at once, there, before the route is handed over. Each window cost the game
	 * thread 1 to 15 ms, one a tick, in the first ticks of every trip: as the player set off, after the search's own hitch.
	 * Null where prepare smooths the route some other way (whole, for a route only being shown, or not curved at all).
	 * Everything it uses is taken now, on the game thread.
	 */
	private java.util.function.BiFunction<List<AStarPathfinder.Node>, Boolean, ProgressiveRoute> optimiserForThread() {
		boolean curved = config.expertMovement && !config.legacyController;
		if (!curved || !config.progressiveOptimization || previewOnly) {
			return null;
		}
		MovementProfile profile = plannedProfile;
		boolean paths = config.keepsToPaths();
		boolean middle = config.keepsToMiddle();
		double fall = safeFall();
		net.minecraft.world.level.Level level = minecraft.level;
		WorldScanner routeScanner = scanner;
		return (nodes, complete) -> {
			ProgressiveRoute route = new ProgressiveRoute(new PathSmoother(routeScanner, profile, true, paths, middle).clean(nodes), complete);
			WorldScanner own = new WorldScanner(level, profile.height, true);
			PathSmoother smoother = new PathSmoother(own, profile, true, paths, middle);
			TransitionValidator validator = new TransitionValidator(own, profile, fall);
			route.begin(smoother, validator, OPTIMISE_WINDOW_BLOCKS);
			while (!route.isFullyOptimised()) {
				route.step(smoother, validator, 0.0, OPTIMISE_WINDOW_BLOCKS);
			}
			return route;
		};
	}

	/** Stops a search on the thread that is no longer wanted; it ends within a step. */
	private void cancelSearchRun() {
		if (searchRun != null) {
			searchRun.cancelled = true;
			searchRun = null;
		}
	}

	/** A partial route that ends no closer than we already are means the rest of the way simply hasn't loaded yet. */
	private boolean improvesOnCurrentPosition(LocalPlayer player, FollowPath found) {
		return goalDistance(found.end()) < goalDistance(player.position()) - GOAL_PROGRESS_FOR_LEG;
	}

	private double goalDistance(Vec3 position) {
		double dx = destination.getX() + 0.5 - position.x;
		double dz = destination.getZ() + 0.5 - position.z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	private void startWaiting(LocalPlayer player) {
		state = State.WAITING_FOR_WORLD;
		statusMessage = "Waiting for chunks to load";
		worldWaitTicks = Math.max(worldWaitTicks, 1);
		movement.idle(player, "Waiting for world");
		message("Waiting for chunks to load", false);
	}

	private boolean isWorldLoadedAround(LocalPlayer player) {
		int chunkX = player.getBlockX() >> 4;
		int chunkZ = player.getBlockZ() >> 4;
		for (int dx = -LOADED_CHECK_CHUNKS; dx <= LOADED_CHECK_CHUNKS; dx++) {
			for (int dz = -LOADED_CHECK_CHUNKS; dz <= LOADED_CHECK_CHUNKS; dz++) {
				if (!player.level().getChunkSource().hasChunk(chunkX + dx, chunkZ + dz)) {
					return false;
				}
			}
		}
		return true;
	}

	private void tickWaiting(LocalPlayer player) {
		worldWaitTicks++;
		totalWorldWaitTicks++;
		movement.idle(player, "Waiting for world");
		if (worldWaitTicks > WORLD_WAIT_LIMIT_TICKS) {
			finish(State.FAILED, isWorldLoadedAround(player)
				? "Stopped: can't find a way any closer to " + destination.toShortString() + " from here"
				: "Stopped: the world around the route didn't load within " + WORLD_WAIT_LIMIT_TICKS / 20 + "s", true);
			return;
		}
		if (worldWaitTicks % WORLD_WAIT_RETRY_TICKS == 0 && player.onGround()) {
			int waited = worldWaitTicks;
			beginPlanning(player);
			worldWaitTicks = waited;
		}
	}

	private void tickFollowing(LocalPlayer player) {
		int from = projection == null ? 0 : projection.segment();
		int passed = movement.trajectoryPassedPoint(player, path);
		int fieldPassed = GUIDE ? fieldPassedPoint(player, from) : -1;
		if (fieldPassed > Math.max(from, passed)) {
			fieldSkips++;
			TripLog.event("field-skip", "from", from, "to", fieldPassed, "blocks", path.distanceAtPoint(fieldPassed) - (projection == null ? 0.0 : projection.distance()));
			from = fieldPassed;
		}
		projection = path.project(player.getX(), player.getY(), player.getZ(), from, searchAhead(player), Math.max(passed, fieldPassed));
		if (com.pathwalker.movement.MovementOptimizer.forwardOnly && player.onGround()) {
			// A module's loops cross themselves: at a crossing the player is on the later pass, as the planner has them (else
			// they looked off course on the first, and navigation gave up: s64, twice).
			projection = path.laterPass(player.getX(), player.getY(), player.getZ(), projection, com.pathwalker.movement.TrajectoryPlanner.LOOP_SKIP_BLOCKS,
				com.pathwalker.movement.TrajectoryPlanner.LOOP_SKIP_MIN, com.pathwalker.movement.TrajectoryPlanner.LOOP_SKIP_NEAR);
		}
		maybeRederive(player);
		if ((player.onGround() || player.onClimbable() || player.isInWater())
			&& Math.abs(player.getY() - path.pointAtDistance(projection.distance()).y) < FOOTING_HEIGHT_BLOCKS) {
			footingSegment = projection.segment();
			footingPath = path;
		}
		recovery.noteProgressOnGoal(goalDistance(player.position()));
		// On a vine or ladder counts as landed, as it does in replan(). Bobbing at the top of a vine that ends a block below a ledge,
		// the player is in the air half the time and never touches ground; waiting for ground there used up every retry.
		if (replanWhenLanded && (player.onGround() || player.isInWater() || player.onClimbable())) {
			TripLog.event("replan-landed");
			replan(player, "Replanning");
			// A failed route was waiting to be thrown away until the landing, and now it has been.
			if (path == null) {
				movement.idle(player, "Planning");
				return;
			}
		}
		if (isAtEnd(player)) {
			if (path.isComplete()) {
				if (arrivalTicks < 0) {
					arrivalTicks = tripTicks;
				}
				if (config.legacyController) {
					endError = distanceToEnd(player);
					finish(State.ARRIVED, "Arrived in " + String.format("%.1f", arrivalTicks / 20.0) + "s", false);
				} else {
					state = State.SETTLING;
					statusMessage = "Stopping at destination";
					movement.settle(player, path == null ? null : path.end());
				}
				return;
			}
			if (legSearch == null) {
				if (++partialLegs > MAX_PARTIAL_LEGS) {
					finish(State.FAILED, "Gave up: the route needed more than " + MAX_PARTIAL_LEGS + " legs", true);
					return;
				}
				replan(player, "Planning next leg");
				return;
			}
		}
		double speed = player.getDeltaMovement().horizontalDistance();
		// With nothing further along the route, the only point left to aim at is the one just passed, and chasing that at speed means
		// circling it. So stop steering: slide to a stop at a destination, and carry straight on while the next leg finishes planning.
		if (usesBackgroundLegs() && (isAtEnd(player) || isPastEnd(player))) {
			if (!path.isComplete()) {
				tickLegSearch(player, speed, LEG_LATE_EXPANSIONS, LEG_LATE_SAFETY_NANOS);
				if (isPastEnd(player) || isAtEnd(player)) {
					movement.idle(player, "Planning next leg");
					// With no search running, nothing else will ever move the player on from here.
					if (legSearch == null) {
						if (++partialLegs > MAX_PARTIAL_LEGS) {
							finish(State.FAILED, "Gave up: the route needed more than " + MAX_PARTIAL_LEGS + " legs", true);
							return;
						}
						replan(player, "Planning next leg");
					}
					return;
				}
			} else if (!returnedToEnd || isSettleable(player)) {
				if (arrivalTicks < 0) {
					arrivalTicks = tripTicks;
				}
				state = State.SETTLING;
				statusMessage = "Stopping at destination";
				movement.settle(player, path == null ? null : path.end());
				return;
			}
		}
		if (usesBackgroundLegs()) {
			tickLegSearch(player, speed, LEG_PLANNING_EXPANSIONS, LEG_PLANNING_SAFETY_NANOS);
		} else {
			double partialTrigger = Math.max(REPLAN_BEFORE_PARTIAL_END, speed * PARTIAL_END_SECONDS);
			if (!path.isComplete() && path.length() - projection.distance() < partialTrigger && partialLegs <= MAX_PARTIAL_LEGS && !replanWhenLanded
				&& tripTicks - legPlannedAt >= MIN_TICKS_BETWEEN_LEGS) {
				partialLegs++;
				replan(player, "Planning next leg");
			}
		}
		if (!config.legacyController && !isWorldLoadedAhead(speed)) {
			startWaiting(player);
			return;
		}

		// Standing still with every move unsafe usually means the route starts somewhere the player isn't, such as a ledge below
		// them. Waiting for the stall timer left the player frozen at the edge for two seconds, so plan again from here at once.
		// Except at a gap: from a standstill no jump clears a long one, so every option fell short and every new route offered
		// the same jump (an 8-block jump over lava in Deep Caverns). A run-up is what's missing there, so back up once first.
		boolean nothingSafe = movement.nothingSafeTicks() == NOTHING_SAFE_REPLAN_TICKS;
		if (nothingSafe) {
			// Acted on once, here: the count starts again, so the run-up or the new route gets ticks of its own to work in.
			// Left at the mark, it fired again on every tick before the movement planner had looked at the new route even once,
			// and all six replans went by in six ticks: "Can't find a safe way on from here" a third of a second after the first
			// hold, on a west Galatea hillside, without the run-up chosen first ever being made.
			movement.clearNothingSafe();
		}
		int gapSegment = path.segmentType(projection.segment()) == MoveType.GAP_JUMP ? projection.segment()
			: projection.segment() + 1 < path.size() - 1 && path.segmentType(projection.segment() + 1) == MoveType.GAP_JUMP ? projection.segment() + 1
			: -1;
		// One run-up for each gap, wherever it was taken from: the run-up moves the player back, so keyed to where they stood, a
		// gap that can't be jumped at all would get one run-up after another.
		BlockPos gap = gapSegment < 0 ? null : BlockPos.containing(path.point(gapSegment));
		// No plan sees a way on (MovementController's NO_WAY_ON): every plan gets under a block along the route over its whole
		// horizon. Acted on like nothing safe: a run-up first at a gap, otherwise a new route from here, without waiting out
		// recovery's stuck timer.
		boolean noWayOn = !nothingSafe && movement.noWayOnTicks() == MovementController.NO_WAY_ON_TICKS && player.onGround();
		double noWayOnGain = movement.lastGain();
		if (noWayOn) {
			movement.clearNothingSafe();
		}
		if ((nothingSafe || noWayOn) && gap != null && !gap.equals(runUpTriedAt)) {
			runUpTriedAt = gap;
			movement.startRunUp();
			statusMessage = "Taking a run-up";
			markPassingStatus();
			TripLog.anomaly("run-up", player.level(), player.position(), "gap", gap);
			return;
		}
		// exp/adaptive: a jump that came down short is judged by the failure memory, and the way found again from where the
		// player came down (the explorer, repaired round what the failure ruled out); not the same jump again unchanged.
		if (ADAPT) {
			maybeRetryRunUp(player);
		}
		MovementController.JumpOutcome missed = ADAPT ? movement.takeMissedJump() : null;
		if (missed != null && noteMissedJump(missed)) {
			rememberFailedMoves();
			discardRouteOnReplan = true;
			replan(player, "Missed a jump, finding the way on");
			if (state == State.PLANNING) {
				movement.idle(player, "Planning");
				return;
			}
		}
		// exp/quality: the progress monitor. A second without real progress while running into things or climbing the wrong
		// way: the way isn't working, so it is left now, and the next one is kept clear of it.
		if (QUALITY_WALK && state == State.FOLLOWING) {
			if (monitorPath != path) {
				monitor.reset();
				monitorPath = path;
			}
			// The height of the jumps up made counts too (FollowPath.ascent): on a stair of jumps up, flat progress is a block
			// a jump, some 16 ticks each with the God Potion, with the body touching each ledge's face on the way up.
			double progress = projection.distance() + path.descent(projection, player.getY(), player.onGround()) + path.ascent(projection);
			boolean falling = !player.onGround() && !player.isInWater() && !player.onClimbable() && player.getDeltaMovement().y < -0.3;
			Vec3 ahead = path.point(Math.min(projection.segment() + 2, path.size() - 1));
			boolean wrongClimb = player.onClimbable() && player.getDeltaMovement().y > 0.05 && ahead.y < player.getY() - 0.5;
			// R3: touching a face while rising on a jump is how a ledge three or four blocks up is climbed (the feet clear its top
			// only at the peak), not running into something. Touching it on the way down, or on the ground, still counts.
			boolean risingOnJump = !player.onGround() && !player.isInWater() && !player.onClimbable() && player.getDeltaMovement().y > 0.0;
			// Backing up for a run-up loses ground on purpose: the way is judged afresh once it is over.
			if (movement.runningUp()) {
				monitor.reset();
			} else if (monitor.tick(progress, falling, player.horizontalCollision && !(MONITOR_FACE && risingOnJump), wrongClimb)) {
				TripLog.anomaly("ineffective", player.level(), player.position(), "reason", monitor.reason(), "segment", projection.segment(),
					"section", path.segmentType(projection.segment()).name(), "onClimbable", player.onClimbable(), "pushesHeld",
					movement.takeClimbPushesHeld());
				avoidAhead("ineffective: " + monitor.reason());
				rememberFailedMoves();
				if (!NO_REPLAN) {
					dropField();
				}
				discardRouteOnReplan = true;
				recovery.resetForNewPath();
				replan(player, "Not getting anywhere, going another way");
				if (state == State.PLANNING) {
					movement.idle(player, "Planning");
					return;
				}
			}
		}
		// A player on a trajectory plan is where a simulation of the way to the route said they would be (TrajectoryPlanner.following).
		boolean onPlan = !nothingSafe && movement.trajectoryFollowed(player, path);
		RecoveryController.Action planAction = onPlan ? recovery.followingPlan(player, path, projection) : RecoveryController.Action.NONE;
		RecoveryController.Action action = nothingSafe
			? recovery.nothingSafe()
			: onPlan ? planAction : recovery.tick(player, path, projection, scanner);
		if (noWayOn && action == RecoveryController.Action.NONE) {
			action = recovery.noWayOn();
			TripLog.anomaly("no-way-on", player.level(), player.position(), "gain", noWayOnGain, "ticks", MovementController.NO_WAY_ON_TICKS,
				"segment", projection.segment(), "section", path.segmentType(projection.segment()).name());
		}
		// The jump meant to get free was dropped as futile (a ceiling over it, a wall too high): plan again from here now rather
		// than wait out the stuck timer. Wedged under a Deep Caverns overhang, that wait was the 24 ticks from the dropped jump
		// to the stuck replan, after 16 of pushing; the replan then found the way round at once.
		boolean futileJump = movement.takeForcedJumpFutile();
		if (FUTILE_JUMP_REPLAN && futileJump && action == RecoveryController.Action.NONE && player.onGround()) {
			action = recovery.futileJump();
		}
		if (QUALITY_WALK && action == RecoveryController.Action.JUMP && player.onClimbable()) {
			// exp/quality: a jump on a climbable climbs it. Stuck on one, the way is planned again from here instead.
			TripLog.event("recovery-jump-skipped", "why", "on a climbable");
			action = RecoveryController.Action.REPLAN;
		}
		if (action != RecoveryController.Action.NONE) {
			TripLog.anomaly("recovery-" + action.name().toLowerCase(java.util.Locale.ROOT), player.level(), player.position(), "status", recovery.status(),
				"nothingSafe", nothingSafe, "giveUp", action == RecoveryController.Action.GIVE_UP ? recovery.giveUpReason() : null,
				"onGround", player.onGround(), "inWater", player.isInWater(), "onClimbable", player.onClimbable());
		}
		switch (action) {
			case NONE -> {
			}
			case JUMP -> {
				boolean atGap = path.segmentType(projection.segment()) == MoveType.GAP_JUMP
					|| projection.segment() + 1 < path.size() - 1 && path.segmentType(projection.segment() + 1) == MoveType.GAP_JUMP;
				if (atGap) {
					movement.startRunUp();
				} else {
					movement.forceJump(2);
				}
			}
			case REPLAN -> {
				rememberFailedMoves();
				if (QUALITY_WALK) {
					// The way ahead failed: the field's next way is kept clear of it (avoidAhead), or it is the same way again.
					avoidAhead("stuck: " + recovery.status());
					if (!NO_REPLAN) {
						dropField();
					}
				}
				if (nothingSafe && player.onGround()) {
					rememberRefusedTakeoff(player);
				}
				// A local repair goes round where the way failed without stopping the player.
				if (usesBackgroundLegs() && tryLocalRepair(player)) {
					// Nothing is planned again here (the repair is local and the player keeps moving): the screen doesn't say so.
					statusMessage = "Going round, " + recovery.status().toLowerCase().replace(", replanning", "");
					markPassingStatus();
					break;
				}
				if (usesBackgroundLegs()) {
					// This route has just failed, so stop following it rather than keep running in circles until the new one is ready.
					discardRouteOnReplan = true;
				}
				replan(player, recovery.status());
				if (state == State.PLANNING) {
					movement.idle(player, "Planning");
					return;
				}
			}
			case GIVE_UP -> {
				finish(State.FAILED, "Gave up: " + recovery.giveUpReason(), true);
				return;
			}
		}
		if (passingStatus != null && statusMessage == passingStatus && tripTicks - passingStatusAt > PASSING_STATUS_TICKS) {
			statusMessage = path.isComplete() ? "Following" : "Following (partial route, more world to load)";
			passingStatus = null;
		}
		stepProgressive(player);
		movement.follow(player, path, projection);
	}

	private void markPassingStatus() {
		passingStatus = statusMessage;
		passingStatusAt = tripTicks;
	}

	/**
	 * Before throwing the whole route away, look for a short way round the part that just failed, back onto the route a little
	 * further on. That's quick, keeps the rest of a good route, and avoids the moves that failed. Each spot gets one try, so a
	 * way round that fails the same way falls back to planning afresh.
	 */
	private boolean tryLocalRepair(LocalPlayer player) {
		if (path == null || !(player.onGround() || player.isInWater())) {
			return repairNot("not on the ground or in water");
		}
		BlockPos here = player.blockPosition();
		if (lastRepairAt != null && lastRepairAt.distManhattan(here) <= REPAIR_SAME_SPOT_BLOCKS) {
			return repairNot("tried here already");
		}
		lastRepairAt = here;
		List<AStarPathfinder.Node> nodes = path.rawNodes();
		int closest = closestNodeIndex(nodes, player);
		int target = Math.min(nodes.size() - 1, closest + REPAIR_AHEAD_NODES);
		if (target <= closest) {
			return repairNot("nothing ahead to rejoin");
		}
		AStarPathfinder.Node rejoin = nodes.get(target);
		WorldScanner repairScanner = new WorldScanner(player.level(), plannedProfile.height, true);
		AStarPathfinder repair = new AStarPathfinder(repairScanner, config, plannedProfile, resolveStart(repairScanner, player), new BlockPos(rejoin.x, rejoin.y, rejoin.z), failedMoves, failedJumpAreas)
			.avoidingTakeoffs(failedTakeoffs)
			.arrivingWith(player.getDeltaMovement().x, player.getDeltaMovement().z, player.onGround());
		long before = System.nanoTime();
		AStarPathfinder.Status status = repair.step(REPAIR_EXPANSIONS, REPAIR_SAFETY_NANOS);
		planMillis += (System.nanoTime() - before) / 1.0E6;
		peakSearchNodes = Math.max(peakSearchNodes, repair.storedNodes());
		if (status != AStarPathfinder.Status.FOUND) {
			return repairNot("no way round found (" + status + ")");
		}
		// Only a genuinely short way round counts. A long detour means the problem is bigger than this spot, and that's a job
		// for planning afresh, which weighs the whole rest of the route.
		List<AStarPathfinder.Node> detour = repair.result();
		if (detour.size() > (target - closest) * REPAIR_MAX_STRETCH + REPAIR_SLACK_NODES) {
			return repairNot("way round too long: " + detour.size() + " nodes for " + (target - closest));
		}
		List<AStarPathfinder.Node> merged = new java.util.ArrayList<>(detour);
		merged.addAll(nodes.subList(target + 1, nodes.size()));
		path = adopt(prepare(merged, path.isComplete(), repairScanner));
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, LEG_JOIN_SEARCH_BLOCKS);
		recovery.resetForNewPath();
		localRepairs++;
		TripLog.event("repair", "result", "taken", "nodes", detour.size(), "replacing", target - closest);
		return true;
	}

	/** For the trip log: why a local repair came to nothing. Always false. */
	private static boolean repairNot(String why) {
		TripLog.event("repair", "result", why);
		return false;
	}

	private int closestNodeIndex(List<AStarPathfinder.Node> nodes, LocalPlayer player) {
		int closest = 0;
		double best = Double.POSITIVE_INFINITY;
		// A route laid out by a module may cross itself (a loop), as in nodesFromPlayer: the node the player is at is the one
		// near how far along they have got, not a later pass through the same place. Taken from the later pass, a repair rejoined
		// the route 40 blocks on, the loop between was dropped while the player ran on round it, and they stopped (sand w1).
		double along = 0.0;
		for (int i = 0; i < nodes.size(); i++) {
			AStarPathfinder.Node node = nodes.get(i);
			if (legFromEnd && i > 0) {
				along += Math.hypot(node.x - nodes.get(i - 1).x, node.z - nodes.get(i - 1).z);
				if (along > LOOP_JOIN_BLOCKS + (projection == null ? 0.0 : 1.2 * projection.distance())) {
					break;
				}
			}
			double squared = square(node.x + 0.5 - player.getX()) + square(node.standY - player.getY()) + square(node.z + 0.5 - player.getZ());
			if (squared < best) {
				best = squared;
				closest = i;
			}
		}
		return closest;
	}

	/** A route ready to follow, with its progressive optimiser when it has one. Nothing changes until adopt() takes it. */
	private record Prepared(FollowPath path, ProgressiveRoute progressive) {}

	/**
	 * Turns found A* nodes into a route to follow, without switching to it yet. With progressive optimisation only the first
	 * window is smoothed and checked now, so the player can set off at once; stepProgressive does the rest a window at a time
	 * on the way. Without it (or with the original controller) the whole route is smoothed up front and checked, as before.
	 */
	private Prepared prepare(List<AStarPathfinder.Node> nodes, boolean complete, WorldScanner routeScanner) {
		boolean curved = config.expertMovement && !config.legacyController;
		PathSmoother smoother = new PathSmoother(routeScanner, plannedProfile, curved, config.keepsToPaths(), config.keepsToMiddle());
		long before = System.nanoTime();
		Prepared prepared;
		if (!curved || !config.progressiveOptimization || previewOnly) {
			prepared = new Prepared(checked(smoother.smooth(nodes, complete), routeScanner), null);
		} else {
			ProgressiveRoute route = new ProgressiveRoute(smoother.clean(nodes), complete);
			// A scanner of its own, as in checked(): the planner reads the search scanner's unloaded-chunk mark straight after.
			WorldScanner own = new WorldScanner(minecraft.level, plannedProfile.height, true);
			route.begin(new PathSmoother(own, plannedProfile, true, config.keepsToPaths(), config.keepsToMiddle()), new TransitionValidator(own, plannedProfile, safeFall()), OPTIMISE_WINDOW_BLOCKS);
			prepared = new Prepared(route.path(), route);
		}
		noteOptimiseTime(System.nanoTime() - before);
		return prepared;
	}

	/**
	 * Switches to a prepared route. Its optimiser replaces the last one, whose window counts stay in the trip's totals, and
	 * anything its first window turned up (a rejected window, a raw section that failed the check) is logged and counted now.
	 */
	private FollowPath adopt(Prepared prepared) {
		if (legFromEnd && System.getenv("PATHWALKER_SAND_DEBUG") != null) {
			StackTraceElement[] trace = new Throwable().getStackTrace();
			com.pathwalker.PathWalkerClient.LOGGER.info("[sand-adopt] t{} raw {} -> {} from {}:{} < {}:{}", tripTicks, path == null ? -1 : path.rawNodes().size(), prepared.path().rawNodes().size(),
				trace[1].getMethodName(), trace[1].getLineNumber(), trace[2].getMethodName(), trace[2].getLineNumber());
		}
		if (progressive != null) {
			optimiseAccepted += progressive.accepted();
			optimiseRejected += progressive.rejected();
		}
		progressive = prepared.progressive();
		progressiveInvalidCounted = 0;
		if (progressive != null) {
			noteProgressiveProblems();
		}
		return prepared.path();
	}

	private void noteOptimiseTime(long nanos) {
		optimiseNanos += nanos;
		optimiseSlowestNanos = Math.max(optimiseSlowestNanos, nanos);
	}

	/**
	 * Optimises the next window of the route, one a tick from the moment the route is taken until the whole of it is done, so
	 * a route of a few hundred blocks is straight end to end within a second or so of setting off. (It used to wait until the
	 * player came within 15 to 40 blocks of the end of the optimised part, so what lay further on stayed raw and the line was
	 * only ever tidied up just in front of them.) One window a tick keeps the cost bounded; the windows cost 1 to 10 ms. The
	 * route only ever changes beyond the committed join ahead of the player, so their section and the distance along it are
	 * the same on the new path.
	 */
	private void stepProgressive(LocalPlayer player) {
		if (progressive == null || progressive.path() != path || progressive.isFullyOptimised()) {
			return;
		}
		long before = System.nanoTime();
		WorldScanner own = new WorldScanner(minecraft.level, plannedProfile.height, true);
		boolean changed = progressive.step(new PathSmoother(own, plannedProfile, true, config.keepsToPaths(), config.keepsToMiddle()), new TransitionValidator(own, plannedProfile, safeFall()),
			projection.distance(), OPTIMISE_WINDOW_BLOCKS);
		if (changed) {
			noteProgressiveProblems();
			if (legFromEnd && System.getenv("PATHWALKER_SAND_DEBUG") != null && progressive.path().rawNodes().size() != path.rawNodes().size()) {
				com.pathwalker.PathWalkerClient.LOGGER.info("[sand-adopt] t{} progressive raw {} -> {}", tripTicks, path.rawNodes().size(), progressive.path().rawNodes().size());
			}
			path = progressive.path();
			projection = path.project(player.getX(), player.getY(), player.getZ(), projection.segment(), searchAhead(player));
		}
		noteOptimiseTime(System.nanoTime() - before);
		routeWorkNanos += System.nanoTime() - before;
	}

	/**
	 * How long a window of the route is smoothed at a time: long enough that a straight walk is pulled into one line, not a
	 * line kinked at every join (the joins are pulled straight as well, see ProgressiveRoute), and short enough that one costs
	 * a few milliseconds and a window that fails its check leaves little of the route raw.
	 */
	private static final double OPTIMISE_WINDOW_BLOCKS = 40.0;

	private void noteProgressiveProblems() {
		String rejectedWindow = progressive.takeProblem();
		if (rejectedWindow != null) {
			PathWalkerClient.LOGGER.info("[optimise] smoothed window rejected, raw sections kept: {}", rejectedWindow);
		}
		String raw = progressive.takeInvalid();
		if (raw != null) {
			PathWalkerClient.LOGGER.info("[route check] {}", raw);
		}
		invalidTransitions += progressive.invalid() - progressiveInvalidCounted;
		progressiveInvalidCounted = progressive.invalid();
	}

	private double safeFall() {
		return Math.max(0.0, plannedProfile.safeFallDistance - 3.0 + config.maxFallBlocks);
	}

	/**
	 * A route smoothed whole goes through the transition check before the player follows it. A failure is counted and logged
	 * with the reason; the route is still used, since the movement planner's own safety checks stop anything dangerous, but a
	 * non-zero count in the results means the route builder has made a section the player can't really follow. (A route
	 * optimised progressively is checked window by window instead, in ProgressiveRoute.)
	 */
	private FollowPath checked(FollowPath route, WorldScanner routeScanner) {
		// A scanner of its own: reading through the search's scanner marked it as having seen unloaded chunks, and the planner
		// reads that mark right afterwards to decide whether to wait for the world, so merely checking a route changed it.
		WorldScanner own = new WorldScanner(minecraft.level, plannedProfile.height, !config.legacyController);
		List<String> problems = new TransitionValidator(own, plannedProfile, safeFall()).check(route);
		invalidTransitions += problems.size();
		for (String problem : problems.subList(0, Math.min(problems.size(), 3))) {
			PathWalkerClient.LOGGER.info("[route check] {}", problem);
		}
		return route;
	}

	/** Route sections that failed the transition check this trip. */
	public int invalidTransitions() {
		return invalidTransitions;
	}

	public int localRepairs() {
		return localRepairs;
	}

	private boolean usesBackgroundLegs() {
		return config.expertMovement && !config.legacyController;
	}

	/**
	 * A route too far to plan in one go is built in legs. The next leg is planned in the background, from the end of the current
	 * route rather than from the player, starting long before they get there. They keep running, and the two join up seamlessly.
	 */
	private void noteSeenChunks(LocalPlayer player) {
		if (tripTicks - seenNotedAt < SEEN_EVERY_TICKS) {
			return;
		}
		seenNotedAt = tripTicks;
		int chunkX = player.getBlockX() >> 4;
		int chunkZ = player.getBlockZ() >> 4;
		for (int dx = -LOADED_CHUNKS; dx <= LOADED_CHUNKS; dx++) {
			for (int dz = -LOADED_CHUNKS; dz <= LOADED_CHUNKS; dz++) {
				if (player.level().getChunkSource().hasChunk(chunkX + dx, chunkZ + dz)) {
					long key = AStarPathfinder.chunkKey(chunkX + dx, chunkZ + dz);
					loadedChunks.add(key);
					if (Math.abs(dx) <= SEEN_CHUNKS && Math.abs(dz) <= SEEN_CHUNKS) {
						seenChunks.put(key, tripTicks);
					}
				}
			}
		}
	}

	/** True where (x, z) is beside unloaded world that has never been loaded this trip (F5): a way there leads to something new. */
	private boolean bordersNewWorld(LocalPlayer player, int x, int z) {
		for (int side = 0; side < 4; side++) {
			int chunkX = x + (side == 0 ? -2 : side == 1 ? 2 : 0) >> 4;
			int chunkZ = z + (side == 2 ? -2 : side == 3 ? 2 : 0) >> 4;
			if (!player.level().getChunkSource().hasChunk(chunkX, chunkZ) && !loadedChunks.contains(AStarPathfinder.chunkKey(chunkX, chunkZ))) {
				return true;
			}
		}
		return false;
	}

	private static boolean sameNode(AStarPathfinder.Node a, AStarPathfinder.Node b) {
		return a.x == b.x && a.y == b.y && a.z == b.z;
	}

	/** The route's place this far ahead of the player, or its last: where a rolling search of the way on begins (F2). */
	private AStarPathfinder.Node joinAhead(LocalPlayer player, double blocks) {
		List<AStarPathfinder.Node> ahead = nodesFromPlayer(player);
		double along = 0.0;
		for (int i = 1; i < ahead.size(); i++) {
			along += nodeDistance(ahead.get(i - 1), ahead.get(i));
			if (along >= blocks) {
				return ahead.get(i);
			}
		}
		return ahead.get(ahead.size() - 1);
	}

	/**
	 * The straight way from a route's end to a goal near it, cell by cell, when every step of it is plain walking on one
	 * level with nothing that hurts in or right beside it. Null otherwise: then a search finds the way.
	 */
	private static List<AStarPathfinder.Node> directLeg(WorldScanner scanner, AStarPathfinder.Node from, BlockPos goal) {
		int dx = goal.getX() - from.x;
		int dz = goal.getZ() - from.z;
		int steps = Math.max(Math.abs(dx), Math.abs(dz));
		if (steps == 0 || steps > 12) {
			return null;
		}
		List<AStarPathfinder.Node> leg = new java.util.ArrayList<>(steps + 1);
		leg.add(from);
		AStarPathfinder.Node at = from;
		for (int i = 1; i <= steps; i++) {
			int x = from.x + Math.round(dx * i / (float) steps);
			int z = from.z + Math.round(dz * i / (float) steps);
			AStarPathfinder.Node next = plainStep(scanner, at, x, z);
			if (next == null) {
				return null;
			}
			if (x != at.x && z != at.z && (plainStep(scanner, at, x, at.z) == null || plainStep(scanner, at, at.x, z) == null)) {
				// Cornerwise past something that is not plain ground.
				return null;
			}
			leg.add(next);
			at = next;
		}
		return at.x == goal.getX() && at.z == goal.getZ() ? leg : null;
	}

	private static AStarPathfinder.Node plainStep(WorldScanner scanner, AStarPathfinder.Node at, int x, int z) {
		double stand = scanner.standHeight(x, at.y, z);
		if (Double.isNaN(stand) || Math.abs(stand - at.standY) > 0.55 || !scanner.fits(x, z, stand)) {
			return null;
		}
		for (int side = 0; side < 5; side++) {
			int cx = x + (side == 1 ? 1 : side == 2 ? -1 : 0);
			int cz = z + (side == 3 ? 1 : side == 4 ? -1 : 0);
			if (scanner.cell(cx, at.y, cz).hazard() || scanner.cell(cx, at.y + 1, cz).hazard()) {
				return null;
			}
		}
		return new AStarPathfinder.Node(x, at.y, z, stand);
	}

	private void tickLegSearch(LocalPlayer player, double speed, int expansions, long safetyNanos) {
		noteSeenChunks(player);
		if (loopLeg != null) {
			if (player.onGround() || player.isInWater() || player.onClimbable()) {
				List<AStarPathfinder.Node> across = loopLeg;
				loopLeg = null;
				joinLoopLeg(player, loopLegFrom, loopLegTo, across);
			}
			return;
		}
		if (legSearch == null && loopStart != null) {
			// Only across the loop's gap, from where it leaves the route to where it comes back: a few blocks, done in a tick or
			// two. The player is on their way to the spot, and a search on to the goal from there took 20 ticks, long enough for
			// them to be up the stair before it ended.
			legScanner = new WorldScanner(player.level(), plannedProfile.height, !config.legacyController);
			legSearch = new AStarPathfinder(legScanner, config, plannedProfile, new BlockPos(loopStart.x, loopStart.y, loopStart.z),
				new BlockPos(loopEnd.x, loopEnd.y, loopEnd.z), failedMoves, failedJumpAreas).avoidingTakeoffs(failedTakeoffs);
			legSearch.limitWork(LOOP_SEARCH_EXPANSIONS);
		}
		if (loopStart != null) {
			expansions = Math.max(expansions, LEG_LATE_EXPANSIONS);
			safetyNanos = Math.max(safetyNanos, LEG_LATE_SAFETY_NANOS);
		}
		if (legSearch == null) {
			double remaining = path.length() - projection.distance();
			// Judged by the speed the player can hold as well as their current speed, so a slow moment doesn't start it too late.
			double planningSpeed = Math.max(speed, plannedProfile.steadyMovePerTick());
			long chunk = AStarPathfinder.chunkKey(player.getBlockX() >> 4, player.getBlockZ() >> 4);
			boolean near = remaining < Math.max(LEG_LOOKAHEAD_MIN_BLOCKS, planningSpeed * LEG_LOOKAHEAD_TICKS);
			if (!path.isComplete() && tripTicks >= legRetryAt && (near || legFromEnd || ROLLING && chunk != legSearchChunk)) {
				List<AStarPathfinder.Node> nodes = path.rawNodes();
				AStarPathfinder.Node last = nodes.get(nodes.size() - 1);
				legJoin = null;
				if (ROLLING && !legFromEnd) {
					legSearchChunk = chunk;
					last = joinAhead(player, Math.max(ROLLING_JOIN_BLOCKS, planningSpeed * ROLLING_JOIN_TICKS) * rollingScale);
					legJoin = last;
				}
				legScanner = new WorldScanner(player.level(), plannedProfile.height, !config.legacyController);
				if (legFromEnd) {
					// A point of a route laid out by a module: where the ground between is plain walking, the way there is the straight
					// line, with no search (a search weaves cell by cell round whatever it prices, and the route is wanted as laid).
					List<AStarPathfinder.Node> direct = directLeg(legScanner, last, resolveGoal(legScanner, destination));
					if (direct != null) {
						List<AStarPathfinder.Node> joined = new java.util.ArrayList<>(nodesFromPlayer(player));
						joined.addAll(direct.subList(1, direct.size()));
						if (startsAtPlayer(player, joined)) {
							path = adopt(prepare(joined, true, legScanner));
							projection = path.project(player.getX(), player.getY(), player.getZ(), 0, LEG_JOIN_SEARCH_BLOCKS);
							recovery.resetForNewPath();
							legPlannedAt = tripTicks;
							partialLegs++;
							statusMessage = "Following";
							return;
						}
					}
				}
				legSearch = new AStarPathfinder(legScanner, config, plannedProfile, new BlockPos(last.x, last.y, last.z), resolveGoal(legScanner, destination), failedMoves, failedJumpAreas)
					.avoidingTakeoffs(failedTakeoffs).rememberingSeen(seenChunks);
			}
			return;
		}
		long before = System.nanoTime();
		AStarPathfinder.Status status = legSearch.step(expansions, safetyNanos);
		planMillis += (System.nanoTime() - before) / 1.0E6;
		routeWorkNanos += System.nanoTime() - before;
		peakSearchNodes = Math.max(peakSearchNodes, legSearch.storedNodes());
		if (status == AStarPathfinder.Status.RUNNING) {
			return;
		}
		// The trip tick a leg's search ends on is what has to repeat from run to run for the trip itself to repeat.
		PathWalkerClient.LOGGER.info("[leg] {} at trip tick {}: {} expanded in {} ms, {} nodes stored",
			status, tripTicks, legSearch.expandedNodes(), String.format("%.1f", legSearch.computeMillis()), legSearch.storedNodes());
		boolean found = status == AStarPathfinder.Status.FOUND;
		AStarPathfinder.Node loopedFrom = loopStart;
		AStarPathfinder.Node loopedTo = loopEnd;
		loopStart = null;
		loopEnd = null;
		if (loopedFrom != null) {
			// Only a way all the way across the gap will do.
			List<AStarPathfinder.Node> across = found ? legSearch.result() : null;
			legSearch = null;
			if (across == null) {
				TripLog.event("leg-loop-join", "taken", false, "noWayAcross", true, "status", status);
				return;
			}
			loopLeg = across;
			loopLegFrom = loopedFrom;
			loopLegTo = loopedTo;
			loopLegAt = tripTicks;
			if (player.onGround() || player.isInWater() || player.onClimbable()) {
				loopLeg = null;
				joinLoopLeg(player, loopedFrom, loopedTo, across);
			}
			return;
		}
		if (status == AStarPathfinder.Status.FAILED) {
			legSearch = null;
			legRetryAt = tripTicks + LEG_RETRY_TICKS;
			return;
		}
		List<AStarPathfinder.Node> next = legSearch.result();
		AStarPathfinder.Node end = next.get(next.size() - 1);
		boolean frontierLeg = legSearch.endsAtFrontier();
		AStarPathfinder.Node routeEnd = path.rawNodes().get(path.rawNodes().size() - 1);
		legEndFresh = legSearch.freshFrontierAt(routeEnd.x, routeEnd.z);
		TripLog.event("leg", "status", status, "sections", next.size() - 1, "frontier", frontierLeg, "expanded", legSearch.expandedNodes(), "end", new Vec3(end.x + 0.5, end.standY, end.z + 0.5));
		legSearch = null;
		boolean improves = goalDistance(new Vec3(end.x + 0.5, end.standY, end.z + 0.5)) < goalDistance(path.end()) - GOAL_PROGRESS_FOR_LEG;
		if (!found && !improves && !frontierLeg) {
			// The world beyond hasn't loaded yet. Keep running, and look again shortly.
			legRetryAt = tripTicks + LEG_RETRY_TICKS;
			return;
		}
		List<AStarPathfinder.Node> ahead = nodesFromPlayer(player);
		boolean needed = true;
		if (ROLLING && legJoin != null) {
			int join = -1;
			for (int i = 0; i < ahead.size() && join < 0; i++) {
				if (sameNode(ahead.get(i), legJoin)) {
					join = i;
				}
			}
			if (join < 0) {
				// The player is past the place the search began at, so its way on begins behind them. Again, from further ahead.
				rollingScale = Math.min(4, rollingScale * 2);
				legRetryAt = tripTicks;
				legSearchChunk = Long.MIN_VALUE;
				TripLog.event("leg-join", "taken", false, "why", "the player passed the join");
				return;
			}
			rollingScale = 1;
			// A way on that comes back through the route before the join leaves from there: no walk to the join and back.
			int keep = join;
			int from = 0;
			back:
			for (int j = 0; j < join; j++) {
				for (int i = next.size() - 1; i > 0; i--) {
					if (sameNode(ahead.get(j), next.get(i))) {
						keep = j;
						from = i;
						break back;
					}
				}
			}
			List<AStarPathfinder.Node> current = ahead;
			ahead = new java.util.ArrayList<>(current.subList(0, keep + 1));
			next = next.subList(from, next.size());
			int size = ahead.size() + next.size() - 1;
			int common = 0;
			while (common < current.size() && common < size
				&& sameNode(current.get(common), common < ahead.size() ? ahead.get(common) : next.get(common - ahead.size() + 1))) {
				common++;
			}
			if (common == current.size() && size == current.size()) {
				// The same route: nothing new has loaded that changes it.
				legRetryAt = tripTicks + LEG_RETRY_TICKS;
				return;
			}
			double tail = 0.0;
			for (int i = Math.max(1, common); i < current.size(); i++) {
				tail += nodeDistance(current.get(i - 1), current.get(i));
			}
			boolean extension = common == current.size() || tail <= ROLLING_TAIL_BLOCKS;
			double remaining = path.length() - projection.distance();
			boolean near = remaining < Math.max(LEG_LOOKAHEAD_MIN_BLOCKS, Math.max(speed, plannedProfile.steadyMovePerTick()) * LEG_LOOKAHEAD_TICKS);
			needed = near;
			boolean seenBefore = !extension && !near && !(frontierLeg && bordersNewWorld(player, end.x, end.z));
			if (!found && (extension ? !near : legEndFresh || seenBefore)) {
				legRetryAt = tripTicks + LEG_RETRY_TICKS;
				TripLog.event("leg-join", "taken", false, "why", extension ? "an extension, not needed yet" : legEndFresh
					? "the route's end is still a fresh frontier" : "the other way leads only to world seen before",
					"common", common, "tail", tail);
				return;
			}
			TripLog.event("leg-join", "taken", true, "why", found ? "found" : extension ? "extension" : "another way", "kept", ahead.size(),
				"cut", join - keep, "common", common, "tail", tail, "remaining", remaining);
		}
		List<AStarPathfinder.Node> merged = new java.util.ArrayList<>(ahead);
		merged.addAll(next.subList(1, next.size()));
		if (!startsAtPlayer(player, merged) && !needed) {
			// F2: the route in use goes on far enough, so nothing is planned again for this: the way on is looked for again shortly.
			legRetryAt = tripTicks + LEG_RETRY_TICKS;
			legSearchChunk = Long.MIN_VALUE;
			TripLog.event("leg-join", "taken", false, "why", "the joined route begins a ledge away from the player");
			return;
		}
		if (!startsAtPlayer(player, merged)) {
			// Joining would hand the player a route starting somewhere they aren't. Plan from where they really are instead.
			replan(player, "Replanning from here");
			return;
		}
		double lengthBefore = path.length() - projection.distance();
		int rawBefore = path.rawNodes().size();
		path = adopt(prepare(merged, found, legScanner));
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, LEG_JOIN_SEARCH_BLOCKS);
		if (legFromEnd && System.getenv("PATHWALKER_SAND_DEBUG") != null) {
			com.pathwalker.PathWalkerClient.LOGGER.info("[sand-leg] t{} raw {} ahead {} leg {} merged {} -> raw {} left {} -> {} (projected {} of {})", tripTicks, rawBefore, ahead.size(), next.size(), merged.size(),
				path.rawNodes().size(), String.format("%.1f", lengthBefore), String.format("%.1f", path.length() - projection.distance()), String.format("%.1f", projection.distance()), String.format("%.1f", path.length()));
		}
		recovery.resetForNewPath();
		legPlannedAt = tripTicks;
		partialLegs++;
		statusMessage = found ? "Following" : "Following (partial route, more world to load)";
		noteLoop(ahead, next);
	}


	/**
	 * Notes a joined leg that comes back to beside the route ahead, so a way straight across the gap is searched for
	 * (LEG_LOOP, F019). A leg is searched from the end of a partial route, and with more of the world loaded, the way on can
	 * turn out to be back past where that route went. On Mushroom Desert the partial route climbed a stair, and its next leg
	 * came back down beside the stair's foot, a jump up from it: the player climbed the stair and came down again, 2.7 s.
	 */
	private void noteLoop(List<AStarPathfinder.Node> ahead, List<AStarPathfinder.Node> leg) {
		// A route a caller lays out point by point (continueTo) is meant to come round on itself: no way across is looked for.
		if (!LEG_LOOP || legFromEnd || loopSearches >= MAX_LOOP_SEARCHES || ahead.size() < 2 || leg.size() < 2) {
			return;
		}
		double[] toEnd = new double[ahead.size()];
		for (int i = ahead.size() - 2; i >= 0; i--) {
			toEnd[i] = toEnd[i + 1] + nodeDistance(ahead.get(i), ahead.get(i + 1));
		}
		double rise = plannedProfile.jumpApex();
		double fall = safeFall();
		int earliest = -1;
		int closing = -1;
		double loopLength = 0.0;
		double along = 0.0;
		for (int j = 1; j < leg.size(); j++) {
			along += nodeDistance(leg.get(j - 1), leg.get(j));
			AStarPathfinder.Node b = leg.get(j);
			int limit = earliest < 0 ? ahead.size() - 1 : earliest;
			for (int i = 0; i < limit; i++) {
				AStarPathfinder.Node a = ahead.get(i);
				double up = b.standY - a.standY;
				if (up > rise || -up > fall || Math.hypot(b.x - a.x, b.z - a.z) > LOOP_REACH_BLOCKS) {
					continue;
				}
				double loop = toEnd[i] + along;
				if (loop - nodeDistance(a, b) >= LOOP_MIN_DETOUR_BLOCKS) {
					earliest = i;
					closing = j;
					loopLength = loop;
					break;
				}
			}
		}
		if (earliest < 0) {
			return;
		}
		loopStart = ahead.get(earliest);
		loopEnd = leg.get(closing);
		loopSearches++;
		AStarPathfinder.Node back = loopEnd;
		TripLog.event("leg-loop", "from", new double[] {loopStart.x + 0.5, loopStart.standY, loopStart.z + 0.5}, "backAt",
			new double[] {back.x + 0.5, back.standY, back.z + 0.5}, "loop", loopLength, "gap", nodeDistance(loopStart, back), "searches", loopSearches);
	}

	/**
	 * The way across a loop's gap (noteLoop) takes the place of the way round, if the player hasn't passed where the loop leaves
	 * the route and the way across is the shorter. The route after the spot the loop comes back to stays as it was.
	 */
	private void joinLoopLeg(LocalPlayer player, AStarPathfinder.Node from, AStarPathfinder.Node to, List<AStarPathfinder.Node> across) {
		List<AStarPathfinder.Node> ahead = nodesFromPlayer(player);
		int at = indexOf(ahead, from, 0);
		int back = at < 0 ? -1 : indexOf(ahead, to, at + 1);
		double kept = back < 0 ? 0.0 : nodeLength(ahead.subList(at, back + 1));
		double offered = nodeLength(across);
		boolean taken = back >= 0 && offered < kept - LOOP_MIN_SAVING_BLOCKS;
		TripLog.event("leg-loop-join", "taken", taken, "passed", at < 0, "keptLength", kept, "newLength", offered,
			"waitedTicks", tripTicks - loopLegAt, "nodeAhead", at);
		if (!taken) {
			return;
		}
		List<AStarPathfinder.Node> merged = new java.util.ArrayList<>(ahead.subList(0, at + 1));
		merged.addAll(across.subList(1, across.size()));
		merged.addAll(ahead.subList(back + 1, ahead.size()));
		if (!startsAtPlayer(player, merged)) {
			return;
		}
		boolean complete = path.isComplete();
		path = adopt(prepare(merged, complete, legScanner));
		projection = path.project(player.getX(), player.getY(), player.getZ(), 0, LEG_JOIN_SEARCH_BLOCKS);
		recovery.resetForNewPath();
		legPlannedAt = tripTicks;
	}

	/** The first node from {@code start} on at the same block as {@code node}, or -1. */
	private static int indexOf(List<AStarPathfinder.Node> nodes, AStarPathfinder.Node node, int start) {
		for (int i = start; i < nodes.size(); i++) {
			AStarPathfinder.Node other = nodes.get(i);
			if (other.x == node.x && other.y == node.y && other.z == node.z) {
				return i;
			}
		}
		return -1;
	}

	/** One route search made for the search benchmark: how it ended, its work and time, and the route it gave. */
	public record SearchBench(String status, int expanded, int stored, double millis, int sections, double length, double cost, double left) {
	}

	/**
	 * Route-search benchmark: the first search of a trip to goal from where the player stands, made as beginPlanning makes it
	 * (with no failures remembered), and run to its end on this thread. Nothing of the trip's is touched.
	 */
	public SearchBench benchmarkSearch(LocalPlayer player, BlockPos goal) {
		MovementProfile profile = config.legacyController ? MovementProfile.vanilla() : movement.updateProfile(player);
		WorldScanner benchScanner = new WorldScanner(player.level(), profile.height, !config.legacyController);
		BlockPos target = resolveGoal(benchScanner, goal);
		AStarPathfinder bench = new AStarPathfinder(benchScanner, config, profile, resolveStart(benchScanner, player), target,
			new Long2IntOpenHashMap(), new Long2IntOpenHashMap())
			.avoidingTakeoffs(new Long2IntOpenHashMap())
			.arrivingWith(player.getDeltaMovement().x, player.getDeltaMovement().z, player.onGround());
		AStarPathfinder.Status status;
		do {
			status = bench.step(WAITING_PLANNING_EXPANSIONS, 60_000_000_000L);
		} while (status == AStarPathfinder.Status.RUNNING);
		List<AStarPathfinder.Node> nodes = status == AStarPathfinder.Status.FOUND || status == AStarPathfinder.Status.PARTIAL ? bench.result() : List.of();
		AStarPathfinder.Node last = nodes.isEmpty() ? null : nodes.get(nodes.size() - 1);
		double left = last == null ? -1.0 : Math.sqrt(square(last.x - target.getX()) + square(last.z - target.getZ()));
		return new SearchBench(status.name(), bench.expandedNodes(), bench.storedNodes(), bench.computeMillis(), Math.max(0, nodes.size() - 1),
			nodeLength(nodes), last == null ? 0.0 : last.g, left);
	}

	private static double nodeDistance(AStarPathfinder.Node a, AStarPathfinder.Node b) {
		return Math.sqrt(square(a.x - b.x) + square(a.standY - b.standY) + square(a.z - b.z));
	}

	private static double nodeLength(List<AStarPathfinder.Node> nodes) {
		double length = 0.0;
		for (int i = 1; i < nodes.size(); i++) {
			length += nodeDistance(nodes.get(i - 1), nodes.get(i));
		}
		return length;
	}

	/** The part of the current route still ahead, so a joined route doesn't keep growing with everything already walked. */
	private List<AStarPathfinder.Node> nodesFromPlayer(LocalPlayer player) {
		List<AStarPathfinder.Node> nodes = path.rawNodes();
		int closest = 0;
		double best = Double.POSITIVE_INFINITY;
		// A route laid out by a module may cross itself (a loop): the node the player is at is the one near the route's start,
		// where they were when it was last joined, not a later pass through the same place, which would drop the loop between.
		double along = 0.0;
		for (int i = 0; i < nodes.size(); i++) {
			AStarPathfinder.Node node = nodes.get(i);
			if (legFromEnd && i > 0) {
				along += Math.hypot(node.x - nodes.get(i - 1).x, node.z - nodes.get(i - 1).z);
				// From how far along the route the player has got (the route nodes run a little longer than the smoothed line).
				if (along > LOOP_JOIN_BLOCKS + (projection == null ? 0.0 : 1.2 * projection.distance())) {
					break;
				}
			}
			// Height counts extra. At the top of a drop, the ledge below and one step on can be nearer in plain distance than the
			// node underfoot, and starting the joined route there skipped the way down and left the player stuck at the edge.
			double squared = square(node.x + 0.5 - player.getX()) + JOIN_HEIGHT_WEIGHT * square(node.standY - player.getY()) + square(node.z + 0.5 - player.getZ());
			if (squared < best) {
				best = squared;
				closest = i;
			}
		}
		return nodes.subList(closest, nodes.size());
	}

	/** A joined route has to begin at the player's own height when they're standing; a route beginning a ledge away can't be followed. */
	private boolean startsAtPlayer(LocalPlayer player, List<AStarPathfinder.Node> merged) {
		return !player.onGround() || merged.isEmpty() || Math.abs(merged.get(0).standY - player.getY()) <= JOIN_MAX_HEIGHT_GAP;
	}

	/**
	 * The plan just failed around here, so whatever comes next on the route gets marked as costly for the rest of the trip.
	 * Without this, the same impossible move would be planned again every time, forever.
	 */
	private void rememberFailedMoves() {
		if (path == null || projection == null || config.legacyController) {
			return;
		}
		// Fallen from the route, the failure is the move the fall began on. On Galatea a route climbed a vine and went off its
		// top a block across, where the player fell 14 blocks; marked where the fall was projected onto the route ahead, the
		// next six routes all climbed the same vine and fell off the same top.
		int segment = footingPath == path && footingSegment >= 0 ? Math.min(footingSegment, projection.segment()) : projection.segment();
		Vec3 position = path.point(Math.min(segment + 1, path.size() - 1));
		List<AStarPathfinder.Node> nodes = path.rawNodes();
		int closest = 0;
		double best = Double.POSITIVE_INFINITY;
		for (int i = 0; i < nodes.size(); i++) {
			AStarPathfinder.Node node = nodes.get(i);
			double squared = square(node.x + 0.5 - position.x) + square(node.standY - position.y) + square(node.z + 0.5 - position.z);
			if (squared < best) {
				best = squared;
				closest = i;
			}
		}
		// Counted, once for each failure: a move that fails again costs more again (AStarPathfinder.FAILED_MOVE_COST).
		LongSet area = new LongOpenHashSet();
		for (int i = closest; i < Math.min(nodes.size(), closest + FAILED_MOVE_NODES); i++) {
			AStarPathfinder.Node node = nodes.get(i);
			failedMoves.addTo(BlockPos.asLong(node.x, node.y, node.z), 1);
			// A jump that failed fails the same way a block to the side: marking only its own landing, the next route took the
			// same 3-block jump over lava in the Dwarven Mines one block over, failed it again, and so on until it gave up. So a
			// jump, drop, swim or climb may not land anywhere round there again; walking there is still priced as before.
			if (node.via != MoveType.WALK) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dy = -1; dy <= 1; dy++) {
						for (int dz = -1; dz <= 1; dz++) {
							area.add(BlockPos.asLong(node.x + dx, node.y + dy, node.z + dz));
						}
					}
				}
			}
		}
		// Two failed moves side by side share blocks of their areas: those count once for this failure, not twice.
		area.forEach((long key) -> failedJumpAreas.addTo(key, 1));
	}

	/**
	 * Held at an edge with nothing safe, the move refused is the jump or fall whose take-off the player stands at: the section
	 * they are on, or the next one when they stand at its start. Its take-off is marked, and the next route doesn't jump or
	 * fall from there again unless nothing else comes near. On Galatea a fall off a giant mushroom's cap into a pool 23 blocks
	 * down came down on leaves part way in every plan, and with only the landing marked, as every other way into that pool
	 * was too, the next 23 routes all went off the same spot.
	 */
	private void rememberRefusedTakeoff(LocalPlayer player) {
		if (path == null || projection == null || config.legacyController) {
			return;
		}
		for (int segment = projection.segment(); segment < Math.min(path.size() - 1, projection.segment() + 2); segment++) {
			Vec3 from = path.point(segment);
			Vec3 to = path.point(segment + 1);
			if (!AStarPathfinder.isTakeoff(path.segmentType(segment), from.y - to.y)
				|| square(from.x - player.getX()) + square(from.z - player.getZ()) > REFUSED_TAKEOFF_REACH_SQUARED) {
				continue;
			}
			List<AStarPathfinder.Node> nodes = path.rawNodes();
			AStarPathfinder.Node takeoff = null;
			double best = Double.POSITIVE_INFINITY;
			for (AStarPathfinder.Node node : nodes) {
				double squared = square(node.x + 0.5 - from.x) + square(node.standY - from.y) + square(node.z + 0.5 - from.z);
				if (squared < best) {
					best = squared;
					takeoff = node;
				}
			}
			if (takeoff != null) {
				failedTakeoffs.addTo(BlockPos.asLong(takeoff.x, takeoff.y, takeoff.z), 1);
			}
			return;
		}
	}

	private static double square(double value) {
		return value * value;
	}

	/** Checks the ground the player could reach in the next second or so has actually arrived from the server. */
	private boolean isWorldLoadedAhead(double speed) {
		double range = Math.max(WORLD_CHECK_MIN_BLOCKS, speed * WORLD_CHECK_TICKS);
		double from = projection.distance();
		for (double along = 0.0; along <= range; along += 8.0) {
			Vec3 point = path.pointAtDistance(from + along);
			if (!scanner.isLoaded(Mth.floor(point.x), Mth.floor(point.z))) {
				return false;
			}
		}
		return true;
	}

	private void tickSettling(LocalPlayer player) {
		double distance = distanceToEnd(player);
		double speed = lastTickDistance;
		if (config.legacyController && distance > SETTLE_RADIUS) {
			// Slid too far: go back rather than declare an arrival somewhere else.
			state = State.FOLLOWING;
			statusMessage = "Overshot, returning";
			return;
		}
		if (speed < SETTLED_SPEED && player.onGround() || speed < SETTLED_SPEED && player.isInWater()) {
			// Only once stopped, since turning back while still sliding is what makes a spin.
			if (!config.legacyController && !isSettleable(player)) {
				returnedToEnd = true;
				state = State.FOLLOWING;
				statusMessage = "Overshot, returning";
				markPassingStatus();
				return;
			}
			endError = distance;
			finish(State.ARRIVED, "Arrived in " + String.format("%.1f", arrivalTicks / 20.0) + "s", false);
			return;
		}
		movement.settle(player, path == null ? null : path.end());
	}

	private double distanceToEnd(LocalPlayer player) {
		Vec3 end = path.end();
		double dx = end.x - player.getX();
		double dz = end.z - player.getZ();
		return Math.sqrt(dx * dx + dz * dz);
	}

	private boolean isAtEnd(LocalPlayer player) {
		double distance = distanceToEnd(player);
		// Only once standing: falling past the destination's height beside a hole in Deep Caverns counted as arriving, and the
		// settle that followed, which only brakes on the ground, did nothing as the player dropped into the void.
		boolean level = Math.abs(path.end().y - player.getY()) < 1.25 && (player.onGround() || player.isInWater());
		// Stopped within a block of the destination, on its level, also counts. A wall or block edge can keep the player just
		// outside the tighter radius, and trying to squeeze closer only ends in giving up next to the goal.
		boolean stoppedBeside = path.isComplete() && distance < NEAR_ARRIVAL_RADIUS && player.onGround() && lastTickDistance < STOPPED_MOVE;
		// On W alone (the Sand Miner's endless loops) the route's end is often beside a part of the loop still to walk: near it
		// is not there until the route has been followed to it (s62: "Stopping at destination" with 45 blocks of loop left).
		if (com.pathwalker.movement.MovementOptimizer.forwardOnly && path.length() - projection.distance() > LOOP_END_LEFT) {
			return false;
		}
		return level && (distance < ARRIVAL_RADIUS || stoppedBeside);
	}

	/** Route left along it, in blocks, over which a W-only module's route has not reached its end, however near the end is. */
	private static final double LOOP_END_LEFT = 4.0;

	/** Close enough to the destination, on its level, for stopping here to count as having arrived. */
	private boolean isSettleable(LocalPlayer player) {
		return distanceToEnd(player) <= SETTLE_RADIUS && Math.abs(path.end().y - player.getY()) < 1.25 && (player.onGround() || player.isInWater());
	}

	/** Beyond the last point of the route rather than just wide of it, and not fallen somewhere below it. */
	private boolean isPastEnd(LocalPlayer player) {
		if (com.pathwalker.movement.MovementOptimizer.forwardOnly && path.length() - projection.distance() > LOOP_END_LEFT) {
			return false;
		}
		return projection.distance() >= path.length() - PAST_END_TOLERANCE && distanceToEnd(player) < PAST_END_RADIUS
			&& (player.isInWater() || player.getY() > path.end().y - 1.25);
	}

	/**
	 * exp/quality: no stop-and-search replans (PATHWALKER_NO_REPLAN=0 for the old). The user doesn't want them (2026-12-09):
	 * a replan stops the player while a new route is searched for ("Finding a route", up to 3.5 s standing) and then changes
	 * the way. With this on, whatever used to replan (stuck, off course, a missed jump, the progress monitor) takes the way on
	 * from where the player is out of the field the trip already explored (deriveFromField: no search, no stop), and where the
	 * way failed, the field is explored again round the failed places on its own thread while the player goes on; the way
	 * from the new field is taken when it is ready. Only a player the trip's field has no way for (off every field it built,
	 * or on a route found in parts, which has none round it) is planned for again: logged as replan-needed and counted.
	 * Q5's first try kept the same route there instead, and two of 22 long legs gave up (q2-long).
	 */
	static final boolean NO_REPLAN = !"0".equals(System.getenv("PATHWALKER_NO_REPLAN"));
	private int replansAvoided;
	private int replansNeeded;
	/** NO_REPLAN: a field being explored again round failed places; its way is taken when it is ready, whatever the route then. */
	private boolean rebuildPending;
	private int avoidStreak, avoidStreakTick;
	private double avoidStreakGoal;

	/** Q17: within this of the destination (and on its level) a failed move asks for no new way. */
	private static final double AT_GOAL_BLOCKS = 2.5;

	private static boolean mustPlanAgain(String reason) {
		return reason.startsWith("Movement changed") || reason.startsWith("Server moved") || reason.startsWith("Planning next leg")
			|| reason.startsWith("Replanning from here");
	}

	/** exp/quality (NO_REPLAN): the way on from here out of the trip's own field, without a new search and without stopping. */
	private void continueWithoutReplan(LocalPlayer player, String reason) {
		if (!player.onGround() && !player.isInWater() && !player.onClimbable()) {
			// Back here on landing (replanWhenLanded calls replan), where the field's way starts from the floor.
			replanWhenLanded = true;
			TripLog.event("replan-avoided", "reason", reason, "then", "on landing", "avoided", replansAvoided);
			return;
		}
		// On the ground now: what was put off until the landing is done here (beginPlanning used to clear it).
		replanWhenLanded = false;
		// The field's way failing again and again with no gain on the goal: a search is needed after all.
		double toGoal = goalDistance(player.position());
		// Q17: at the destination there is no way to find. A last jump that came down beside its aim but at the goal asked for
		// a way on, the field had none to give from its own goal, and that was a full replan one tick before the arrival
		// (q16-tours: both of the run's replans, Dwarven ramparts quarry to lava springs and upper mines to lava springs).
		if (toGoal < AT_GOAL_BLOCKS && Math.abs(player.getY() - destination.getY()) < 1.5) {
			discardRouteOnReplan = false;
			replansAvoided++;
			TripLog.event("replan-avoided", "reason", reason, "then", "at the destination", "toGoal", toGoal, "avoided", replansAvoided);
			return;
		}
		boolean waiting = rebuildPending && guidanceBuild != null && tripTicks - rebuildTick < REBUILD_WAIT_TICKS;
		if (waiting) {
			// The field's way can't have changed until the rebuild round the failed places is in: not counted.
			TripLog.event("replan-avoided-wait", "reason", reason, "rebuildTicks", tripTicks - rebuildTick);
		} else if (avoidStreak > 0 && tripTicks - avoidStreakTick < 100 && toGoal > avoidStreakGoal - 2.0) {
			avoidStreak++;
		} else {
			avoidStreak = 1;
			avoidStreakGoal = toGoal;
		}
		avoidStreakTick = tripTicks;
		if (avoidStreak > 3) {
			avoidStreak = 0;
			replansNeeded++;
			TripLog.event("replan-needed", "reason", reason, "why", "the field's way from here failed 3 times running", "needed", replansNeeded);
			replanNow(player, reason);
			return;
		}
		if (!deriveFromField(player, "instead of replanning: " + reason)) {
			replansNeeded++;
			TripLog.event("replan-needed", "reason", reason, "why", "the trip's field has no way from here", "needed", replansNeeded);
			replanNow(player, reason);
			return;
		}
		discardRouteOnReplan = false;
		replansAvoided++;
		recovery.resetForNewPath();
		statusMessage = "Following";
		boolean rebuilding = rebuildFieldAvoiding(player);
		TripLog.event("replan-avoided", "reason", reason, "then", "the field's way from here", "rebuilding", rebuilding, "avoided", replansAvoided);
	}

	/**
	 * NO_REPLAN: where the way failed (avoidAhead marked the explorer stale), the field is explored again round the failed
	 * places on the guidance thread while the player goes on; the field's completion takes its way (rebuildPending).
	 */
	private boolean rebuildFieldAvoiding(LocalPlayer player) {
		if (!EXPLORE || !explorerStale || guidanceBuild != null || path == null || !path.isComplete() || minecraft.level == null || plannedProfile == null
			|| explorerGoal == null) {
			return false;
		}
		MovementProfile profile = plannedProfile;
		double fall = safeFall();
		double maxFall = fall >= 5.0 ? fall - 1.0 : fall;
		WorldScanner fieldScanner = new WorldScanner(minecraft.level, profile.height, true);
		Vec3 at = player.position();
		Adapt a = adapt;
		guidanceBuilding = path;
		buildingOwner = ownerOf(path);
		rebuildPending = true;
		rebuildTick = tripTicks;
		FieldExplorer kept = explorer;
		if (kept != null && explorerProfile != null && !explorerProfile.differsSignificantly(profile) && !avoidAdded.isEmpty()) {
			// The explorer repaired round the places added, keeping everything else it learnt (a new one took seconds).
			it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap avoid = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap(avoidedPlaces);
			LongOpenHashSet added = new LongOpenHashSet(avoidAdded);
			avoidAdded.clear();
			explorerStale = false;
			if (a != null) {
				Vec3 goal = explorerGoal;
				int minY = minecraft.level.getMinY(), maxY = minecraft.level.getMaxY();
				a.make = () -> {
					FieldExplorer fresh = new FieldExplorer(fieldScanner, profile, goal, maxFall, minY, maxY);
					fresh.avoid(avoid);
					return fresh;
				};
			}
			TripLog.event("field-rebuild", "at", at, "avoided", avoidedPlaces.size(), "added", added.size(), "how", "repair");
			guidanceBuild = GUIDANCE_THREAD.submit(() -> {
				long t0 = System.nanoTime();
				int lost = kept.avoidMore(avoid, added);
				double ms = (System.nanoTime() - t0) / 1.0E6;
				// First answer only: the way from the player is final once its place is closed. Exploring on to the field's
				// usual slack past a way made longer by the avoided places took 1.5 s on q4-long galatea-long-06.
				GuidanceField built = explored(kept, a, at, null, true);
				buildNote = String.format(java.util.Locale.ROOT, "repaired round %d places (%d lost their ticks, %.1f ms); %s", added.size(), lost, ms, buildNote);
				return built;
			});
			return true;
		}
		FieldExplorer ex = explorerFor(explorerGoal, fieldScanner, profile, maxFall, minecraft.level.getMinY(), minecraft.level.getMaxY());
		TripLog.event("field-rebuild", "at", at, "avoided", avoidedPlaces.size(), "how", "new explorer");
		guidanceBuild = GUIDANCE_THREAD.submit(() -> explored(ex, a, at, null, false));
		return true;
	}

	private void replan(LocalPlayer player, String reason) {
		if (NO_REPLAN && path != null && !mustPlanAgain(reason)) {
			continueWithoutReplan(player, reason);
			return;
		}
		replanNow(player, reason);
	}

	private void replanNow(LocalPlayer player, String reason) {
		// Planning from mid-air would start at whatever is under the jump, so wait for the landing.
		if (!player.onGround() && !player.isInWater() && !player.onClimbable()) {
			replanWhenLanded = true;
			TripLog.event("replan-put-off", "reason", reason, "until", "landed");
			return;
		}
		replans++;
		TripLog.event("replan", "reason", reason, "discardRoute", discardRouteOnReplan, "onGround", player.onGround(), "inWater", player.isInWater(),
			"onClimbable", player.onClimbable());
		if (discardRouteOnReplan) {
			discardRouteOnReplan = false;
			path = null;
			projection = null;
		}
		beginPlanning(player);
		// F3: at the end of a partial route the player stands until the search ends, so it can have most of the tick, as a
		// first search has (200 places a tick took 249 ticks; f2-far6-long-rt, Galatea long 02).
		searchWhileStanding = "Planning next leg".equals(reason);
		statusMessage = reason;
	}

	private void finish(State end, String text, boolean important) {
		Adapt done = adapt;
		if (done != null) {
			drainAdaptLog();
			TripLog.event("adapt-summary", "failures", done.failures, "impossible", done.impossible, "runUp", done.runUp, "execution", done.execution, "prediction",
				done.prediction, "repeatsOnLink", done.repeatsOnLink, "unchanged", done.unchanged, "bans", done.bans.size(), "verifies", done.verifies, "verifyBans",
				done.verifyBans);
		}
		TripLog.event("finish", "state", end, "text", text, "replans", replans, "replansAvoided", replansAvoided, "replansNeeded", replansNeeded);
		if (end == State.FAILED && minecraft.player != null) {
			TripLog.anomaly("failed", minecraft.player.level(), minecraft.player.position(), "text", text);
		}
		TripLog.flushPending();
		if (flying && flight != null) {
			flying = false;
			flightInControl = false;
			flightTeleports += flight.teleports();
			flight.stop("Stopped");
		}
		if (flight != null && flight.audit().isOpen()) {
			flight.audit().end(end == State.ARRIVED ? "arrived" : end == State.FAILED ? "failed" : "stopped", text, minecraft.player);
		}
		state = end;
		statusMessage = text;
		cancelSearchRun();
		search = null;
		legSearch = null;
		loopStart = null;
		loopLeg = null;
		movement.release(minecraft.player, minecraft);
		message(text, important);
	}

	/** Problems go to chat so they can't be missed. Routine updates use the small overlay line. */
	private void message(String text, boolean important) {
		if (minecraft.player == null) {
			return;
		}
		if (important) {
			minecraft.player.sendSystemMessage(Component.literal(com.pathwalker.PathWalkerClient.TAG + text));
		} else if (announce) {
			minecraft.player.sendOverlayMessage(Component.literal(com.pathwalker.PathWalkerClient.TAG + text));
		}
	}

	/** Seconds left at recent speed, or at this player's top speed before any has been measured. Negative means unknown. */
	public double estimatedSecondsRemaining() {
		if (path == null || projection == null) {
			return -1.0;
		}
		double remaining = path.length() - projection.distance();
		if (!path.isComplete() && destination != null) {
			remaining = goalDistance(path.pointAtDistance(projection.distance()));
		}
		double perTick = recentSpeed > 0.05 ? recentSpeed : movement.profile() == null ? 0.28 : movement.profile().bestMovePerTick();
		return remaining / perTick / 20.0;
	}

	/** Called at the end of each client tick, after the player has moved. */
	public void onTickEnd() {
		movement.onTickEnd(minecraft.player);
		if (flight != null) {
			flight.walkerIs(isActive() && flightInControl ? "PILOT" : isActive() && holding ? "HOLD" : state.name());
		}
	}

	public State state() {
		return state;
	}

	public String statusMessage() {
		return statusMessage;
	}

	public BlockPos destination() {
		return destination;
	}

	/** Only showing a route (preview), being planned or drawn: no trip, nothing on the status HUD. */
	public boolean isShowingRouteOnly() {
		return previewOnly || state == State.PAUSED && routeShownOnly;
	}

	/** Whether the teleport pilot has the trip just now (the walker is standing aside). */
	public boolean pilotHasTrip() {
		return flying && flightInControl;
	}

	/** Teleports made so far on this trip, the current flight's included. */
	public int teleportsSoFar() {
		return flightTeleports + (flying && flight != null ? flight.teleports() : 0);
	}

	public FollowPath path() {
		return path;
	}

	public FollowPath.Projection projection() {
		return projection;
	}

	public MovementController movement() {
		return movement;
	}

	public RecoveryController recovery() {
		return recovery;
	}

	public PathWalkerConfig config() {
		return config;
	}

	public int tripTicks() {
		return tripTicks;
	}

	/** Ticks until first reaching the destination, not counting the final slide to a stop. */
	public int arrivalTicks() {
		return arrivalTicks < 0 ? tripTicks : arrivalTicks;
	}

	public int replans() {
		return replans;
	}

	public int collisions() {
		return collisions;
	}

	public int stops() {
		return stops;
	}

	public int profileChanges() {
		return profileChanges;
	}

	public int worldWaitTicks() {
		return totalWorldWaitTicks;
	}

	public double travelled() {
		return travelled;
	}

	public double maxSpeed() {
		return maxSpeed;
	}

	public double endError() {
		return endError;
	}

	/** Blocks per second covered last tick, measured from real position change. */
	public double measuredSpeed() {
		return lastTickDistance * 20.0;
	}

	/** Blocks per second averaged over the last second of real position change. */
	public double recentMeasuredSpeed() {
		return recentSpeed * 20.0;
	}

	/** Most nodes any one search held at once this trip, as a measure of planning memory. */
	public int peakSearchNodes() {
		return peakSearchNodes;
	}

	public double planMillis() {
		return planMillis;
	}

	/** Ticks from the start of the trip until the player had a route to follow. */
	public int startupTicks() {
		return startupTicks;
	}

	/** Ticks this trip the player didn't move, the wait for the first route included. */
	public int stillTicks() {
		return stillTicks;
	}

	/** Progressive optimisation this trip: windows accepted and rejected, time spent, and the longest single step. */
	public int optimiseAccepted() {
		return optimiseAccepted + (progressive == null ? 0 : progressive.accepted());
	}

	public int optimiseRejected() {
		return optimiseRejected + (progressive == null ? 0 : progressive.rejected());
	}

	public double optimiseMillis() {
		return optimiseNanos / 1.0E6;
	}

	public double optimiseSlowestMillis() {
		return optimiseSlowestNanos / 1.0E6;
	}
}
