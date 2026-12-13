package com.pathwalker.movement;

import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.MoveType;
import com.pathwalker.testing.TripLog;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/** Runs every tick, turning the current path into normal player inputs without stopping at waypoints. */
public final class MovementController {
	private static final double SHARP_TURN_DEGREES = 15.0;
	private static final double CORNER_OVERSHOOT = 0.5;
	private static final double LOOKAHEAD_TICKS = 8.0;
	private static final double MIN_LOOKAHEAD = 0.6;
	private static final double MIN_AIM_DISTANCE = 1.0;
	/** A route point at least this far below the one before ends the aim: beyond it the route is on another level. */
	private static final double AIM_DROP_BLOCKS = 2.0;
	private static final double MIN_AIM_STEP_BLOCKS = 0.25;
	private static final int MIN_AIM_STEPS = 16;
	private static final double CHORD_TOLERANCE = 0.45;
	private static final double CHORD_TOLERANCE_PER_SPEED = 0.6;
	private static final double PITCH_LOOK_MIN_BLOCKS = 5.0;
	private static final double PITCH_LOOK_TICKS = 14.0;
	private static final float PITCH_REST_DEGREES = 8.0F;
	private static final float PITCH_HOLD_DEGREES = 7.0F;
	private static final float PITCH_HIGHEST_DEGREES = -24.0F;
	private static final float PITCH_LOWEST_DEGREES = 40.0F;
	private static final float PITCH_CLIMB_UP_DEGREES = -30.0F;
	private static final float PITCH_CLIMB_DOWN_DEGREES = 30.0F;
	private static final double EYE_HEIGHT = 1.62;
	private static final double SWIM_EXIT_BLOCKS = 3.0;
	private static final float SWIM_EXIT_PITCH = -20.0F;
	private static final float SWIM_DIVE_PITCH = 25.0F;
	private static final float SWIM_MAX_PITCH = 25.0F;
	private static final float SWIM_PITCH_PER_BLOCK = 40.0F;
	private static final double SWIM_DEPTH_OFFSET = 0.1;
	private static final double WALL_PRESS_SPEED = 0.08;
	private static final int WALL_PRESS_JUMP_TICKS = 3;
	/**
	 * Whether the wall-press jump also fires while an E13/E16 trajectory plan drives (PATHWALKER_TRAJECTORY_PLAN_WALL_JUMP=1,
	 * as before E16i). A plan's search simulated its wall contact along with the rest, so the jump only breaks the plan: on
	 * Dwarven tour 01 a plan slid along a wall for 3 ticks on purpose, the jump threw the player 4 blocks up and 21 ticks
	 * into the air, and the plan was dropped. On exp/guidance it is E16i's rule only with field goals (FIELD_GOALS=1, or the
	 * guidance field, GUIDANCE=1): E13rl, the adopted walking, keeps the jump unless PLAN_WALL_JUMP=0.
	 */
	private static final boolean PLAN_WALL_JUMP = System.getenv("PATHWALKER_TRAJECTORY_PLAN_WALL_JUMP") != null
		? "1".equals(System.getenv("PATHWALKER_TRAJECTORY_PLAN_WALL_JUMP"))
		: !"1".equals(System.getenv("PATHWALKER_TRAJECTORY_FIELD_GOALS")) && !"1".equals(com.pathwalker.Switches.env("PATHWALKER_GUIDANCE"));
	private static final int WALL_STUCK_TICKS = 6;
	private static final int SPIN_WINDOW_TICKS = 20;
	private static final int TRACE_TICKS = 4000;
	/** Long enough for even a Speed VIII slide to die away. */
	private static final int SLIDE_CHECK_TICKS = 20;
	/** Sliding down a slab or a single step is fine; anything further is a drop the slide shouldn't take. */
	private static final double SLIDE_SAFE_DROP = 1.1;
	/**
	 * Below this speed along an axis, braking lets go instead of pushing back. Pushing back at a standstill reverses the player,
	 * and a decision flipping at a drop's edge then jerks them back and forth.
	 */
	private static final double BRAKE_DEADZONE = 0.06;
	/** Once there's nothing safe to do, keep still for a tick rather than deciding again at once. Longer holds read as hesitating at every drop. */
	private static final int HOLD_TICKS = 1;
	/** Slower than this on the ground beside a drop counts as stopped at the edge, once it lasts EDGE_STOP_MIN_TICKS. */
	private static final double EDGE_STOP_SPEED = 0.04;
	private static final int EDGE_STOP_MIN_TICKS = 3;
	private static final double EDGE_STOP_MOVING_SPEED = 0.1;
	private static final float SPIN_DEGREES = 200.0F;
	private static final int CENTRING_TICKS = 16;
	private static final double CENTRED_BLOCKS = 0.1;
	/** Wide enough that being a hair either side of the target doesn't flick between opposite keys. */
	private static final double CENTRING_DEADZONE = 0.08;
	private static final double CENTRING_PROGRESS = 0.03;
	private static final int CENTRING_STALL_TICKS = 4;
	private static final double CENTRING_OFF_ROUTE = 0.45;
	private static final double CENTRING_ROUTE_AHEAD = 0.2;
	/** Development switch (PATHWALKER_TAKEOFF_CENTRING=0 turns it off): centring next to a jump up goes to the jump's take-off. */
	private static final boolean TAKEOFF_CENTRING = !"0".equals(System.getenv("PATHWALKER_TAKEOFF_CENTRING"));
	/**
	 * Development switch (PATHWALKER_NO_WAY_ON=0 turns it off): on the ground, when even the best plan gets under
	 * NO_WAY_ON_GAIN blocks along the route over its whole horizon for NO_WAY_ON_TICKS ticks in a row, navigation plans again
	 * from here. Wedged beside a jump-up under a Deep Caverns overhang, every plan scored about nothing from the first tick,
	 * and the player pushed against the wall for 16 ticks until recovery's jump to get free was found futile.
	 */
	private static final boolean NO_WAY_ON = !"0".equals(System.getenv("PATHWALKER_NO_WAY_ON"));
	/**
	 * exp/quality: going down a climbable, a push that would run into something isn't made (PATHWALKER_QUALITY_WALK=0 for
	 * the old control). The game lifts a body on a climbable that runs into something at 0.2 a tick: the plain climb control
	 * pushed toward the next point beside or below it, and in a vine shaft a block wide every push went into a wall. On
	 * ng4-long's Galatea long-13 it rose and slid in turn for ten seconds (+0.118 and -0.225 a tick) and never got down.
	 */
	public static final boolean QUALITY_WALK = !"0".equals(System.getenv("PATHWALKER_QUALITY_WALK"));
	private static final double NO_WAY_ON_GAIN = 1.0;
	public static final int NO_WAY_ON_TICKS = 5;
	/** Near the end of the route there is no further to go, so a small gain means nothing there. */
	private static final double NO_WAY_ON_REMAINING = 4.0;
	private static final float REVERSAL_MIN_RATE = 1.5F;
	private static final float SNAP_RATE = 30.0F;
	private static final int RUN_UP_TICKS = 14;
	private static final int RUN_UP_SAFETY_TICKS = 8;
	private static final double CLIMB_HANDOVER_BLOCKS = 1.2;
	/** Rising faster than this, in blocks a tick, is a jump, not a climb: climbing goes up at 0.12 a tick (0.2 before drag). */
	private static final double CLIMB_TAKEOVER_MAX_RISE = 0.3;
	private static final double CLIMB_CENTER_TOLERANCE = 0.12;
	private static final double CLIMB_ARRIVED_SQUARED = 0.09;
	/** On the ground this near the end of a climb, with no more climbing after it, the climb is done (isClimbFinished). */
	private static final double CLIMB_FINISHED_SQUARED = 0.25;
	private static final double CLIMB_FINISHED_HEIGHT = 0.6;
	private static final double CLIMB_AIM_MIN_DISTANCE = 0.25;
	private static final int LONG_RANGE_TICKS = 10;
	private static final int VERY_LONG_RANGE_TICKS = 40;
	private static final double CORRECTION_MIN_BLOCKS = 1.0;
	private static final double IMPULSE_MIN_BLOCKS = 0.2;

	private final PathWalkerConfig config;
	private final MovementOptimizer optimizer;
	/** Experiment E13 (PATHWALKER_TRAJECTORY=1): a planned trajectory along the route, played while the player is on it. */
	private final TrajectoryPlanner trajectory = new TrajectoryPlanner();
	/**
	 * The movement planner's chosen plan, tick by tick, when it drove a tick with that plan's own controls (nothing after it,
	 * such as centring or a forced jump, changed them), and the tick it was planned on: E13's run-in where the ground ahead
	 * isn't plain walking (TrajectoryPlanner.MOVEMENT_RUN_IN).
	 */
	private List<Controls> movementPlan = List.of();
	private int movementPlanTick = Integer.MIN_VALUE;

	/**
	 * The route point of the last ledge top or drop foot that the trajectory plan played on the previous tick had passed, or
	 * -1 when no plan drove then: navigation's place on the route follows the plan past these (TrajectoryPlanner.passedPoint).
	 */
	/** Whether the player is following a trajectory plan for this route, as on the last tick it drove. */
	public boolean trajectoryFollowed(net.minecraft.client.player.LocalPlayer player, com.pathwalker.navigation.FollowPath path) {
		return TrajectoryPlanner.ENABLED && trajectory.following(player.tickCount - 1, path, player.getX(), player.getY(), player.getZ());
	}

	public int trajectoryPassedPoint(net.minecraft.client.player.LocalPlayer player, com.pathwalker.navigation.FollowPath path) {
		return TrajectoryPlanner.ENABLED ? trajectory.passedPoint(player.tickCount - 1, path, player.getX(), player.getY(), player.getZ()) : -1;
	}
	private boolean trajectoryDrove;
	private final PhysicsCalibrator calibrator = new PhysicsCalibrator();
	private final BotInput input = new BotInput();
	private final Deque<LongRangeSample> longRangeSamples = new ArrayDeque<>();
	private MovementProfile profile;
	private PhysicsSimulator.State lastStart;
	private PhysicsSimulator.State lastPrediction;
	private int noJumpDelay;
	private int forcedJumpTicks;
	private int runUpTicks;
	private int wallPressTicks;
	private int wallStuckTicks;
	private final float[] yawHistory = new float[SPIN_WINDOW_TICKS];
	private int spins;
	private int spinCooldown;
	private int headHits;
	private boolean wasHittingCeiling;
	private int futileJumpsSkipped;
	private int hazardTouches;
	private boolean wasInHazard;

	private record TraceTick(int tick, double x, double y, double z, double vx, double vy, double vz, float yaw, float rate, String keys, String plan, String mode,
		boolean onGround, boolean collision, boolean hazard, double wallGap, String route) {}

	/** How far round the body the trace looks for a wall (wallGap); a wall further away is written as this. */
	private static final double WALL_GAP_REACH = 1.5;
	/** Anything whose top is no higher than this above the feet is a step or a floor, not a wall. */
	private static final double WALL_ABOVE_FEET = 0.6;

	/**
	 * How far the player's body is from the nearest wall beside it, in blocks, up to WALL_GAP_REACH: for the trace, so how
	 * close routes take the player to walls can be measured ("not too close to a wall"). A wall is any block that stands above
	 * a step at the feet and starts below the head; floors, steps, slabs and ceilings aren't walls.
	 */
	private static double wallGap(LocalPlayer player) {
		net.minecraft.world.phys.AABB body = player.getBoundingBox();
		net.minecraft.world.level.Level level = player.level();
		double best = WALL_GAP_REACH;
		net.minecraft.core.BlockPos.MutableBlockPos pos = new net.minecraft.core.BlockPos.MutableBlockPos();
		int y0 = Mth.floor(body.minY + 0.01);
		int y1 = Mth.floor(body.maxY - 0.01);
		for (int x = Mth.floor(body.minX - WALL_GAP_REACH); x <= Mth.floor(body.maxX + WALL_GAP_REACH); x++) {
			for (int z = Mth.floor(body.minZ - WALL_GAP_REACH); z <= Mth.floor(body.maxZ + WALL_GAP_REACH); z++) {
				for (int y = y0; y <= y1; y++) {
					pos.set(x, y, z);
					net.minecraft.world.phys.shapes.VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
					if (shape.isEmpty()) {
						continue;
					}
					for (net.minecraft.world.phys.AABB part : shape.toAabbs()) {
						net.minecraft.world.phys.AABB block = part.move(x, y, z);
						if (block.maxY <= body.minY + WALL_ABOVE_FEET || block.minY >= body.maxY) {
							continue;
						}
						double dx = Math.max(0.0, Math.max(block.minX - body.maxX, body.minX - block.maxX));
						double dz = Math.max(0.0, Math.max(block.minZ - body.maxZ, body.minZ - block.maxZ));
						best = Math.min(best, Math.sqrt(dx * dx + dz * dz));
					}
				}
			}
		}
		return best;
	}

	/**
	 * Development aid: PATHWALKER_PLAN_DUMP=from-to logs every candidate the movement planner tried on those trace ticks of
	 * each trip, with its score or the safety check that ruled it out. Null when the variable isn't set or doesn't parse.
	 */
	private static final int[] PLAN_DUMP = planDumpRange(System.getenv("PATHWALKER_PLAN_DUMP"));

	private static int[] planDumpRange(String range) {
		if (range == null || range.isBlank()) {
			return null;
		}
		try {
			String[] parts = range.trim().split("-");
			int from = Integer.parseInt(parts[0].trim());
			return new int[] {from, parts.length > 1 ? Integer.parseInt(parts[1].trim()) : from};
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** The last thirty seconds of ticks, for writing out when a run fails. */
	private final TraceTick[] trace = new TraceTick[TRACE_TICKS];
	private final List<Integer> spinTicks = new java.util.ArrayList<>();
	private static final int SPIN_TRACE_BEFORE = 60;
	private static final int SPIN_TRACE_AFTER = 20;
	private int traceNext;
	/** predict.log's lines, in step with trace (same slots): filled only on test runs that keep a trip log. */
	private final String[] predictionTrace = new String[TRACE_TICKS];
	private String traceRoute = "";
	private int centringTicks;
	private Vec3 centringTarget;
	private double centringBest;
	private int centringStalled;
	private int holdTicks;
	private boolean warm;
	private int nothingSafeTicks;
	private int noWayOnTicks;
	private double lastGain = Double.NaN;
	private boolean hasMoved;
	private int edgeStopRun;
	private int edgeStopTicks;
	private int edgeStops;
	private List<Vec3> predictedTrajectory = List.of();
	private Vec3 visualLanding;
	private List<Vec3> landingTrajectory = List.of();
	private String activePlan = "-";
	private String mode = "Idle";
	private int candidatesEvaluated;
	private boolean autoJumpWasOn;
	private boolean engaged;
	private boolean correctionPending;
	private float yawRate;
	private float pitchRate;
	private float pitchTarget = PITCH_REST_DEGREES;
	/** A pitch a caller holds the view at while walking (the Sand Miner looks at the ground ahead); NaN when none. */
	private float heldPitch = Float.NaN;

	/** Holds the view this far down (degrees) on level ground, until given NaN. Climbing and swimming keep their own. */
	public void holdPitch(float degrees) {
		heldPitch = degrees;
	}
	/** The key direction held last tick, as MovementOptimizer.chooseKeys numbers them. */
	private int strafe;
	private float previousYaw;
	private float previousPitch;
	private boolean interpolateThisTick;

	private double predictionErrorSum;
	private double predictionErrorMax;
	private int predictionErrorSamples;
	private double lastPredictionError;
	/** How far the last server correction moved the player from where it was predicted to be, in blocks. */
	private double lastCorrectionBlocks;
	private double longRangeErrorSum;
	private int longRangeSamplesTaken;
	private double veryLongRangeErrorSum;
	private int veryLongRangeSamplesTaken;
	private com.pathwalker.testing.PositionAudit audit;
	private double landingErrorSum;
	private int landingSamples;
	private double planNanos;
	private int planSamples;
	private int serverCorrections;
	private int impulses;
	private int smoothnessTicks;
	private int steeringReversals;
	private int cameraSnaps;
	private int keyTransitions;
	private int jumpTransitions;
	private double yawChangeSum;
	private double peakYawRate;
	private float lastYawRate;
	private float lastSignificantRate;
	private Controls lastKeys;
	private Vec3 pendingLanding;
	private boolean wasOnGround = true;

	private record LongRangeSample(PhysicsSimulator.State start, Controls controls) {}

	public MovementController(PathWalkerConfig config) {
		this.config = config;
		this.optimizer = new MovementOptimizer(config);
	}

	public void engage(LocalPlayer player, Minecraft minecraft) {
		if (player.input != input) {
			player.input = input;
		}
		if (!engaged) {
			engaged = true;
			autoJumpWasOn = minecraft.options.autoJump().get();
			// Auto-jump would fire jumps the bot didn't choose, so turn it off for the trip.
			minecraft.options.autoJump().set(false);
			if (player.getAbilities().flying) {
				player.getAbilities().flying = false;
				player.onUpdateAbilities();
			}
		}
	}

	public void release(LocalPlayer player, Minecraft minecraft) {
		if (player != null && player.input == input) {
			ClientInput keyboard = new KeyboardInput(minecraft.options);
			player.input = keyboard;
		}
		if (engaged) {
			minecraft.options.autoJump().set(autoJumpWasOn);
		}
		engaged = false;
		lastPrediction = null;
		lastStart = null;
		predictedTrajectory = List.of();
		activePlan = "-";
		mode = "Idle";
		forcedJumpTicks = 0;
		runUpTicks = 0;
		noJumpDelay = 0;
		yawRate = 0.0F;
		pitchRate = 0.0F;
		strafe = 0;
		interpolateThisTick = false;
		longRangeSamples.clear();
		pendingLanding = null;
	}

	/**
	 * Puts every piece of learned or carried-over movement state back to where a fresh game starts, for benchmark runs only.
	 * Ordinary play keeps its calibration from trip to trip, which is the point of learning it; but a benchmark that inherits
	 * it measures the previous route too, and Hub's downhill took 32.25s with 3 spins after another route against 26.55s
	 * and none on its own.
	 */
	public void resetForBenchmark() {
		calibrator.reset();
		calibrator.resetStats();
		optimizer.reset();
		trajectory.reset();
		profile = null;
		yawRate = 0.0F;
		pitchRate = 0.0F;
		lastYawRate = 0.0F;
		lastSignificantRate = 0.0F;
		strafe = 0;
		noJumpDelay = 0;
		forcedJumpTicks = 0;
		runUpTicks = 0;
		wallPressTicks = 0;
		wallStuckTicks = 0;
		centringTicks = 0;
		centringTarget = null;
		centringStalled = 0;
		holdTicks = 0;
		nothingSafeTicks = 0;
		noWayOnTicks = 0;
		correctionPending = false;
		lastPrediction = null;
		lastStart = null;
		longRangeSamples.clear();
		pendingLanding = null;
		predictedTrajectory = List.of();
	}

	/**
	 * For a replay (testing/Replay): carries on with the plan the trace had just chosen, held for that many ticks, and with the
	 * camera turning as it was. Whether the planner knew the plan by that name.
	 */
	public boolean resumeFrom(String planLabel, int committedTicks, float turnRate) {
		yawRate = turnRate;
		lastYawRate = turnRate;
		return optimizer.resume(planLabel, committedTicks);
	}

	/** Whether the planner has been warmed up this session. */
	public boolean isWarm() {
		return warm;
	}

	/**
	 * Runs the movement planner on a short straight test path ahead of the player and throws the results away, so the JVM has
	 * compiled the planning code before the first real tick. Cold, the first plans took up to 96 ms against a 12 ms budget,
	 * and the candidates the budget cut were different ones from run to run. Stops after maxPlans or maxMillis, whichever
	 * comes first, and leaves no state behind. Returns how many plans it ran.
	 */
	public int warmUp(LocalPlayer player, int maxPlans, long maxMillis) {
		int plans = warmUpPlans(player, maxPlans, System.nanoTime() + maxMillis * 1_000_000L);
		warm = true;
		optimizer.resetBudgetStats();
		trajectory.resetStats();
		return plans;
	}

	/**
	 * The same a plan at a time, for a tick when the planner isn't otherwise needed (the walker waiting for its route): warm
	 * once totalPlans have run or they have taken totalMillis. Done all at once it held the game for 300 ms as a trip began.
	 */
	public void warmUpStep(LocalPlayer player, int totalPlans, long totalMillis) {
		if (warm) {
			return;
		}
		long before = System.nanoTime();
		warmedPlans += warmUpPlans(player, 1, Long.MAX_VALUE);
		warmedNanos += System.nanoTime() - before;
		warm = warmedPlans >= totalPlans || warmedNanos >= totalMillis * 1_000_000L;
	}

	private int warmedPlans;
	private long warmedNanos;

	private int warmUpPlans(LocalPlayer player, int maxPlans, long stopAt) {
		if (profile == null) {
			updateProfile(player);
		}
		PhysicsSimulator simulator = new PhysicsSimulator(player, profile, calibrator);
		PhysicsSimulator.State current = simulator.capture(player, noJumpDelay);
		Vec3 at = player.position();
		float yaw = player.getYRot();
		double dx = -Mth.sin(yaw * Mth.DEG_TO_RAD);
		double dz = Mth.cos(yaw * Mth.DEG_TO_RAD);
		FollowPath path = new FollowPath(List.of(at, at.add(dx * 6.0, 0.0, dz * 6.0), at.add(dx * 12.0, 0.0, dz * 12.0)),
			List.of(MoveType.WALK, MoveType.WALK), List.of(), true);
		int plans = 0;
		while (plans < maxPlans && System.nanoTime() < stopAt) {
			optimizer.plan(simulator, profile, current, 0.0, yaw, 0.0F, 0, path, 0, player.level());
			plans++;
		}
		optimizer.reset();
		trajectory.reset();
		predictedTrajectory = List.of();
		return plans;
	}

	/** The calibrator's state, logged at the start of each benchmark run so a result can be traced to what it started from. */
	public String calibrationSummary() {
		return String.format("ground x%.4f air x%.4f, %d updates", calibrator.groundScale(), calibrator.airScale(), calibrator.updates());
	}

	/** The movement planner's time-budget figures for this trip. */
	public String planBudgetSummary() {
		return TrajectoryPlanner.ENABLED ? optimizer.budgetSummary() + "; " + trajectory.summary() : optimizer.budgetSummary();
	}

	public void resetStats() {
		optimizer.resetBudgetStats();
		trajectory.resetStats();
		predictionErrorSum = 0.0;
		predictionErrorMax = 0.0;
		predictionErrorSamples = 0;
		lastPredictionError = 0.0;
		longRangeErrorSum = 0.0;
		longRangeSamplesTaken = 0;
		landingErrorSum = 0.0;
		landingSamples = 0;
		planNanos = 0.0;
		planSamples = 0;
		serverCorrections = 0;
		resetTripWatch();
		impulses = 0;
		smoothnessTicks = 0;
		steeringReversals = 0;
		cameraSnaps = 0;
		keyTransitions = 0;
		jumpTransitions = 0;
		yawChangeSum = 0.0;
		peakYawRate = 0.0;
		spins = 0;
		spinCooldown = 0;
		spinTicks.clear();
		java.util.Arrays.fill(trace, null);
		java.util.Arrays.fill(predictionTrace, null);
		traceNext = 0;
		headHits = 0;
		wasHittingCeiling = false;
		futileJumpsSkipped = 0;
		hazardTouches = 0;
		wasInHazard = false;
		holdTicks = 0;
		nothingSafeTicks = 0;
		noWayOnTicks = 0;
		hasMoved = false;
		edgeStopRun = 0;
		edgeStopTicks = 0;
		edgeStops = 0;
		java.util.Arrays.fill(trace, null);
		java.util.Arrays.fill(predictionTrace, null);
		traceNext = 0;
		lastYawRate = 0.0F;
		lastSignificantRate = 0.0F;
		lastKeys = null;
		wallPressTicks = 0;
		wallStuckTicks = 0;
		centringTicks = 0;
		forcedJumpFutile = false;
		optimizer.reset();
		trajectory.reset();
		calibrator.resetStats();
		calibrator.reset();
	}

	public void forceJump(int ticks) {
		forcedJumpTicks = ticks;
	}

	/** Set when a forced jump was dropped because it couldn't get anywhere; read and cleared by takeForcedJumpFutile. */
	private boolean forcedJumpFutile;

	/**
	 * Whether a jump forced to get free (recovery's "Stuck, trying to get free") was dropped since the last call because the
	 * simulator found it couldn't get anywhere: a ceiling over it, a wall too high. Then the way out is a new route, at once.
	 */
	public boolean takeForcedJumpFutile() {
		boolean was = forcedJumpFutile;
		forcedJumpFutile = false;
		return was;
	}

	/** Backs away from a gap the bot stopped at, because a long jump can't be made from a standing start. */
	/** exp/quality: backing up for a run-up (the progress monitor doesn't judge the way meanwhile). */
	public boolean runningUp() {
		return runUpTicks > 0;
	}

	public void startRunUp() {
		runUpTicks = RUN_UP_TICKS;
	}

	/** Reads the player's capabilities for this tick. Returns the new profile. */
	public MovementProfile updateProfile(LocalPlayer player) {
		profile = MovementProfile.of(player, config.modelBias);
		return profile;
	}

	/** A simulator of its own, for a search on another thread. */
	public PhysicsSimulator newSimulator(LocalPlayer player) {
		if (profile == null) {
			updateProfile(player);
		}
		return new PhysicsSimulator(player, profile, calibrator);
	}

	public MovementProfile profile() {
		return profile;
	}

	/** Called once a change in capabilities has been acted on, because old corrections no longer apply. */
	public void onProfileChanged() {
		calibrator.reset();
	}

	/**
	 * Compares where the player is with where the last tick said they'd be. A jump far beyond anything movement could
	 * cause means the server moved them. Clean ticks feed the calibrator.
	 */
	public void observe(LocalPlayer player) {
		trackLanding(player);
		if (lastPrediction == null || lastStart == null) {
			return;
		}
		double dx = lastPrediction.x - player.getX();
		double dy = lastPrediction.y - player.getY();
		double dz = lastPrediction.z - player.getZ();
		lastPredictionError = Math.sqrt(dx * dx + dy * dy + dz * dz);

		double predictedMove = Math.sqrt(square(lastPrediction.x - lastStart.x) + square(lastPrediction.y - lastStart.y) + square(lastPrediction.z - lastStart.z));
		if (lastPredictionError > Math.max(CORRECTION_MIN_BLOCKS, predictedMove * 2.0 + 0.5)) {
			serverCorrections++;
			TripLog.event("correction", "error", lastPredictionError, "predictedMove", predictedMove);
			lastCorrectionBlocks = lastPredictionError;
			correctionPending = true;
			lastPrediction = null;
			lastStart = null;
			longRangeSamples.clear();
			pendingLanding = null;
			return;
		}
		if (lastPredictionError > IMPULSE_MIN_BLOCKS) {
			impulses++;
		}
		predictionErrorSum += lastPredictionError;
		predictionErrorMax = Math.max(predictionErrorMax, lastPredictionError);
		predictionErrorSamples++;

		boolean cleanTick = lastPrediction.accelClean && !player.horizontalCollision && !player.isInWater() && !player.onClimbable();
		if (cleanTick && lastPredictionError < IMPULSE_MIN_BLOCKS) {
			calibrator.observe(lastPrediction.accelOnGround, lastPrediction.accelX, lastPrediction.accelZ, player.getX() - lastPrediction.x, player.getZ() - lastPrediction.z);
		}
	}

	/** Lands a pending landing prediction, measuring how close it came. */
	private void trackLanding(LocalPlayer player) {
		boolean onGround = player.onGround();
		if (onGround && !wasOnGround && pendingLanding != null) {
			double dx = pendingLanding.x - player.getX();
			double dz = pendingLanding.z - player.getZ();
			landingErrorSum += Math.sqrt(dx * dx + dz * dz);
			landingSamples++;
			pendingLanding = null;
		}
		wasOnGround = onGround;
	}

	public boolean consumeCorrection() {
		boolean pending = correctionPending;
		correctionPending = false;
		return pending;
	}

	/** Coasts without steering, used while a first path is still being computed or the world is loading. */
	public void idle(LocalPlayer player, String reason) {
		// Waiting underwater would drown the player, so stay at the surface.
		boolean floating = isExpert() && player.isInWater();
		Controls controls = floating ? new Controls(player.getYRot(), false, false, false, false, true, false) : Controls.idle(player.getYRot());
		if (isExpert() && !floating && wouldSlideIntoDanger(player)) {
			controls = brakingControls(player, true);
			reason = reason + ", braking before an edge";
		}
		input.set(controls);
		yawRate = 0.0F;
		strafe = 0;
		mode = reason;
		lastPrediction = null;
		lastStart = null;
		appendTrace(player, controls, 0.0F, com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(player.level(), player.getX(), player.getY(), player.getZ()));
	}

	/**
	 * Letting go of the keys leaves momentum to carry the player on, and at Speed VIII that's several blocks: enough to slide
	 * off an island's edge into the void while stopping at a destination. So the slide is simulated first.
	 */
	private boolean wouldSlideIntoDanger(LocalPlayer player) {
		if (profile == null) {
			updateProfile(player);
		}
		PhysicsSimulator simulator = new PhysicsSimulator(player, profile, calibrator);
		PhysicsSimulator.State s = simulator.capture(player, noJumpDelay);
		double startY = s.y;
		Controls letGo = Controls.idle(player.getYRot());
		for (int tick = 0; tick < SLIDE_CHECK_TICKS; tick++) {
			simulator.step(s, letGo);
			if (s.y < startY - SLIDE_SAFE_DROP || com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(player.level(), s.x, s.y, s.z)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * R11, PATHWALKER_BRAKE_NO_OVERSHOOT (on; 0 off): braking presses no key against a speed the key would more than
	 * reverse. f-fresh-rt, Dwarven Mines seeds 8086 and 313131, king to ramparts quarry: a jump came down on the last
	 * 0.12 of a block over a 27-block fall; the hold ("nothing safe") braked 0.09 blocks a tick of drift with a whole
	 * tick of the opposite key, which with a God Potion is 0.34 blocks a tick the other way, back and forth, and on
	 * the third tick the body was off the block: "fell from a high place", both seeds.
	 */
	private static final boolean BRAKE_NO_OVERSHOOT = !"0".equals(System.getenv("PATHWALKER_BRAKE_NO_OVERSHOOT"));
	/** Blocks a tick one tick of a movement key adds on ordinary ground, for each unit of the movement speed attribute (0.216 / 0.546^3). */
	private static final double GROUND_ACCEL_PER_SPEED = 1.327;

	/** Movement keys pressed against the player's own momentum, the quickest way to stop that the game allows. */
	private static Controls brakingControls(LocalPlayer player, boolean mustStop) {
		float yaw = player.getYRot();
		double sin = Mth.sin(yaw * Mth.DEG_TO_RAD);
		double cos = Mth.cos(yaw * Mth.DEG_TO_RAD);
		var motion = player.getDeltaMovement();
		double ahead = motion.z * cos - motion.x * sin;
		double leftward = motion.x * cos + motion.z * sin;
		double dead = BRAKE_DEADZONE;
		// mustStop: letting go slides somewhere unsafe, so the key is pressed whatever it overshoots by.
		if (BRAKE_NO_OVERSHOOT && player.onGround() && !mustStop) {
			// One tick of a key adds the ground acceleration whole: against less than half of it, the key leaves the body
			// faster the other way than letting go leaves it this way.
			dead = Math.max(dead, 0.5 * player.getSpeed() * GROUND_ACCEL_PER_SPEED);
		}
		return new Controls(yaw, ahead < -dead, ahead > dead, leftward < -dead, leftward > dead, false, false);
	}

	/** Holds the movement keys back and lets friction stop the player, for settling at the destination. */
	public void settle(LocalPlayer player) {
		idle(player, "Stopping");
	}

	/** How long the keys of a stop may be held before letting go, in ticks (0: let go now). */
	private static final int[] ARRIVE_HOLDS = {1, 2, 4, 8};
	/** How far a stop is simulated, landing and sliding included. */
	private static final int ARRIVE_TICKS = 30;

	/**
	 * Stops at the destination end: of letting go now or pressing one of the eight directions for a few ticks and then
	 * letting go, the one whose simulated landing and slide come to rest nearest the destination, on its level and touching no
	 * hazard. Letting go, or pressing against the motion, left where the player came to rest to chance. In Deep Caverns, beside
	 * holes at two destinations, a mid-air drift (northeast to southwest) and a brake that overshot back and forth at Speed
	 * VIII (northwest to southeast) each ended in the void; the baseline's drift fell into the same hole and needed a replan.
	 */
	public void settle(LocalPlayer player, Vec3 end) {
		if (!isExpert() || player.isInWater() || end == null) {
			settle(player);
			return;
		}
		if (profile == null) {
			updateProfile(player);
		}
		PhysicsSimulator simulator = new PhysicsSimulator(player, profile, calibrator);
		PhysicsSimulator.State start = simulator.capture(player, noJumpDelay);
		float yaw = player.getYRot();
		Controls best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		for (int keys = 0; keys <= 8; keys++) {
			Controls press = arrivalKeys(yaw, keys);
			for (int hold : keys == 0 ? new int[] {0} : ARRIVE_HOLDS) {
				double score = arrivalScore(simulator, start, press, hold, end, player.level());
				if (score < bestScore) {
					bestScore = score;
					best = press;
				}
			}
		}
		if (best == null) {
			// Nowhere safe to come to rest by these: the old stop, braking if letting go slides into danger.
			idle(player, "Stopping, nowhere safe found");
			return;
		}
		input.set(best);
		yawRate = 0.0F;
		strafe = 0;
		mode = best.forward() || best.back() || best.left() || best.right() ? "Stopping, steering to the destination" : "Stopping";
		lastPrediction = null;
		lastStart = null;
		appendTrace(player, best, 0.0F, com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(player.level(), player.getX(), player.getY(), player.getZ()));
	}

	/** 0: no keys; 1 to 8: forward, then on round clockwise (forward-right, right, ...) to forward-left. Never sprinting. */
	private static Controls arrivalKeys(float yaw, int keys) {
		boolean forward = keys == 1 || keys == 2 || keys == 8;
		boolean right = keys == 2 || keys == 3 || keys == 4;
		boolean back = keys == 4 || keys == 5 || keys == 6;
		boolean left = keys == 6 || keys == 7 || keys == 8;
		return new Controls(yaw, forward, back, left, right, false, false);
	}

	/**
	 * How far from end the player comes to rest pressing these keys for hold ticks and then letting go, or infinity if it
	 * touches a hazard, drops below the destination's level, or doesn't come down on that level.
	 */
	private static double arrivalScore(PhysicsSimulator simulator, PhysicsSimulator.State start, Controls press, int hold, Vec3 end,
		net.minecraft.world.level.Level level) {
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(start);
		Controls letGo = Controls.idle(press.yaw());
		int ticks = ARRIVE_TICKS;
		for (int tick = 0; tick < ARRIVE_TICKS; tick++) {
			simulator.step(s, tick < hold ? press : letGo);
			if (s.y < end.y - SLIDE_SAFE_DROP || com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(level, s.x, s.y, s.z)) {
				return Double.POSITIVE_INFINITY;
			}
			if (tick >= hold && s.onGround && s.vx * s.vx + s.vz * s.vz < 1.0E-4) {
				ticks = tick + 1;
				break;
			}
		}
		if (!s.onGround || Math.abs(s.y - end.y) >= 1.25) {
			return Double.POSITIVE_INFINITY;
		}
		return Math.hypot(s.x - end.x, s.z - end.z) + 0.01 * ticks;
	}

	public void follow(LocalPlayer player, FollowPath path, FollowPath.Projection projection) {
		if (profile == null) {
			updateProfile(player);
		}
		PhysicsSimulator simulator = new PhysicsSimulator(player, profile, calibrator);
		PhysicsSimulator.State current = simulator.capture(player, noJumpDelay);
		checkLongRange(simulator, player, current);

		MoveType type = path.segmentType(projection.segment());
		boolean climbAhead = projection.segment() + 1 < path.size() - 1
			&& path.segmentType(projection.segment() + 1) == MoveType.CLIMB
			&& path.distanceAtPoint(projection.segment() + 1) - projection.distance() < CLIMB_HANDOVER_BLOCKS + Math.sqrt(current.vx * current.vx + current.vz * current.vz) * 3.0;
		// On a vine in mid-air is climbing, unless the player is rising faster than any climb: that is a jump passing through
		// the vine's block, and the climbing control would hold jump, which on a vine cuts the rise to 0.2 a tick. On Galatea's
		// west hill a Jump Boost jump up a three-block wall drifted into a vine's column a tick after the take-off and became
		// a climb at 0.12 a tick, up a vine that ends under the ledge.
		boolean caughtOnVine = current.climbing && !player.onGround() && current.vy <= CLIMB_TAKEOVER_MAX_RISE;
		boolean climbing = !config.legacyController
			&& (type == MoveType.CLIMB && !isClimbFinished(player, current, path, projection) || climbAhead || caughtOnVine);
		Controls controls = null;
		boolean braking = false;
		// A trajectory plan drives this tick (see PLAN_WALL_JUMP).
		boolean planDrives = false;
		MovementOptimizer.Plan plan = null;
		updatePitchTarget(current, path, projection, climbing);
		int traceSegment = projection.segment();
		Vec3 segFrom = path.point(traceSegment);
		Vec3 segTo = path.point(Math.min(traceSegment + 1, path.size() - 1));
		traceRoute = String.format("seg %d/%d %s floor %.1f lat %.2f along %.1f/%.1f (%.1f %.1f %.1f -> %.1f %.1f %.1f)", traceSegment, path.size(), path.segmentType(traceSegment),
			path.floorNear(traceSegment), projection.lateral(), projection.distance(), path.length(), segFrom.x, segFrom.y, segFrom.z, segTo.x, segTo.y, segTo.z);
		// Q8: the guidance field's ticks to the destination from here, where there is one: progress off the route's line too.
		double fieldTicks = TrajectoryPlanner.guideTicks(current.x, current.y, current.z);
		if (!Double.isNaN(fieldTicks)) {
			traceRoute += String.format(java.util.Locale.ROOT, " field %.1f", fieldTicks);
		}
		if (runUpTicks > 0) {
			float facing = steerYaw(player, pursuitYaw(current.x, current.z, 0.0, 0.0, path, projection), 0.0);
			Controls backing = new Controls(facing, false, true, false, false, false, false);
			if (isSafeToBackUp(simulator, current, backing)) {
				runUpTicks--;
				controls = backing;
				predictedTrajectory = List.of();
				activePlan = "run-up";
				candidatesEvaluated = 0;
			} else {
				// Nothing behind to back onto: settle for whatever run-up there has been.
				runUpTicks = 0;
			}
		}
		if (controls != null) {
			// Backing up, handled above.
		} else if (isExpert() && current.inWater && !climbing) {
			controls = swim(player, current, path, projection);
			predictedTrajectory = List.of();
			activePlan = current.swimming ? "sprint swim" : "swim";
			candidatesEvaluated = 0;
		} else if (climbing) {
			controls = climb(player, current, path, projection);
			if (QUALITY_WALK) {
				controls = noLiftGoingDown(player, simulator, current, path, projection, controls);
			}
			predictedTrajectory = List.of();
			activePlan = "climb";
			candidatesEvaluated = 0;
		} else if (TrajectoryPlanner.ENABLED && isExpert() && !current.inWater && (controls = nextTrajectoryTick(player, simulator, current, path, projection)) != null) {
			predictedTrajectory = trajectory.predicted(player.tickCount);
			activePlan = trajectory.label();
			candidatesEvaluated = 0;
			trajectoryDrove = true;
			planDrives = true;
		} else if (config.useMpc && !current.inWater) {
			if (trajectoryDrove) {
				// Back from a planned trajectory: what the movement planner carried over is from before it.
				optimizer.reset();
				trajectoryDrove = false;
			}
			long before = System.nanoTime();
			// The same number the trace gives this tick's line (checked against a trace: the plan dumped as N is trace tick N).
			int traceTick = smoothnessTicks;
			boolean logDump = PLAN_DUMP != null && traceTick >= PLAN_DUMP[0] && traceTick <= PLAN_DUMP[1];
			List<String> dumped = logDump || TripLog.wantsDecisions() ? new java.util.ArrayList<>() : null;
			optimizer.setDump(dumped);
			plan = optimizer.plan(simulator, profile, current, player.fallDistance, player.getYRot(), yawRate, strafe, path, projection.segment(), player.level());
			optimizer.setDump(null);
			String chosen = dumped == null ? null : plan == null ? "nothing (" + optimizer.unsafeSummary() + ")" : plan.label() + String.format(" %.2f", plan.score());
			if (logDump) {
				com.pathwalker.PathWalkerClient.LOGGER.info("[plan dump] tick {} at ({} {} {}) v ({} {} {}) yaw {} {} seg {} {}: chose {}", traceTick,
					String.format("%.2f", current.x), String.format("%.2f", current.y), String.format("%.2f", current.z),
					String.format("%.3f", current.vx), String.format("%.3f", current.vy), String.format("%.3f", current.vz),
					String.format("%.1f", player.getYRot()), current.onGround ? "on ground" : "in air", projection.segment(), path.segmentType(projection.segment()),
					chosen);
				for (String line : dumped) {
					com.pathwalker.PathWalkerClient.LOGGER.info("[plan dump]   {}", line);
				}
			}
			if (dumped != null) {
				TripLog.decision(traceTick, String.format("at (%.2f %.2f %.2f) v (%.3f %.3f %.3f) %s seg %d %s: %s", current.x, current.y, current.z,
					current.vx, current.vy, current.vz, current.onGround ? "on ground" : "in air", projection.segment(), path.segmentType(projection.segment()), chosen), dumped);
			}
			planNanos += System.nanoTime() - before;
			planSamples++;
			if (plan != null) {
				controls = plan.controls();
				predictedTrajectory = plan.predicted();
				visualLanding = plan.landing();
				landingTrajectory = predictedTrajectory;
				activePlan = plan.label() + String.format(" %.2f", plan.score()) + optimizer.jumpSummary();
				candidatesEvaluated = plan.evaluated();
				braking = plan.braking();
			}
			if (controls != null && MovementOptimizer.forwardOnly && controls.forward() && current.onGround
				&& wHoldsIntoHazard(simulator, current, controls, player.level())) {
				// On W alone this planner can steer but not stop: where W held on, as the view turns, would touch a cactus, it lets
				// go (s47, s55: at the start, before the first trajectory plan, it ran up to one and stood wedged against it).
				controls = Controls.idle(controls.yaw());
				activePlan = "forward-only: let go short of a hazard";
			}
			// No plan sees a way on from here. Not counted where the route climbs (a ladder is no distance along it, measured
			// flat) or ends within a few blocks; nothing safe at all is the hold below, counted apart.
			lastGain = plan == null ? Double.NaN : plan.gain();
			boolean climbNear = type == MoveType.CLIMB
				|| projection.segment() + 1 < path.size() - 1 && path.segmentType(projection.segment() + 1) == MoveType.CLIMB;
			boolean noWayOn = NO_WAY_ON && plan != null && isExpert() && current.onGround && !climbNear
				&& path.length() - projection.distance() > NO_WAY_ON_REMAINING && plan.gain() < NO_WAY_ON_GAIN;
			noWayOnTicks = noWayOn ? noWayOnTicks + 1 : 0;
		}
		if (!current.onGround || current.inWater || climbing) {
			noWayOnTicks = 0;
		}
		boolean stillHolding = holdTicks > 0 && isExpert() && current.onGround && !current.inWater && !climbing;
		holdTicks = Math.max(0, holdTicks - 1);
		if (controls == null && !stillHolding && isExpert() && current.onGround && !current.inWater && !climbing) {
			holdTicks = HOLD_TICKS;
		}
		boolean holding = (controls == null || stillHolding) && isExpert() && current.onGround && !current.inWater && !climbing;
		if (holding && MovementOptimizer.forwardOnly && optimizer.onlyOffRoute()) {
			// On W alone, where every option only strays from the route (no danger anywhere), it runs on after the route rather
			// than stand: "It should not slow down at all or stop" (the user, 2026-12-11; s60: stood five times, a few ticks each).
			Controls on = pursuit(simulator, current, player.getYRot(), path, projection);
			if (on != null && on.forward() && wHoldsIntoHazard(simulator, current, on, player.level())) {
				// Straight back to the route meets a cactus: the clear way nearest it instead (f3: stood 1.6 s where a loop crossed
				// itself and the way back to the earlier pass ran past a cactus).
				on = clearWayOn(simulator, current, player.getYRot(), path, projection, player.level());
			}
			if (on != null && on.forward() && !wHoldsIntoHazard(simulator, current, on, player.level())) {
				controls = new Controls(on.yaw(), true, false, false, false, false, true);
				holding = false;
				holdTicks = 0;
				predictedTrajectory = List.of();
				activePlan = "forward-only: on after the route";
				candidatesEvaluated = 0;
			}
		}
		nothingSafeTicks = holding ? nothingSafeTicks + 1 : 0;
		if (holding) {
			// Every option the planner tried ends somewhere unsafe, usually because the player is off the route on a ledge above
			// it. Running on regardless is what took the player off such a ledge into lava, so stand still instead. Navigation
			// replans from here after a few ticks of this, and that finds a safe way down.
			controls = brakingControls(player, wouldSlideIntoDanger(player));
			predictedTrajectory = List.of();
			activePlan = "holding: nothing safe (" + optimizer.unsafeSummary() + ")";
			candidatesEvaluated = 0;
		}
		if (controls == null) {
			controls = pursuit(simulator, current, player.getYRot(), path, projection);
			predictedTrajectory = List.of();
			activePlan = current.inWater ? "swim" : "pursuit";
			candidatesEvaluated = 0;
		}
		// Standing still at the top of a drop is the hesitation people notice most, so it gets its own count.
		double groundSpeed = Math.sqrt(current.vx * current.vx + current.vz * current.vz);
		boolean dropHere = type == MoveType.DROP || projection.segment() + 1 < path.size() - 1 && path.segmentType(projection.segment() + 1) == MoveType.DROP;
		// Pulling away from a standstill at the start isn't a stop, so nothing counts until the player has got moving.
		hasMoved |= groundSpeed > EDGE_STOP_MOVING_SPEED;
		boolean edgeStopped = hasMoved && isExpert() && current.onGround && groundSpeed < EDGE_STOP_SPEED && dropHere && projection.distance() < path.length() - 1.5;
		edgeStopRun = edgeStopped ? edgeStopRun + 1 : 0;
		if (edgeStopped) {
			edgeStopTicks++;
			if (edgeStopRun == EDGE_STOP_MIN_TICKS) {
				edgeStops++;
			}
		}
		// Running into a wall with no speed left is never progress, so jump straight away rather than wait for recovery to notice.
		boolean pressingWall = (PLAN_WALL_JUMP || !planDrives) && isExpert() && current.onGround && current.horizontalCollision && !current.minorWanted
			&& Math.sqrt(current.vx * current.vx + current.vz * current.vz) < WALL_PRESS_SPEED;
		wallPressTicks = pressingWall ? wallPressTicks + 1 : 0;
		if (wallPressTicks == WALL_PRESS_JUMP_TICKS && simulator.jumpMakesProgress(current, controls)) {
			forcedJumpTicks = 2;
		}
		// A jump that can't get anywhere, against a wall too high or under a ceiling too low, is left for recovery to route round.
		if (forcedJumpTicks > 0 && isExpert() && current.onGround && !simulator.jumpMakesProgress(current, controls)) {
			forcedJumpTicks = 0;
			futileJumpsSkipped++;
			forcedJumpFutile = true;
		}
		if (forcedJumpTicks > 0) {
			forcedJumpTicks--;
			controls = new Controls(controls.yaw(), controls.forward(), controls.back(), controls.left(), controls.right(), true, controls.sprint());
		}
		// Hopping at a wall and getting nowhere usually means the head is catching a block over the next column along, because the
		// player's width overlaps it. The route is planned through the middle of each column, so go back to the middle and try again.
		boolean blocked = isExpert() && !climbing && !current.inWater && current.horizontalCollision && Math.sqrt(current.vx * current.vx + current.vz * current.vz) < WALL_PRESS_SPEED;
		wallStuckTicks = blocked ? wallStuckTicks + 1 : 0;
		if (wallStuckTicks >= WALL_STUCK_TICKS && current.onGround) {
			wallStuckTicks = 0;
			centringTicks = CENTRING_TICKS;
			// Off to the side of the route, the wall being pushed against is usually beside the way up rather than on it, such as the
			// side of a staircase. Then the way out is back onto the route line. On the line, it's the middle of this block. The
			// choice is made once: deciding again every tick flipped between the two as the player crossed the threshold, and the
			// player shuffled back and forth on the spot for good.
			Vec3 onRoute = path.pointAtDistance(projection.distance() + CENTRING_ROUTE_AHEAD);
			// On a jump up, the route's line runs over the block being climbed, so a point on it is inside that block's side and
			// the sidestep only pushes into it. Go to the jump's take-off instead: the route search checked the headroom there.
			// On the Deep Caverns ascent the player came round a corner beside a 3-block column, under an overhang that stopped
			// every jump, and centring on the jump's line pushed into the column until the stall check replanned, 2 s later.
			int centringSegment = path.segmentAtDistance(projection.distance() + CENTRING_ROUTE_AHEAD, projection.segment());
			if (TAKEOFF_CENTRING && path.segmentType(centringSegment) == MoveType.JUMP_UP && path.point(centringSegment + 1).y > current.y + 0.6) {
				onRoute = path.point(centringSegment);
			}
			centringBest = Double.POSITIVE_INFINITY;
			centringStalled = 0;
			centringTarget = projection.lateral() > CENTRING_OFF_ROUTE
				? new Vec3(onRoute.x, current.y, onRoute.z)
				: new Vec3(Mth.floor(current.x) + 0.5, current.y, Mth.floor(current.z) + 0.5);
		}
		if (centringTicks > 0 && centringTarget != null) {
			double dx = centringTarget.x - current.x;
			double dz = centringTarget.z - current.z;
			double distance = Math.sqrt(dx * dx + dz * dz);
			// Give up once the sidestep stops getting any closer: the target is walled off, and pressing on only flicks the
			// strafe keys left and right every tick, a visible jerk. Recovery then plans again from here.
			if (distance < centringBest - CENTRING_PROGRESS) {
				centringBest = distance;
				centringStalled = 0;
			} else if (++centringStalled >= CENTRING_STALL_TICKS) {
				centringTicks = 0;
			}
			centringTicks = distance < CENTRED_BLOCKS ? 0 : Math.max(0, centringTicks - 1);
			if (centringTicks > 0) {
				// Sidestep with the movement keys, leaving the camera where it is, so a small correction doesn't look like a big one.
				float yaw = player.getYRot();
				double sin = Mth.sin(yaw * Mth.DEG_TO_RAD);
				double cos = Mth.cos(yaw * Mth.DEG_TO_RAD);
				double ahead = dz * cos - dx * sin;
				double leftward = dx * cos + dz * sin;
				controls = new Controls(yaw, ahead > CENTRING_DEADZONE, ahead < -CENTRING_DEADZONE, leftward > CENTRING_DEADZONE, leftward < -CENTRING_DEADZONE, false, false);
				activePlan = "centring";
				predictedTrajectory = List.of();
			}
		}

		movementPlan = plan != null && controls == plan.controls() ? optimizer.chosenControls() : List.of();
		movementPlanTick = player.tickCount;
		strafe = MovementOptimizer.keysHeld(controls, strafe);
		apply(player, controls);
		PhysicsSimulator.State predicted = new PhysicsSimulator.State();
		predicted.copyFrom(current);
		simulator.step(predicted, controls);
		if (player.onGround() && !predicted.onGround && controls.jump() && plan != null && plan.landing() != null) {
			pendingLanding = plan.landing();
		}
		if (TripLog.ENABLED) {
			watchForTripLog(player, current, predicted, controls, plan, path, projection, climbing, holding);
		}
		if (audit != null) {
			audit.addPrediction(predicted.x, predicted.y, predicted.z);
		}
		lastStart = current;
		lastPrediction = predicted;
		noJumpDelay = predicted.noJumpDelay;
		longRangeSamples.addLast(new LongRangeSample(current, controls));
		mode = describeMode(current, controls, climbing, braking);
	}

	// The trip log's watch (test runs only): see watchForTripLog.
	/** Ticks of speed looked back over for the fastest the player has just been going. */
	private static final int WATCH_SPEED_TICKS = 20;
	/** Braking: on the ground at under this share of the speed it had within WATCH_SPEED_TICKS... */
	private static final double BRAKE_SHARE = 0.5;
	/** ...having been going at least this fast (blocks a tick: a walk is 0.22, a sprint 0.28). */
	private static final double BRAKE_MIN_PEAK = 0.3;
	/** Back above this share of that speed, the next brake counts as another. */
	private static final double BRAKE_REARM_SHARE = 0.8;
	/** Close to the end, slowing down is arriving, not braking. */
	private static final double BRAKE_END_BLOCKS = 4.0;
	/** Flip-flopping: this many changes of the keys held within WATCH_SPEED_TICKS. */
	private static final int FLIP_FLOP_CHANGES = 8;
	/** A jump has landed once it has been down this long (a step-up's bounce isn't a landing). */
	private static final int LANDED_AFTER_TICKS = 3;
	private final double[] watchSpeeds = new double[WATCH_SPEED_TICKS];
	private final int[] watchKeyChanges = new int[WATCH_SPEED_TICKS];
	private int watchTicks;
	private boolean brakeArmed = true;
	private int flipFlopQuietUntil;
	private int watchLastKeys = -1;
	private boolean watchClimbing;
	private boolean watchHolding;
	private int jumpTick = -1;
	private Vec3 jumpFrom;
	private Vec3 jumpAim;
	private Vec3 jumpPredicted;
	private MoveType jumpType;
	/** The section the watched jump was for, so its landing can be checked against the route's own height there. */
	private int jumpSegmentIndex;
	private FollowPath jumpPath;
	/** exp/adaptive: the watched jump as flown, for the failure memory: the route's take-off, where it left the ground, how fast, its path, what it hit. */
	private Vec3 jumpPlannedFrom;
	private Vec3 jumpTakeoffAt;
	private Vec3 jumpVelocity;
	private Vec3 jumpHitAt;
	private final java.util.ArrayList<Vec3> jumpAir = new java.util.ArrayList<>();
	private JumpOutcome missedJump;

	/** A jump that came down short of its landing (the missed-landing anomaly): the route's take-off and landing, and the flight as flown. */
	public record JumpOutcome(Vec3 from, Vec3 aim, Vec3 takeoff, Vec3 velocity, java.util.List<Vec3> path, Vec3 hitAt, Vec3 end, MoveType type, double belowAim,
		double offAim, int airTicks) {
	}

	/** The last missed jump, once: null when there has been none since the last call. */
	public JumpOutcome takeMissedJump() {
		JumpOutcome j = missedJump;
		missedJump = null;
		return j;
	}

	/**
	 * The route's standing height nearest across to a spot, among the points of the next few sections after this one: what a
	 * landing there is meant to be level with. A jump up whose route drops straight down again (a bump in the way) aims at the
	 * top, but lands as meant on the far side, two below that aim (Deep Caverns west to east).
	 */
	private static double routeLevelNear(FollowPath path, int fromSegment, Vec3 spot) {
		if (path == null || spot == null) {
			return Double.NaN;
		}
		double nearest = Double.MAX_VALUE;
		double level = Double.NaN;
		for (int i = fromSegment + 1; i <= Math.min(path.size() - 1, fromSegment + ROUTE_LEVEL_POINTS); i++) {
			Vec3 p = path.point(i);
			double across = Math.hypot(p.x - spot.x, p.z - spot.z);
			if (across < nearest) {
				nearest = across;
				level = p.y;
			}
		}
		return level;
	}

	/** How many route points after a jump's section routeLevelNear looks at. */
	private static final int ROUTE_LEVEL_POINTS = 5;

	private void resetTripWatch() {
		java.util.Arrays.fill(watchSpeeds, 0.0);
		java.util.Arrays.fill(watchKeyChanges, 0);
		watchTicks = 0;
		brakeArmed = true;
		flipFlopQuietUntil = 0;
		watchLastKeys = -1;
		watchClimbing = false;
		watchHolding = false;
		jumpTick = -1;
	}

	/**
	 * For the trip log, each tick of a test run: jumps made (from where, aimed where, and where the planner said they would come
	 * down) and how they landed; braking hard on the ground short of the end; the keys flip-flopping; climbs; holds with nothing
	 * safe. The ones that look wrong are anomalies, which bring the planner's options and the blocks around into the log.
	 */
	private void watchForTripLog(LocalPlayer player, PhysicsSimulator.State current, PhysicsSimulator.State next, Controls controls, MovementOptimizer.Plan plan,
		FollowPath path, FollowPath.Projection projection, boolean climbing, boolean holding) {
		int slot = watchTicks % WATCH_SPEED_TICKS;
		double speed = Math.sqrt(current.vx * current.vx + current.vz * current.vz);
		double peak = 0.0;
		int keyChanges = 0;
		for (int i = 0; i < WATCH_SPEED_TICKS; i++) {
			if (i != slot) {
				peak = Math.max(peak, watchSpeeds[i]);
				keyChanges += watchKeyChanges[i];
			}
		}
		Vec3 at = new Vec3(current.x, current.y, current.z);
		int segment = projection.segment();
		double left = path.length() - projection.distance();
		String label = plan == null ? activePlan : plan.label();

		// Braking hard.
		boolean grounded = current.onGround && !current.inWater && !climbing;
		if (grounded && brakeArmed && watchTicks > WATCH_SPEED_TICKS && left > BRAKE_END_BLOCKS && peak > BRAKE_MIN_PEAK && speed < peak * BRAKE_SHARE) {
			brakeArmed = false;
			int jumpAhead = -1;
			for (int s = segment; s < Math.min(path.size() - 1, segment + 4); s++) {
				if (path.segmentType(s).needsJump()) {
					jumpAhead = s;
					break;
				}
			}
			TripLog.anomaly("brake", player.level(), at, "speed", speed, "peak", peak, "plan", label, "segment", segment, "section", path.segmentType(segment),
				"jumpAhead", jumpAhead < 0 ? null : path.segmentType(jumpAhead), "toJump", jumpAhead < 0 ? null : path.distanceAtPoint(jumpAhead) - projection.distance(),
				"collision", player.horizontalCollision, "left", left);
		} else if (speed > peak * BRAKE_REARM_SHARE || !grounded) {
			brakeArmed = true;
		}
		watchSpeeds[slot] = grounded ? speed : Math.max(speed, watchSpeeds[Math.floorMod(slot - 1, WATCH_SPEED_TICKS)]);

		// The keys flip-flopping.
		int keys = (controls.forward() ? 1 : 0) | (controls.back() ? 2 : 0) | (controls.left() ? 4 : 0) | (controls.right() ? 8 : 0) | (controls.sprint() ? 16 : 0);
		watchKeyChanges[slot] = watchLastKeys >= 0 && keys != watchLastKeys ? 1 : 0;
		watchLastKeys = keys;
		if (keyChanges + watchKeyChanges[slot] >= FLIP_FLOP_CHANGES && watchTicks >= flipFlopQuietUntil) {
			flipFlopQuietUntil = watchTicks + WATCH_SPEED_TICKS * 2;
			TripLog.anomaly("flip-flop", player.level(), at, "changes", keyChanges + watchKeyChanges[slot], "ticks", WATCH_SPEED_TICKS, "plan", label,
				"section", path.segmentType(segment));
		}

		// Climbs and holds.
		if (climbing != watchClimbing) {
			TripLog.event(climbing ? "climb-start" : "climb-end", "at", at, "segment", segment, "section", path.segmentType(segment));
			watchClimbing = climbing;
		}
		if (holding && !watchHolding) {
			TripLog.anomaly("nothing-safe", player.level(), at, "unsafe", optimizer.unsafeSummary(), "segment", segment, "section", path.segmentType(segment));
		}
		watchHolding = holding;

		if (jumpTick >= 0 && jumpAir.size() < 200) {
			jumpAir.add(at);
			if (jumpHitAt == null && current.horizontalCollision && !current.onGround) {
				jumpHitAt = at;
			}
		}
		// A jump's landing: down for a few ticks, in water, or on a vine.
		if (jumpTick >= 0 && watchTicks - jumpTick >= LANDED_AFTER_TICKS && (current.onGround || current.inWater || current.climbing)) {
			double offAim = jumpAim == null ? Double.NaN : Math.hypot(current.x - jumpAim.x, current.z - jumpAim.z);
			double belowAim = jumpAim == null ? Double.NaN : jumpAim.y - current.y;
			double offPrediction = jumpPredicted == null ? Double.NaN : Math.hypot(current.x - jumpPredicted.x, current.z - jumpPredicted.z);
			// Below the route's own height where the player came down: below the aim is no miss where the route goes down too.
			double routeY = routeLevelNear(jumpPath, jumpSegmentIndex, at);
			double belowRoute = Double.isNaN(routeY) ? belowAim : routeY - current.y;
			TripLog.event("land", "at", at, "from", jumpFrom, "section", jumpType, "aim", jumpAim, "predicted", jumpPredicted, "airTicks", watchTicks - jumpTick,
				"offAim", offAim, "belowAim", belowAim, "routeY", routeY, "belowRoute", belowRoute, "offPrediction", offPrediction, "inWater", current.inWater,
				"onVine", current.climbing);
			if (jumpType != null && jumpType.needsJump() && belowAim > 0.5 && belowRoute > 0.5) {
				TripLog.anomaly("missed-landing", player.level(), at, "section", jumpType, "aim", jumpAim, "belowAim", belowAim, "offAim", offAim);
				missedJump = new JumpOutcome(jumpPlannedFrom, jumpAim, jumpTakeoffAt, jumpVelocity, java.util.List.copyOf(jumpAir), jumpHitAt, at, jumpType, belowAim, offAim,
					watchTicks - jumpTick);
			}
			jumpTick = -1;
		}
		// A jump: on the ground now and off it next tick, going up.
		if (current.onGround && !next.onGround && controls.jump() && next.vy > 0.2) {
			int jumpSegment = segment;
			if (!path.segmentType(segment).needsJump() && segment + 1 < path.size() - 1 && path.segmentType(segment + 1).needsJump()) {
				jumpSegment = segment + 1;
			}
			MoveType type = path.segmentType(jumpSegment);
			jumpTick = watchTicks;
			jumpFrom = at;
			jumpType = type;
			jumpAim = type.needsJump() ? path.point(jumpSegment + 1) : null;
			jumpPredicted = plan == null ? null : plan.landing();
			jumpSegmentIndex = jumpSegment;
			jumpPath = path;
			Vec3 takeoff = path.point(jumpSegment);
			jumpPlannedFrom = takeoff;
			jumpTakeoffAt = at;
			jumpVelocity = new Vec3(next.vx, next.vy, next.vz);
			jumpHitAt = null;
			jumpAir.clear();
			TripLog.event("jump", "at", at, "speed", speed, "peak", peak, "section", type, "segment", jumpSegment, "aim", jumpAim, "plannedTakeoff", takeoff,
				"fromPlannedTakeoff", Math.hypot(current.x - takeoff.x, current.z - takeoff.z), "predicted", jumpPredicted,
				"routeY", routeLevelNear(path, jumpSegment, jumpPredicted), "plan", label);
		}
		watchTicks++;
	}

	/** The player can't see behind them, so a run-up only goes ahead if the simulator says the ground holds the whole way. */
	private static boolean isSafeToBackUp(PhysicsSimulator simulator, PhysicsSimulator.State current, Controls backing) {
		if (!current.onGround) {
			return false;
		}
		PhysicsSimulator.State test = new PhysicsSimulator.State();
		test.copyFrom(current);
		for (int tick = 0; tick < RUN_UP_SAFETY_TICKS; tick++) {
			simulator.step(test, backing);
			if (!test.onGround) {
				return false;
			}
		}
		return true;
	}

	private String describeMode(PhysicsSimulator.State s, Controls controls, boolean climbing, boolean braking) {
		if (runUpTicks > 0) {
			return "Taking a run-up";
		}
		if (climbing) {
			return "Climbing";
		}
		if (s.inWater) {
			return s.swimming ? "Sprint swimming" : "Swimming";
		}
		if (braking) {
			return "Braking";
		}
		if (!s.onGround) {
			return s.sprinting ? "Sprint jumping" : "Airborne";
		}
		if (controls.jump()) {
			return "Jumping";
		}
		return s.sprinting ? "Sprinting" : "Walking";
	}

	/** Re-simulates the last 10 ticks using the inputs really used, which tests the model over distance rather than one tick. */
	private void checkLongRange(PhysicsSimulator simulator, LocalPlayer player, PhysicsSimulator.State current) {
		if (longRangeSamples.size() >= LONG_RANGE_TICKS) {
			longRangeErrorSum += replayError(simulator, current, LONG_RANGE_TICKS);
			longRangeSamplesTaken++;
		}
		if (audit != null && longRangeSamples.size() >= VERY_LONG_RANGE_TICKS) {
			veryLongRangeErrorSum += replayError(simulator, current, VERY_LONG_RANGE_TICKS);
			veryLongRangeSamplesTaken++;
		}
		while (longRangeSamples.size() >= (audit != null ? VERY_LONG_RANGE_TICKS : LONG_RANGE_TICKS)) {
			longRangeSamples.removeFirst();
		}
	}

	/** Replays the most recent ticks from their starting state using only the inputs that were really used. */
	private double replayError(PhysicsSimulator simulator, PhysicsSimulator.State current, int ticks) {
		PhysicsSimulator.State replay = new PhysicsSimulator.State();
		int skip = longRangeSamples.size() - ticks;
		boolean started = false;
		for (LongRangeSample sample : longRangeSamples) {
			if (skip-- > 0) {
				continue;
			}
			if (!started) {
				replay.copyFrom(sample.start());
				started = true;
			}
			simulator.step(replay, sample.controls());
		}
		return Math.sqrt(square(replay.x - current.x) + square(replay.y - current.y) + square(replay.z - current.z));
	}

	public void setAudit(com.pathwalker.testing.PositionAudit audit) {
		this.audit = audit;
		veryLongRangeErrorSum = 0.0;
		veryLongRangeSamplesTaken = 0;
	}

	public double meanVeryLongRangeError() {
		return veryLongRangeSamplesTaken == 0 ? 0.0 : veryLongRangeErrorSum / veryLongRangeSamplesTaken;
	}

	private static double square(double value) {
		return value * value;
	}

	/** Records how the movement would look to someone watching: camera steadiness and how busy the keys are. */
	private void recordSmoothness(LocalPlayer player, Controls controls) {
		float rate = Mth.wrapDegrees(controls.yaw() - player.getYRot());
		if (smoothnessTicks > 0) {
			double change = Math.abs(rate - lastYawRate);
			yawChangeSum += change;
			peakYawRate = Math.max(peakYawRate, Math.abs(rate));
			if (Math.abs(rate) > REVERSAL_MIN_RATE && Math.abs(lastSignificantRate) > REVERSAL_MIN_RATE && Math.signum(rate) != Math.signum(lastSignificantRate)) {
				steeringReversals++;
			}
			if (Math.abs(rate) > SNAP_RATE) {
				cameraSnaps++;
			}
			if (lastKeys != null) {
				keyTransitions += (lastKeys.forward() != controls.forward() ? 1 : 0) + (lastKeys.back() != controls.back() ? 1 : 0)
					+ (lastKeys.left() != controls.left() ? 1 : 0) + (lastKeys.right() != controls.right() ? 1 : 0)
					+ (lastKeys.sprint() != controls.sprint() ? 1 : 0);
				jumpTransitions += lastKeys.jump() != controls.jump() ? 1 : 0;
			}
		}
		if (Math.abs(rate) > REVERSAL_MIN_RATE) {
			lastSignificantRate = rate;
		}
		// A spin, as a viewer would call it: the view coming most of the way round within a second.
		int slot = smoothnessTicks % SPIN_WINDOW_TICKS;
		if (spinCooldown > 0) {
			spinCooldown--;
		} else if (smoothnessTicks >= SPIN_WINDOW_TICKS && Math.abs(controls.yaw() - yawHistory[slot]) > SPIN_DEGREES) {
			spins++;
			spinCooldown = SPIN_WINDOW_TICKS;
			spinTicks.add(smoothnessTicks);
		}
		yawHistory[slot] = controls.yaw();
		// Bumping the head on a ceiling cuts a jump short. The game zeroes upward speed when it happens, so it's counted from the collision.
		boolean ceiling = player.verticalCollision && !player.onGround();
		if (ceiling && !wasHittingCeiling) {
			headHits++;
		}
		wasHittingCeiling = ceiling;
		// Getting into a cobweb, berry bush or similar, counted each time it starts.
		boolean inHazard = com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(player.level(), player.getX(), player.getY(), player.getZ());
		if (inHazard && !wasInHazard) {
			hazardTouches++;
		}
		wasInHazard = inHazard;
		appendTrace(player, controls, rate, inHazard);
		lastYawRate = rate;
		lastKeys = controls;
		smoothnessTicks++;
		TripLog.tick(smoothnessTicks);
	}

	public int spins() {
		return spins;
	}

	public int headHits() {
		return headHits;
	}

	/** Kept in memory only and written out when a run fails, so a failure can be read back tick by tick. */
	private void appendTrace(LocalPlayer player, Controls controls, float rate, boolean inHazard) {
		var motion = player.getDeltaMovement();
		trace[traceNext] = new TraceTick(smoothnessTicks, player.getX(), player.getY(), player.getZ(), motion.x, motion.y, motion.z, controls.yaw(), rate,
			(controls.forward() ? "W" : "-") + (controls.left() ? "A" : "-") + (controls.back() ? "S" : "-") + (controls.right() ? "D" : "-") + (controls.jump() ? "J" : "-") + (controls.sprint() ? "R" : "-"),
			activePlan, mode, player.onGround(), player.horizontalCollision && !player.minorHorizontalCollision, inHazard, wallGap(player), traceRoute);
		if (TripLog.ENABLED) {
			predictionTrace[traceNext] = predictionLine(player);
		}
		traceNext = (traceNext + 1) % trace.length;
	}

	/**
	 * One line of predict.log: the player as they are this tick, the state the last tick's simulator step said they would be
	 * in, the distance between the two, and this tick's plan path ahead. Read with tools/predcheck.js.
	 */
	private String predictionLine(LocalPlayer player) {
		var motion = player.getDeltaMovement();
		StringBuilder line = new StringBuilder(String.format(java.util.Locale.ROOT, "%d %.3f %.3f %.3f %.3f %.3f %.3f %s", smoothnessTicks,
			player.getX(), player.getY(), player.getZ(), motion.x, motion.y, motion.z,
			stateFlags(player.onGround(), player.horizontalCollision, player.minorHorizontalCollision, player.isSprinting(), player.isInWater(), player.onClimbable(),
				player.verticalCollision && !player.onGround())));
		PhysicsSimulator.State p = lastPrediction;
		if (p == null) {
			line.append(" | -");
		} else {
			double error = Math.sqrt(square(p.x - player.getX()) + square(p.y - player.getY()) + square(p.z - player.getZ()));
			line.append(String.format(java.util.Locale.ROOT, " | %.3f %.3f %.3f %.3f %.3f %.3f %s %.3f", p.x, p.y, p.z, p.vx, p.vy, p.vz,
				stateFlags(p.onGround, p.horizontalCollision, p.minorCollision, p.sprinting, p.inWater, p.climbing, p.ceilingHit), error));
		}
		line.append(" |");
		for (Vec3 point : predictedTrajectory) {
			line.append(String.format(java.util.Locale.ROOT, " %.2f,%.2f,%.2f", point.x, point.y, point.z));
		}
		return line.toString();
	}

	/** predict.log's flags: G on the ground, C against a wall, m only a minor bump, R sprinting, W in water, L climbing, V head on a ceiling. */
	private static String stateFlags(boolean ground, boolean wall, boolean minor, boolean sprinting, boolean water, boolean climbing, boolean ceiling) {
		return (ground ? "G" : "-") + (wall ? "C" : "-") + (minor ? "m" : "-") + (sprinting ? "R" : "-") + (water ? "W" : "-") + (climbing ? "L" : "-") + (ceiling ? "V" : "-");
	}

	/** predict.log (test runs that keep a trip log): the recent ticks, oldest first, in step with traceLines. */
	public List<String> predictionLines() {
		List<String> lines = new java.util.ArrayList<>();
		lines.add("tick x y z vx vy vz flags | predicted x y z vx vy vz flags error | plan path, tick+1 onwards (flags: G ground, C wall, m minor, R sprint, W water, L climbing, V ceiling)");
		for (int i = 0; i < predictionTrace.length; i++) {
			String line = predictionTrace[(traceNext + i) % predictionTrace.length];
			if (line != null) {
				lines.add(line);
			}
		}
		return lines;
	}

	/** The recent ticks, oldest first, one line each. */
	public List<String> traceLines() {
		return traceLines(Integer.MIN_VALUE, Integer.MAX_VALUE);
	}

	/**
	 * Just the ticks around each spin, so a spin can be read back without keeping a trace of every run. Each block covers the
	 * three seconds before the spin was counted and one after, which shows whether the aim point jumped, the route changed or
	 * the player was turning round to recover.
	 */
	public List<String> spinTraceLines() {
		List<String> lines = new java.util.ArrayList<>();
		for (int at : spinTicks) {
			lines.add("spin counted at tick " + at);
			List<String> around = traceLines(at - SPIN_TRACE_BEFORE, at + SPIN_TRACE_AFTER);
			lines.addAll(around.subList(1, around.size()));
		}
		if (!lines.isEmpty()) {
			lines.add(0, "tick x y z vx vy vz yaw rate keys ground collision hazard gap | plan | mode | route");
		}
		return lines;
	}

	private List<String> traceLines(int fromTick, int toTick) {
		List<String> lines = new java.util.ArrayList<>();
		lines.add("tick x y z vx vy vz yaw rate keys ground collision hazard gap | plan | mode | route");
		for (int i = 0; i < trace.length; i++) {
			TraceTick t = trace[(traceNext + i) % trace.length];
			if (t != null && t.tick() >= fromTick && t.tick() <= toTick) {
				lines.add(String.format(java.util.Locale.ROOT, "%d %.2f %.2f %.2f %.3f %.3f %.3f %.1f %+.2f %s %s %s %s %.2f | %s | %s | %s", t.tick(), t.x(), t.y(), t.z(), t.vx(), t.vy(), t.vz(), t.yaw(), t.rate(),
					t.keys(), t.onGround() ? "G" : "-", t.collision() ? "C" : "-", t.hazard() ? "H" : "-", t.wallGap(), t.plan(), t.mode(), t.route()));
			}
		}
		return lines;
	}

	/** Times the player got into a cobweb, berry bush or other hazard. */
	public int hazardTouches() {
		return hazardTouches;
	}

	/** Consecutive ticks spent standing still because every plan was unsafe. */
	public int nothingSafeTicks() {
		return nothingSafeTicks;
	}

	/** Consecutive ticks on the ground on which no plan got a block along the route over its horizon (see NO_WAY_ON). */
	public int noWayOnTicks() {
		return noWayOnTicks;
	}

	/** The best plan's gain along the route over its horizon on the last tick planned, NaN when there was none. */
	public double lastGain() {
		return lastGain;
	}

	/** Navigation has acted on the standing still (a run-up, a new route): the count starts again, so that gets ticks of its own to work in. */
	public void clearNothingSafe() {
		nothingSafeTicks = 0;
		noWayOnTicks = 0;
	}

	/** Times the player stood still at the top of a drop for EDGE_STOP_MIN_TICKS or more. */
	public int edgeStops() {
		return edgeStops;
	}

	public int edgeStopTicks() {
		return edgeStopTicks;
	}

	/** Recovery jumps not made because the simulator showed they'd get nowhere. */
	public int futileJumpsSkipped() {
		return futileJumpsSkipped;
	}

	public int steeringReversals() {
		return steeringReversals;
	}

	public int cameraSnaps() {
		return cameraSnaps;
	}

	public int keyTransitions() {
		return keyTransitions;
	}

	public int jumpTransitions() {
		return jumpTransitions;
	}

	public double peakYawRate() {
		return peakYawRate;
	}

	/** Mean change in turn rate between ticks, in degrees per tick per tick. Lower means a steadier camera. */
	public double cameraJitter() {
		return smoothnessTicks <= 1 ? 0.0 : yawChangeSum / (smoothnessTicks - 1);
	}

	/** Whether W held with these controls for the next W_LOOK_TICKS ticks would bring the body against a hazard. */
	private static boolean wHoldsIntoHazard(PhysicsSimulator simulator, PhysicsSimulator.State current, Controls controls, net.minecraft.world.level.Level level) {
		PhysicsSimulator.State s = new PhysicsSimulator.State();
		s.copyFrom(current);
		Controls held = new Controls(controls.yaw(), true, false, false, false, false, controls.sprint());
		for (int t = 0; t < W_LOOK_TICKS; t++) {
			double x = s.x, y = s.y, z = s.z;
			simulator.step(s, held);
			if (TrajectoryPlanner.sweepTouchesHazard(level, x, y, z, s)) {
				return true;
			}
		}
		return false;
	}

	private static final int W_LOOK_TICKS = 6;

	/** Degrees either side of the way back to the route tried by clearWayOn, nearest first. */
	private static final float[] CLEAR_WAY_OFFSETS = {15.0F, -15.0F, 30.0F, -30.0F, 45.0F, -45.0F, 60.0F, -60.0F, 90.0F, -90.0F, 135.0F, -135.0F, 180.0F};

	/** On W alone: W held with the view turning toward the way back to the route turned by the least that touches no hazard; null if none. */
	private Controls clearWayOn(PhysicsSimulator simulator, PhysicsSimulator.State s, float yaw, FollowPath path, FollowPath.Projection projection,
		net.minecraft.world.level.Level level) {
		float aim = pursuitYaw(s.x, s.z, s.vx, s.vz, path, projection);
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		for (float off : CLEAR_WAY_OFFSETS) {
			float next = yaw + CameraController.nextYawRate(yaw, yawRate, aim + off, speed, config.maxTurnDegreesPerTick, config.walkTurn());
			Controls c = new Controls(next, true, false, false, false, false, true);
			if (!wHoldsIntoHazard(simulator, s, c, level)) {
				return c;
			}
		}
		return null;
	}

	private Controls nextTrajectoryTick(LocalPlayer player, PhysicsSimulator simulator, PhysicsSimulator.State current, FollowPath path, FollowPath.Projection projection) {
		MovementProfile planned = profile;
		// The movement planner's plan from the tick before, from this tick on: its tick 0 is the one it played then.
		List<Controls> runIn = player.tickCount - movementPlanTick == 1 && movementPlan.size() > 1 ? movementPlan.subList(1, movementPlan.size()) : List.of();
		return trajectory.next(player.tickCount, simulator, () -> new PhysicsSimulator(player, planned, calibrator).gameBumpRule(), current, player.getYRot(), yawRate, strafe, path,
			projection, player.level(), profile, config, runIn);
	}

	/**
	 * H2, PathWalkerConfig.viewDrift with humanWalking (degrees, 1; 0 off; PATHWALKER_VIEW_DRIFT overrides it for a test):
	 * the view is never held dead still while walking. The camera is a
	 * damped spring that settles exactly on its heading and stays there: at 3.3.1 the view did not move at all in 15% of the
	 * ticks moving on the ground (rel-tours-rt, hug.js), and a hand on a mouse is never that still (the user, 2026-12-03: "when
	 * a normal person is walking their mouse is not static its always moving"). Each tick the view is moved on by the change
	 * in a slow drift (two unhurried waves each way, of periods that never line up, begun at a different point each trip),
	 * and the spring, which starts each tick from the view as it is, takes it into account: the walk is planned from the
	 * real view, so nothing is walked that was not planned. On the ground only, eased in and out: a jump is flown as planned.
	 */
	private static final double VIEW_DRIFT_SET = viewDrift();
	private double driftLevel;
	private double driftYaw, driftPitch;
	private double driftPhaseA, driftPhaseB = 2.0, driftPhaseC = 4.0;

	private static double viewDrift() {
		try {
			String value = System.getenv("PATHWALKER_VIEW_DRIFT");
			return value == null || value.isBlank() ? -1.0 : Math.max(0.0, Double.parseDouble(value.trim()));
		} catch (NumberFormatException e) {
			return -1.0;
		}
	}

	private void apply(LocalPlayer player, Controls controls) {
		CameraController.style = CameraController.styleOf(config.rotationStyle);
		recordSmoothness(player, controls);
		previousYaw = player.getYRot();
		previousPitch = player.getXRot();
		yawRate = Mth.wrapDegrees(controls.yaw() - previousYaw);
		interpolateThisTick = isExpert();
		float yawDrift = 0.0F, pitchDrift = 0.0F;
		double VIEW_DRIFT = VIEW_DRIFT_SET >= 0.0 ? VIEW_DRIFT_SET : config.humanWalking ? Mth.clamp(config.viewDrift, 0.0, 6.0) : 0.0;
		if (isExpert() && (VIEW_DRIFT > 0.0 || driftLevel > 0.0)) {
			Vec3 moving = player.getDeltaMovement();
			boolean walking = player.onGround() && !player.isInWater() && moving.x * moving.x + moving.z * moving.z > 0.01;
			if (driftLevel <= 0.0 && !walking) {
				// From the game's own tick count: another point of the drift each trip, and the same one when a moment is replayed.
				driftPhaseA = player.tickCount * 0.6180339887 % 1.0 * Math.PI * 2.0;
				driftPhaseB = player.tickCount * 0.7548776662 % 1.0 * Math.PI * 2.0;
				driftPhaseC = player.tickCount * 0.5698402910 % 1.0 * Math.PI * 2.0;
			}
			driftLevel = Mth.clamp(driftLevel + (walking ? 0.05 : -0.1), 0.0, 1.0);
			double t = player.tickCount;
			double yawNow = VIEW_DRIFT * driftLevel * (0.6 * Math.sin(t * (Math.PI * 2.0 / 47.0) + driftPhaseA) + 0.4 * Math.sin(t * (Math.PI * 2.0 / 113.0) + driftPhaseB));
			double pitchNow = 0.6 * VIEW_DRIFT * driftLevel * (0.6 * Math.sin(t * (Math.PI * 2.0 / 61.0) + driftPhaseC) + 0.4 * Math.sin(t * (Math.PI * 2.0 / 149.0) + driftPhaseA * 1.7));
			yawDrift = (float) (yawNow - driftYaw);
			pitchDrift = (float) (pitchNow - driftPitch);
			driftYaw = yawNow;
			driftPitch = pitchNow;
		}
		if (Math.abs(Mth.wrapDegrees(controls.yaw() + yawDrift - player.getYRot())) > 0.01F) {
			com.pathwalker.view.ViewWatch.note("walk");
		}
		player.setYRot(controls.yaw() + yawDrift);
		player.setYHeadRot(controls.yaw() + yawDrift);
		float pitch = player.getXRot();
		if (Math.abs(pitchRate) > 0.01F || Math.abs(pitchDrift) > 0.01F || !isExpert()) {
			com.pathwalker.view.ViewWatch.note("walk");
		}
		if (isExpert()) {
			boolean held = !Float.isNaN(heldPitch) && !player.isInWater() && !player.onClimbable();
			pitchRate = held ? CameraController.nextPitchRate(pitch, pitchRate, heldPitch, config.walkTurn(), 80.0)
				: CameraController.nextPitchRate(pitch, pitchRate, pitchTarget, config.walkTurn());
			player.setXRot(pitch + pitchRate + pitchDrift);
		} else {
			player.setXRot(pitch + Mth.clamp(12.0F - pitch, -3.0F, 3.0F));
		}
		input.set(controls);
	}

	/**
	 * Rotation has to be set before the tick for the physics to use it, but the game then copies it to the "old" rotation it
	 * interpolates from, leaving nothing to draw between ticks. Restoring the old values here lets the camera and head glide
	 * at the full frame rate rather than stepping 20 times a second, the same way positions do. Physics never reads them.
	 */
	public void onTickEnd(LocalPlayer player) {
		if (engaged && interpolateThisTick && player != null) {
			player.yRotO = previousYaw;
			player.xRotO = previousPitch;
			player.yHeadRotO = previousYaw;
		}
		interpolateThisTick = false;
	}

	private boolean isExpert() {
		return config.expertMovement && !config.legacyController;
	}

	/** Eases toward a direction, for the moments when there's no MPC plan deciding where to look. */
	private float steerYaw(LocalPlayer player, float target, double speed) {
		if (isExpert()) {
			return player.getYRot() + CameraController.nextYawRate(player.getYRot(), yawRate, target, speed, config.maxTurnDegreesPerTick, config.walkTurn());
		}
		return limitTurn(player.getYRot(), target, config.maxTurnDegreesPerTick);
	}

	/** Looks at the ground a little way along the route, so the view dips and rises ahead of the terrain. */
	private void updatePitchTarget(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection, boolean climbing) {
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		if (climbing) {
			Vec3 next = path.point(Math.min(projection.segment() + 1, path.size() - 1));
			pitchTarget = next.y >= s.y ? PITCH_CLIMB_UP_DEGREES : PITCH_CLIMB_DOWN_DEGREES;
			return;
		}
		// H6: walking like a person the view looks no nearer than 8 blocks on, so its height does not change with the speed.
		double look = Math.max(config.humanWalking ? 8.0 : PITCH_LOOK_MIN_BLOCKS, speed * PITCH_LOOK_TICKS);
		// Heights come from the route rather than the player, so bouncing through jumps doesn't nod the camera.
		Vec3 here = path.pointAtDistance(projection.distance());
		Vec3 ahead = path.pointAtDistance(projection.distance() + look);
		float wanted = (float) (Mth.atan2(here.y + EYE_HEIGHT - ahead.y, look) * Mth.RAD_TO_DEG) - 15.0F + PITCH_REST_DEGREES;
		// H6: and it is held where it is until the ground ahead asks for a clearly different one. Following every step of the
		// route's height, the view nodded all the way up a stair; a hand sets the height of the view and leaves it.
		if (config.humanWalking) {
			// And no further up or down than a person looks on the move (h8-gal, Galatea tour 1: running at a tree the route
			// climbs, the view was on the sky 50 degrees up, and stayed there all the way up).
			wanted = Mth.clamp(wanted, PITCH_HIGHEST_DEGREES, PITCH_LOWEST_DEGREES);
		}
		if (!config.humanWalking || Math.abs(wanted - pitchTarget) > PITCH_HOLD_DEGREES) {
			pitchTarget = wanted;
		}
	}

	/**
	 * Sprint swimming is about twice as fast as paddling on the surface, and potions don't help in water at all, so it matters
	 * on every crossing. Sprint can only start with the eyes under, so in deep water the bot lets itself sink a moment, then swims
	 * with depth steered by pitch, staying just under the surface until the bank is close enough to come up and climb out.
	 */
	private Controls swim(LocalPlayer player, PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		float heading = routeHeading(s.x, s.z, s.vx, s.vz, path, projection, 1.0F);
		float next = player.getYRot() + CameraController.nextYawRate(player.getYRot(), yawRate, heading, speed, config.maxTurnDegreesPerTick, config.walkTurn());
		int nextStrafe = MovementOptimizer.chooseStrafe(Mth.wrapDegrees(heading - next), strafe);

		double toBank = Double.POSITIVE_INFINITY;
		for (int i = projection.segment(); i < path.size() - 1; i++) {
			if (path.segmentType(i) != MoveType.SWIM) {
				toBank = path.distanceAtPoint(i) - projection.distance();
				break;
			}
		}
		int feetX = Mth.floor(s.x);
		int feetY = Mth.floor(s.y);
		int feetZ = Mth.floor(s.z);
		boolean deep = player.level().getFluidState(new net.minecraft.core.BlockPos(feetX, feetY - 1, feetZ)).is(net.minecraft.tags.FluidTags.WATER);
		boolean climbOut = !deep || toBank < SWIM_EXIT_BLOCKS || s.horizontalCollision;
		boolean hold = climbOut;
		if (hold && SWIM_UNDER_CEILING) {
			double ceiling = swimCeiling(player, path, projection);
			// In water the body keeps about four ticks of its rise after the key is let go.
			if (s.y + 4.0 * Math.max(0.0, s.vy) > ceiling - BODY_HEIGHT - SWIM_CEILING_CLEARANCE) {
				hold = false;
			}
		}
		if (climbOut) {
			pitchTarget = SWIM_EXIT_PITCH;
		} else if (s.swimming) {
			// Staying near the surface keeps the air supply topped up. Too low looks up, too high looks down.
			double surface = path.pointAtDistance(projection.distance()).y + SWIM_DEPTH_OFFSET;
			pitchTarget = Mth.clamp((float) ((s.y - surface) * SWIM_PITCH_PER_BLOCK), -SWIM_MAX_PITCH, SWIM_MAX_PITCH);
		} else {
			pitchTarget = SWIM_DIVE_PITCH;
		}
		return new Controls(next, true, false, nextStrafe < 0, nextStrafe > 0, hold, true);
	}

	/** R9, PATHWALKER_SWIM_UNDER_CEILING (on; 0 off): swimming does not rise into a block that hangs over the way (swimCeiling). */
	private static final boolean SWIM_UNDER_CEILING = !"0".equals(System.getenv("PATHWALKER_SWIM_UNDER_CEILING"));
	private static final double BODY_HEIGHT = 1.8;
	/** The head is kept this far under a block that hangs over the way through water. */
	private static final double SWIM_CEILING_CLEARANCE = 0.15;
	/** The way is looked along this far for a block hanging over it, in half blocks. */
	private static final int SWIM_CEILING_HALF_BLOCKS = 3;

	/**
	 * R9: the underside of the lowest block that hangs over the way through water within a block and a half ahead (the
	 * way itself has room under it), or infinity. In shallow water, near a bank and against anything, swimming holds the
	 * jump key, which lifts the body; under an overhang that puts the head against the block, which counts as being
	 * against something, which holds the key. f-random-rt, Galatea, random leg 2: a pond one block deep with a block
	 * hanging two above the water; the body bobbed against it for six seconds and four recoveries, where it passes
	 * freely with the head 0.15 lower.
	 */
	private static double swimCeiling(LocalPlayer player, FollowPath path, FollowPath.Projection projection) {
		net.minecraft.world.level.Level level = player.level();
		net.minecraft.core.BlockPos.MutableBlockPos pos = new net.minecraft.core.BlockPos.MutableBlockPos();
		double lowest = Double.POSITIVE_INFINITY;
		for (int i = 0; i <= SWIM_CEILING_HALF_BLOCKS; i++) {
			Vec3 p = path.pointAtDistance(projection.distance() + i * 0.5);
			int from = Mth.floor(p.y) + 1;
			for (int y = from; y <= from + 2; y++) {
				pos.set(Mth.floor(p.x), y, Mth.floor(p.z));
				net.minecraft.world.phys.shapes.VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
				if (!shape.isEmpty()) {
					lowest = Math.min(lowest, y + shape.min(net.minecraft.core.Direction.Axis.Y));
					break;
				}
			}
		}
		return lowest;
	}

	/** Ladder and vine control: hold jump to go up, let go to slide down, and steer toward the exit. */
	/**
	 * Off the top (or the foot) of a climb: on the ground at the end of the climb section, with no more climbing after it. The
	 * climb control steers for that end and stops pushing a few hundredths short of it, and the route's projection stays on the
	 * climb section until the player is past it, so the climb never handed over: on Galatea the player stood at the top of
	 * three ladders in a row, two seconds each, until navigation's stall check replanned.
	 */
	private static boolean isClimbFinished(LocalPlayer player, PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		int segment = projection.segment();
		if (!player.onGround() || player.onClimbable() || segment + 1 >= path.size()) {
			return false;
		}
		if (segment + 1 < path.size() - 1 && path.segmentType(segment + 1) == MoveType.CLIMB) {
			return false;
		}
		Vec3 end = path.point(segment + 1);
		double dx = end.x - s.x;
		double dz = end.z - s.z;
		return dx * dx + dz * dz < CLIMB_FINISHED_SQUARED && Math.abs(s.y - end.y) < CLIMB_FINISHED_HEIGHT;
	}

	/** Sections back from the route's progress looked through for the climb a player still on a vine hasn't finished. */
	private static final int CLIMB_TOP_LOOKBACK = 3;
	/** A climb's top is reached with the feet this close below it: the ledge can be stepped onto from there. */
	private static final double CLIMB_TOP_REACHED = 0.05;

	private Controls climb(LocalPlayer player, PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		int segment = projection.segment();
		// On the approach the climb is the next segment, so that's the one to line up with.
		int climbSegment = path.segmentType(segment) == MoveType.CLIMB || segment + 1 >= path.size() - 1 ? segment : segment + 1;
		// Still on the vine, below the top of the climb just passed: that climb isn't done. The last rung and the ledge it leads
		// to are in one column, so the route's progress moves on to the ledge's section while the player is a block or more
		// below it, and the section after that is no climb to go for: walking towards it took the player off the vine 0.09
		// blocks short of the top, and down twenty (galatea-20261202 tour-06, ev18-god).
		if (s.climbing && path.segmentType(segment) != MoveType.CLIMB) {
			for (int i = segment - 1; i >= Math.max(0, segment - CLIMB_TOP_LOOKBACK); i--) {
				if (path.segmentType(i) == MoveType.CLIMB) {
					if (s.y < path.point(i + 1).y - CLIMB_TOP_REACHED) {
						climbSegment = i;
					}
					break;
				}
			}
		}
		Vec3 end = path.point(Math.min(climbSegment + 1, path.size() - 1));
		Vec3 start = path.point(climbSegment);
		double toStartX = start.x - s.x;
		double toStartZ = start.z - s.z;
		// Close enough to the ladder counts as on it. Waiting for the route projection to catch up left the player hanging there.
		// So does being on it already, in its block, however far from the middle: on Galatea a player who came at a vine at an
		// angle caught it half a block up, but 0.47 from the middle still counted as approaching, which holds no jump, and slid
		// back down, again and again, until navigation gave the climb up.
		boolean onStart = player.onClimbable() && Mth.floor(s.x) == Mth.floor(start.x) && Mth.floor(s.z) == Mth.floor(start.z);
		boolean arrived = toStartX * toStartX + toStartZ * toStartZ < CLIMB_ARRIVED_SQUARED || onStart;
		boolean approaching = climbSegment > segment && !arrived;
		Vec3 target = approaching ? start : end;
		// Judge direction by the whole climb, not the next rung, or the jump key drops out at every rung along the way.
		Vec3 climbEnd = end;
		for (int i = climbSegment + 1; i < path.size() - 1 && path.segmentType(i) == MoveType.CLIMB; i++) {
			climbEnd = path.point(i + 1);
		}
		boolean goingUp = !approaching && climbEnd.y > s.y + 0.05;
		// A climb section that also moves a block across goes from one column to the next, which a hold on the first can't do.
		boolean across = Math.abs(end.x - start.x) > 0.5 || Math.abs(end.z - start.z) > 0.5;
		// At the top of a climb, still on it, with the ledge it leads to next: over onto that.
		if (approaching && !s.onGround && player.onClimbable() && path.segmentType(climbSegment) != MoveType.CLIMB) {
			return offClimbTop(player, s, start);
		}
		// The same on a climb's last section when it moves a block across, from the vine onto the ledge beside it: the plain
		// control below let go of jump once level with the ledge's top, short of the ledge, and the player came down a block
		// (galatea-20261202 tour-06 in fix19-god, a second lost to a jump back up).
		boolean lastClimb = climbSegment + 1 >= path.size() - 1 || path.segmentType(climbSegment + 1) != MoveType.CLIMB;
		if (!approaching && across && lastClimb && !s.onGround && player.onClimbable() && end.y > s.y - CLIMB_EXIT_RISE) {
			return offClimbTop(player, s, end);
		}
		Controls onLadder = approaching ? null : climbFacingLadder(player, s, start, goingUp, across);
		if (onLadder != null) {
			return onLadder;
		}

		double dx = target.x - s.x;
		double dz = target.z - s.z;
		double distance = Math.sqrt(dx * dx + dz * dz);
		// Tiny offsets make for a meaningless direction, and chasing one sends the camera spinning. Hold the view until there's a real one.
		float yaw = distance < CLIMB_AIM_MIN_DISTANCE ? player.getYRot() : (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
		float next = steerYaw(player, yaw, Math.sqrt(s.vx * s.vx + s.vz * s.vz));
		// Air drag is weak, so without braking the player drifts right off a vine. Stop pushing in time, and push back if needed.
		double closing = distance < 0.05 ? 0.0 : (s.vx * dx + s.vz * dz) / distance;
		double drift = closing * (s.onGround ? 1.2 : 10.0);
		boolean brake = drift > distance + 0.05;
		// Holding jump is what climbs; pushing only brings the player back to the middle. With nothing to push into, a push
		// from the middle walks the player off the column (see wayIn).
		boolean push = !brake && distance > CLIMB_CENTER_TOLERANCE;
		return new Controls(next, push, brake, false, false, goingUp, false);
	}

	/**
	 * exp/quality: on a climbable, with the route going on below the player, the climbing control's keys are tried on the
	 * simulator for two ticks first. A push that runs into something (and so lifts the body) is let go of, and the player
	 * slides down at the climbable's 0.15 a tick, keys up, until the push goes through without touching.
	 *
	 * The game lifts a body on a climbable that runs into something at 0.2 a tick. In the vine shaft by Galatea's Lake Dock
	 * the way out is a walk a block sideways at the shaft's foot, through an opening 2 high. The climbing control (the step
	 * off a climb's top, here) pressed toward it from 0.85 above the floor, the head hit the block over the opening, and the
	 * body rose 2 blocks in 16 ticks: 24 times in ad2-tours, 89 s, never out (ng4-long's long-13 the same).
	 */
	private Controls noLiftGoingDown(LocalPlayer player, PhysicsSimulator sim, PhysicsSimulator.State s, FollowPath path,
		FollowPath.Projection projection, Controls c) {
		if (c.jump() || !(c.forward() || c.back() || c.left() || c.right()) || s.onGround || !player.onClimbable()) {
			return c;
		}
		Vec3 next = path.point(Math.min(projection.segment() + 1, path.size() - 1));
		if (next.y >= s.y - 0.05) {
			return c;
		}
		PhysicsSimulator.State test = new PhysicsSimulator.State();
		test.copyFrom(s);
		for (int tick = 0; tick < 2; tick++) {
			sim.step(test, c);
			if (test.horizontalCollision || test.climbing && test.vy > 0.0) {
				climbPushesHeld++;
				return new Controls(c.yaw(), false, false, false, false, false, false);
			}
		}
		return c;
	}

	/** exp/quality: pushes held back going down a climbable because they would have run into something (for the trip log). */
	private int climbPushesHeld;

	public int takeClimbPushesHeld() {
		int n = climbPushesHeld;
		climbPushesHeld = 0;
		return n;
	}

	/**
	 * From the top of a climb, still on the ladder or vine, over onto the ledge it leads to. The keys go the way the ledge is
	 * from the first tick, as the view is this tick (forward, back and the sideways keys, eight ways), while the view turns
	 * towards it at its usual rate; and while still on the climb and not yet above the ledge's top by CLIMB_EXIT_RISE, jump is
	 * held, which goes on climbing.
	 *
	 * The plain climb control walked forward only, towards the ledge, holding no jump. Turning from the vine's wall to the
	 * ledge takes the view several ticks, and for those the push went into the wall or along it while the player, holding
	 * nothing up, sank: on Galatea (galatea-20261202 tour-06) it was over the ledge only once below its top, slid down the
	 * ledge's side and fell twenty blocks. From the top of that vine the ledge is 0.4 of a block one way and 0.25 the other,
	 * three ticks of the right keys.
	 */
	private Controls offClimbTop(LocalPlayer player, PhysicsSimulator.State s, Vec3 ledge) {
		double dx = ledge.x - s.x;
		double dz = ledge.z - s.z;
		double distance = Math.sqrt(dx * dx + dz * dz);
		float yaw = distance < CLIMB_AIM_MIN_DISTANCE ? player.getYRot() : (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
		float next = steerYaw(player, yaw, Math.sqrt(s.vx * s.vx + s.vz * s.vz));
		double sin = Mth.sin(next * Mth.DEG_TO_RAD);
		double cos = Mth.cos(next * Mth.DEG_TO_RAD);
		double ahead = dz * cos - dx * sin;
		double leftward = dx * cos + dz * sin;
		double cut = distance * CLIMB_EXIT_KEY_SHARE;
		boolean up = s.y < ledge.y + CLIMB_EXIT_RISE;
		return new Controls(next, ahead > cut, ahead < -cut, leftward > cut, leftward < -cut, up, false);
	}

	/** A key is held for each way the ledge is at least this share of its distance: sin 22.5 degrees, so eight ways. */
	private static final double CLIMB_EXIT_KEY_SHARE = 0.383;
	/** Getting off the top of a climb, jump is held (climbing on) until the feet are this far above the ledge's top. */
	private static final double CLIMB_EXIT_RISE = 0.3;

	/**
	 * On a ladder, or a vine on a wall: face what it is fixed to, push into it, and keep to its middle with the sideways keys.
	 * Null when the climb is up something with no side to push into (a vine hanging free, twisting vines, scaffolding), which
	 * keeps the older control (climb).
	 *
	 * The older control looked at the middle of the ladder's column and walked towards it. From a tenth of a block to one
	 * side that is a look along the wall, and from the other side a look back the other way, so the view swung through half
	 * a turn each time the player drifted across the middle, and the walking went along the wall instead of into the
	 * ladder. Against a wall that only looked bad. The double ladder up from the Forge in the Dwarven Mines stands free in
	 * the copied map, with nothing behind it to stop the drift, and the player came off it eight blocks up.
	 */
	private Controls climbFacingLadder(LocalPlayer player, PhysicsSimulator.State s, Vec3 column, boolean goingUp, boolean across) {
		net.minecraft.core.BlockPos at = net.minecraft.core.BlockPos.containing(column.x, s.y + 0.1, column.z);
		net.minecraft.core.Direction in = wayIn(player, at, across);
		if (in == null) {
			at = at.above();
			in = wayIn(player, at, across);
			if (in == null) {
				return null;
			}
		}
		float next = steerYaw(player, in.toYRot(), Math.sqrt(s.vx * s.vx + s.vz * s.vz));
		double offX = at.getX() + 0.5 - s.x;
		double offZ = at.getZ() + 0.5 - s.z;
		// How far the middle of the ladder is to the player's left, and how far further in, as the view will be this tick.
		double sin = Mth.sin(next * Mth.DEG_TO_RAD);
		double cos = Mth.cos(next * Mth.DEG_TO_RAD);
		double leftward = offX * cos + offZ * sin;
		double inward = offZ * cos - offX * sin;
		boolean facing = Math.abs(Mth.wrapDegrees(in.toYRot() - next)) < LADDER_FACING_DEGREES;
		// Pushing into a ladder climbs it, so on the way down the push is only for when the player has come away from it.
		boolean push = goingUp || inward > LADDER_AWAY_BLOCKS;
		return new Controls(next, push, false, facing && leftward > LADDER_CENTRE_TOLERANCE, facing && leftward < -LADDER_CENTRE_TOLERANCE, goingUp, false);
	}

	/**
	 * Which way to face to push into what the ladder or vine at this block hangs on, or null when nothing there hangs on a
	 * side. A ladder faces away from what it is fixed to, so the way in is the opposite of its facing. A vine names each side
	 * it hangs on, and can hang on several: the one nearest the way the player already looks, so the view turns least.
	 *
	 * Vines used to get the control for a free-standing column: walk towards the middle of the column, holding the view while
	 * it was within a quarter block. Pushing on with the view held walked the player across the vine and off the far side,
	 * and the view swung round each time to come back, so the player went up two or three blocks, came off and slid down.
	 * On Galatea that was every vine climb on the way to the southeast meadow, three in one walk; each one failed made the
	 * route go round, and the walk went far off to the north, 2.65 times the distance, "it went to the left when it should
	 * have just kept going straight". Facing the wall the vine is on, the push goes into the wall, as on a ladder.
	 *
	 * Only straight up or down a vine, though (across false). Where the climb section moves a block across, from a ledge
	 * onto the vine beside it, holding against the first column's wall kept the player standing on the ledge, waiting to
	 * slide down a vine it was not on, until navigation gave up (Galatea, the southwest house's vine tree); that needs the
	 * walk across to the next column. Ladders keep this control either way, as they always have.
	 */
	private static net.minecraft.core.Direction wayIn(LocalPlayer player, net.minecraft.core.BlockPos at, boolean across) {
		net.minecraft.world.level.block.state.BlockState state = player.level().getBlockState(at);
		if (state.getBlock() instanceof net.minecraft.world.level.block.LadderBlock) {
			return state.getValue(net.minecraft.world.level.block.LadderBlock.FACING).getOpposite();
		}
		if (across || !(state.getBlock() instanceof net.minecraft.world.level.block.VineBlock)) {
			return null;
		}
		net.minecraft.core.Direction best = null;
		float bestTurn = Float.MAX_VALUE;
		for (net.minecraft.core.Direction side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
			// A vine keeps its face when what it hung on is gone, held up by the vine above. Pushing into that face walks the
			// player off the vine: on Galatea a leaf beside a vine had gone, and the player stepped off onto the ledge beyond
			// and stood there pushing on until navigation gave the climb up and went another way. Only a face with something
			// solid behind it is a wall; with none, the vine is climbed as one hanging free.
			net.minecraft.core.BlockPos behind = at.relative(side);
			if (player.level().getBlockState(behind).getCollisionShape(player.level(), behind).isEmpty()) {
				continue;
			}
			if (state.getValue(net.minecraft.world.level.block.VineBlock.getPropertyForFace(side))) {
				float turn = Math.abs(Mth.wrapDegrees(side.toYRot() - player.getYRot()));
				if (turn < bestTurn) {
					bestTurn = turn;
					best = side;
				}
			}
		}
		return best;
	}

	/** The sideways keys only count once the view is this close to facing the ladder; before that left and right mean something else. */
	private static final float LADDER_FACING_DEGREES = 45.0F;
	private static final double LADDER_CENTRE_TOLERANCE = 0.08;
	private static final double LADDER_AWAY_BLOCKS = 0.2;

	/** Plain path following with rule-based jumps. Also the fallback when no MPC plan is safe. */
	private Controls pursuit(PhysicsSimulator simulator, PhysicsSimulator.State s, float yaw, FollowPath path, FollowPath.Projection projection) {
		boolean expert = isExpert();
		Controls intoLanding = expert ? fallIntoLanding(s, yaw, path, projection) : null;
		if (intoLanding != null) {
			return intoLanding;
		}
		float heading = pursuitYaw(s.x, s.z, s.vx, s.vz, path, projection);
		float next = expert
			? yaw + CameraController.nextYawRate(yaw, yawRate, heading, Math.sqrt(s.vx * s.vx + s.vz * s.vz), config.maxTurnDegreesPerTick, config.walkTurn())
			: limitTurn(yaw, heading, config.maxTurnDegreesPerTick);
		int nextStrafe = expert ? MovementOptimizer.chooseStrafe(Mth.wrapDegrees(heading - next), strafe) : 0;
		boolean strafeLeft = nextStrafe < 0;
		boolean strafeRight = nextStrafe > 0;
		int segment = projection.segment();
		MoveType type = path.segmentType(segment);
		boolean jump = false;
		Controls noJump = new Controls(next, true, false, strafeLeft, strafeRight, false, true);
		if (s.inWater) {
			jump = true;
		} else if (s.onGround) {
			double toEdge = path.distanceAtPoint(segment + 1) - projection.distance();
			double rise = path.point(segment + 1).y - s.y;
			// Jump timing scales with real speed, because a fast player covers the approach in fewer ticks than the climb takes.
			int riseTicks = profile == null || rise <= 0.0 ? 2 : Math.max(2, profile.ticksToRise(rise));
			double trigger = Math.max(1.1, Math.sqrt(s.vx * s.vx + s.vz * s.vz) * riseTicks + 0.3);
			boolean atObstacle = type == MoveType.JUMP_UP && rise > stepHeight() && toEdge < trigger;
			// Near a planned jump, the final tick before the edge is the one that carries furthest.
			boolean nextIsGap = segment + 1 < path.size() - 1 && path.segmentType(segment + 1) == MoveType.GAP_JUMP;
			jump = atObstacle || (type == MoveType.GAP_JUMP || nextIsGap) && simulator.wouldLeaveGround(s, noJump);
		}
		return new Controls(next, true, false, strafeLeft, strafeRight, jump, true);
	}

	/**
	 * Falling down a drop: steer for where the drop lands, and stop pushing, or push back, in time to come down on it. Null
	 * when not falling down a drop.
	 *
	 * Pursuit aims a block or more along the route, and from the top of a long drop that is past the landing. Into water
	 * that was the land beside the water: on Galatea, with the god potion, the player stepped off a fourteen-block drop into
	 * a pool, pursuit held forward towards the shore beyond it the whole way down, and the player came down on the bank a
	 * block and a half past the water and lost health. The keys are chosen from the way the player looks now, so they push
	 * the right way while the view is still turning.
	 */
	private Controls fallIntoLanding(PhysicsSimulator.State s, float yaw, FollowPath path, FollowPath.Projection projection) {
		int segment = projection.segment();
		MoveType type = path.segmentType(segment);
		if (s.onGround || s.inWater || s.vy >= 0.0 || type != MoveType.DROP && type != MoveType.SWIM || segment + 1 >= path.size()) {
			return null;
		}
		Vec3 landing = path.point(segment + 1);
		if (landing.y > s.y - FALL_AIM_DEPTH) {
			return null;
		}
		double dx = landing.x - s.x;
		double dz = landing.z - s.z;
		double distance = Math.sqrt(dx * dx + dz * dz);
		double closing = distance < 0.05 ? 0.0 : (s.vx * dx + s.vz * dz) / distance;
		// Air drag is weak: what speed there is carries about ten ticks' worth further.
		boolean overshooting = closing * 10.0 > distance + 0.05;
		float view = distance < CLIMB_AIM_MIN_DISTANCE ? yaw : (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
		float next = yaw + CameraController.nextYawRate(yaw, yawRate, view, Math.sqrt(s.vx * s.vx + s.vz * s.vz), config.maxTurnDegreesPerTick, config.walkTurn());
		double wantX = overshooting ? -s.vx : dx;
		double wantZ = overshooting ? -s.vz : dz;
		if (!overshooting && distance <= CLIMB_CENTER_TOLERANCE || wantX * wantX + wantZ * wantZ < 1.0E-8) {
			return new Controls(next, false, false, false, false, false, false);
		}
		// Which keys push that way, with the view where it will be this tick: positive is to the right.
		double relative = Math.toRadians(Mth.wrapDegrees((float) (Mth.atan2(wantZ, wantX) * Mth.RAD_TO_DEG) - 90.0F - next));
		double ahead = Math.cos(relative);
		double right = Math.sin(relative);
		return new Controls(next, ahead > FALL_KEY_SHARE, ahead < -FALL_KEY_SHARE, right < -FALL_KEY_SHARE, right > FALL_KEY_SHARE, false, false);
	}

	/** A drop counts as one to steer down into once its landing is this far below the player. */
	private static final double FALL_AIM_DEPTH = 2.0;
	/** How much of a key's way the wanted push must lie along for that key to be pressed (cos and sin of about 67 degrees). */
	private static final double FALL_KEY_SHARE = 0.38;

	private double stepHeight() {
		return profile == null ? 0.6 : profile.stepHeight;
	}

	/**
	 * Expert steering target. The look point moves further ahead with speed, so turns start before the corner arrives, but it
	 * stops short once the path has bent too far, since the straight line beyond that runs through whatever it's bending around.
	 */
	static float routeHeading(double x, double z, double vx, double vz, FollowPath path, FollowPath.Projection projection, float lookScale) {
		double speed = Math.sqrt(vx * vx + vz * vz);
		double lookahead = Math.max(1.2, speed * LOOKAHEAD_TICKS) * lookScale;
		// Look as far along the route as a straight line stays close to it. Being measured from geometry, this changes
		// smoothly as the player moves, where a limit that switched on at each corner would make the aim point jump.
		double tolerance = CHORD_TOLERANCE + speed * CHORD_TOLERANCE_PER_SPEED;
		double previousToVertex = 0.0;
		double previousDeviation = 0.0;
		for (int vertex = projection.segment() + 1; vertex < path.size(); vertex++) {
			double toVertex = path.distanceAtPoint(vertex) - projection.distance();
			if (toVertex <= 0.0) {
				continue;
			}
			double deviation = chordDeviation(x, z, path, projection.segment() + 1, vertex);
			if (deviation > tolerance) {
				double blend = (tolerance - previousDeviation) / Math.max(1.0E-6, deviation - previousDeviation);
				lookahead = Math.min(lookahead, Math.max(MIN_LOOKAHEAD, previousToVertex + (toVertex - previousToVertex) * blend));
				break;
			}
			if (toVertex >= lookahead) {
				break;
			}
			previousToVertex = toVertex;
			previousDeviation = deviation;
		}
		// Never aim past the bottom of a real drop. What comes after is on another level, and in a stairwell shaft it lies
		// beside the player horizontally: aiming there steered the player off the lip of the shaft and round the stairs.
		// Nor past the top of a jump up onto a ledge, for the same reason the other way up: on a zigzag climb the route beyond
		// the ledge doubles back overhead, so the look-ahead point came out a third of a block from the player standing below,
		// and the heading swung round with every step they took (Mushroom Desert, circling on a block instead of jumping).
		// And not past the bottom of a smaller drop either, when it is a drop the route means (not a slope walked down). In a
		// chain of drops the steering has to head for each ledge in turn. Aiming on round the corner in the Hub's stairwell
		// took the player off the first ledge straight towards the hole the second drop goes down: a four-block fall where
		// the route makes it one block and then three, so every plan that carried on was unsafe and the only one left was a
		// jump clean over the hole.
		int dropEnd = -1;
		for (int vertex = projection.segment() + 1; vertex < path.size(); vertex++) {
			double toVertex = path.distanceAtPoint(vertex) - projection.distance();
			if (toVertex > lookahead + MIN_AIM_STEPS * MIN_AIM_STEP_BLOCKS) {
				break;
			}
			if (toVertex > 0.0 && (path.point(vertex - 1).y - path.point(vertex).y >= AIM_DROP_BLOCKS || path.risesOntoLedge(vertex - 1)
				|| path.fallsOntoLedge(vertex - 1))) {
				dropEnd = vertex;
				break;
			}
		}
		double aimLimit = dropEnd < 0 ? Double.POSITIVE_INFINITY : path.distanceAtPoint(dropEnd) - projection.distance();
		Vec3 target = path.pointAtDistance(projection.distance() + Math.min(lookahead, aimLimit));
		// An aim point right beside the player swings wildly with every small movement, which spins the camera. Keep it at arm's length.
		for (int step = 0; step < MIN_AIM_STEPS && square(target.x - x) + square(target.z - z) < MIN_AIM_DISTANCE * MIN_AIM_DISTANCE; step++) {
			lookahead += MIN_AIM_STEP_BLOCKS;
			if (lookahead > aimLimit) {
				// The destination itself is where to aim: pushing past it steered the player sideways off the last ledge in
				// Deep Caverns, onto the edge of the goal block and into the pit beside it.
				if (dropEnd == path.size() - 1) {
					break;
				}
				// At arm's length the same way the drop (or the jump up) goes, rather than further along a route that turns
				// away on the other level.
				Vec3 top = path.point(dropEnd - 1);
				Vec3 bottom = path.point(dropEnd);
				double hx = bottom.x - top.x;
				double hz = bottom.z - top.z;
				double length = Math.sqrt(hx * hx + hz * hz);
				if (length > 1.0E-6) {
					target = new Vec3(bottom.x + hx / length * MIN_AIM_DISTANCE, bottom.y, bottom.z + hz / length * MIN_AIM_DISTANCE);
				}
				break;
			}
			target = path.pointAtDistance(projection.distance() + lookahead);
		}
		double dx = target.x - x;
		double dz = target.z - z;
		if (dx * dx + dz * dz < 1.0E-6) {
			return (float) (Mth.atan2(vz, vx) * Mth.RAD_TO_DEG) - 90.0F;
		}
		return (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
	}

	/**
	 * Where the view points while falling down one of the route's drops: the drop's own direction, from its top to its foot,
	 * the same all the way down. NaN when not falling down a drop.
	 *
	 * Over the foot of a drop the steering heading is no use to the view. The aim point is the foot itself, a few tenths of a
	 * block away, or the route beyond it once the player is matched past the foot, and it flicks between the two with every
	 * small drift: falling twenty blocks into a pond on Galatea the view swung 290 degrees round and 290 back. The drop's
	 * direction is fixed, it is the way the player is moving, so W stays down and sprint with it, and it is where the aim was
	 * near the top of the drop anyway. Facing the way the route goes on from the foot instead turned the view in mid-air at
	 * every drop with a corner at the bottom, the keys pushed sideways to it and let go of W, and the Dwarven gates lost 1.3 s.
	 * Only a drop straight down, with no direction of its own, takes the route's direction on from the foot.
	 */
	static float fallViewHeading(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		if (s.onGround || s.inWater || s.climbing || s.vy >= 0.0) {
			return Float.NaN;
		}
		int segment = projection.segment();
		int foot = -1;
		// The drop the player is over: the section they are matched to, or the one before it once they are matched past its foot.
		for (int k = segment; k >= Math.max(0, segment - 1) && foot < 0; k--) {
			if (k + 1 >= path.size()) {
				continue;
			}
			MoveType type = path.segmentType(k);
			Vec3 top = path.point(k);
			Vec3 bottom = path.point(k + 1);
			if ((type == MoveType.DROP || type == MoveType.SWIM) && top.y - bottom.y >= AIM_DROP_BLOCKS && s.y > bottom.y + FALL_VIEW_MIN_HEIGHT
				&& square(bottom.x - s.x) + square(bottom.z - s.z) < FALL_VIEW_REACH * FALL_VIEW_REACH) {
				foot = k + 1;
			}
		}
		if (foot < 0) {
			return Float.NaN;
		}
		Vec3 bottom = path.point(foot);
		Vec3 top = path.point(foot - 1);
		double hx = bottom.x - top.x;
		double hz = bottom.z - top.z;
		if (hx * hx + hz * hz < FALL_VIEW_MIN_LEAD * FALL_VIEW_MIN_LEAD) {
			Vec3 on = path.pointAtDistance(path.distanceAtPoint(foot) + FALL_VIEW_AHEAD);
			hx = on.x - bottom.x;
			hz = on.z - bottom.z;
		}
		if (hx * hx + hz * hz < 1.0E-6) {
			return Float.NaN;
		}
		return (float) (Mth.atan2(hz, hx) * Mth.RAD_TO_DEG) - 90.0F;
	}

	/** The view turns for the route beyond a drop's foot only while the player is at least this far above the foot. */
	private static final double FALL_VIEW_MIN_HEIGHT = 1.0;
	/** ... and within this far of it across: a player who came over the lip at a run is often two blocks wide of the line. */
	private static final double FALL_VIEW_REACH = 3.0;
	/** For a drop straight down: how far along the route beyond the foot the view takes its direction from. */
	private static final double FALL_VIEW_AHEAD = 2.0;
	/** Nearer than this across, a drop (or the route beyond its foot) gives no direction. */
	private static final double FALL_VIEW_MIN_LEAD = 0.5;

	/**
	 * Where the view should point: the steering heading the walker will have a few ticks from now, worked out from the spot
	 * they will have reached along the route (keeping how far to the side of it they are now).
	 *
	 * The camera eases round, so it trails whatever it chases: by about 30 degrees through an ordinary bend when it chased the
	 * walker's present heading. The walker can only go exactly where the view points, so the keys had to make the difference
	 * up, W+A into every left bend and W+D out of it. Chasing the heading that is coming, the view starts into a bend before
	 * the walker reaches it and straightens before the walker leaves it, and stays within about 10 degrees of the way the
	 * walker is going with no change to how gently it turns. Looking ahead uses the route, so it adds no noise; making the
	 * camera follow faster instead was tried on paper and passes every small jump of the heading into the view, and adding
	 * the heading's rate of change overshoots at the end of each bend.
	 *
	 * It never looks past a change of level or the last block of the route, where the heading belongs to somewhere the walker
	 * isn't yet (see routeHeading), and standing still it is just the walker's heading.
	 */
	static float viewHeading(double x, double z, double vx, double vz, FollowPath path, FollowPath.Projection projection, float lookScale, float walkingHeading) {
		double lead = Math.sqrt(vx * vx + vz * vz) * VIEW_LEAD_TICKS;
		double from = projection.distance();
		double to = Math.min(from + lead, path.length() - MIN_AIM_DISTANCE);
		for (int vertex = projection.segment() + 1; vertex < path.size() && path.distanceAtPoint(vertex) - VIEW_LEAD_MARGIN < to; vertex++) {
			if (path.point(vertex - 1).y - path.point(vertex).y >= AIM_DROP_BLOCKS || path.risesOntoLedge(vertex - 1) || path.fallsOntoLedge(vertex - 1)) {
				to = path.distanceAtPoint(vertex) - VIEW_LEAD_MARGIN;
				break;
			}
		}
		if (to - from < MIN_VIEW_LEAD_BLOCKS) {
			return walkingHeading;
		}
		Vec3 here = path.pointAtDistance(from);
		Vec3 there = path.pointAtDistance(to);
		FollowPath.Projection ahead = new FollowPath.Projection(path.segmentAtDistance(to, projection.segment()), to, projection.lateral());
		return routeHeading(x + there.x - here.x, z + there.z - here.z, vx, vz, path, ahead, lookScale);
	}

	/**
	 * How far ahead of the walker the view looks, in ticks of travel. Development aid: PATHWALKER_VIEW_LEAD=ticks changes it,
	 * and 0 turns it off, for comparing runs.
	 */
	private static final double VIEW_LEAD_TICKS = viewLeadTicks(System.getenv("PATHWALKER_VIEW_LEAD"), 4.0);
	/** Below this the look ahead changes nothing worth a second heading calculation. */
	private static final double MIN_VIEW_LEAD_BLOCKS = 0.1;
	/** How far short of a change of level the look ahead stops. */
	private static final double VIEW_LEAD_MARGIN = 0.5;

	private static double viewLeadTicks(String override, double normal) {
		if (override != null) {
			try {
				return Math.max(0.0, Double.parseDouble(override.trim()));
			} catch (NumberFormatException ignored) {
				// Keep the normal figure.
			}
		}
		return normal;
	}

	/** Furthest any route point between the player and a later point lies from the straight line joining them. */
	private static double chordDeviation(double x, double z, FollowPath path, int firstVertex, int endVertex) {
		Vec3 end = path.point(endVertex);
		double dx = end.x - x;
		double dz = end.z - z;
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-6) {
			return 0.0;
		}
		double worst = 0.0;
		for (int i = firstVertex; i < endVertex; i++) {
			Vec3 point = path.point(i);
			worst = Math.max(worst, Math.abs((point.x - x) * dz - (point.z - z) * dx) / length);
		}
		return worst;
	}

	/** Aim point moves further ahead at higher speed, which cuts corners smoothly and keeps momentum. */
	static float pursuitYaw(double x, double z, double vx, double vz, FollowPath path, FollowPath.Projection projection) {
		double speed = Math.sqrt(vx * vx + vz * vz);
		double lookahead = Math.max(1.0, speed * 7.0);
		// Don't aim far past a sharp corner: the straight line to that point runs through the wall the path bends around.
		for (int vertex = projection.segment() + 1; vertex < path.size() - 1; vertex++) {
			double toVertex = path.distanceAtPoint(vertex) - projection.distance();
			if (toVertex >= lookahead) {
				break;
			}
			if (path.turnAngleAt(vertex) > SHARP_TURN_DEGREES) {
				lookahead = Math.max(toVertex + CORNER_OVERSHOOT, 0.3);
				break;
			}
		}
		Vec3 target = path.pointAtDistance(projection.distance() + lookahead);
		double dx = target.x - x;
		double dz = target.z - z;
		if (dx * dx + dz * dz < 1.0E-6) {
			return (float) (Mth.atan2(vz, vx) * Mth.RAD_TO_DEG) - 90.0F;
		}
		return (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
	}

	static float limitTurn(float yaw, float desired, float maxTurn) {
		return yaw + Mth.clamp(Mth.wrapDegrees(desired - yaw), -maxTurn, maxTurn);
	}

	public List<Vec3> predictedTrajectory() {
		return predictedTrajectory;
	}

	/** Read-only landing of exactly the rollout currently exposed for display. */
	public Vec3 predictedLanding() {
		return predictedTrajectory == landingTrajectory ? visualLanding : null;
	}

	public String activePlan() {
		return activePlan;
	}

	public String mode() {
		return mode;
	}

	public int candidatesEvaluated() {
		return candidatesEvaluated;
	}

	public double lastCorrectionBlocks() {
		return lastCorrectionBlocks;
	}

	public double lastPredictionError() {
		return lastPredictionError;
	}

	public double meanPredictionError() {
		return predictionErrorSamples == 0 ? 0.0 : predictionErrorSum / predictionErrorSamples;
	}

	public double maxPredictionError() {
		return predictionErrorMax;
	}

	public double meanLongRangeError() {
		return longRangeSamplesTaken == 0 ? 0.0 : longRangeErrorSum / longRangeSamplesTaken;
	}

	public double meanLandingError() {
		return landingSamples == 0 ? 0.0 : landingErrorSum / landingSamples;
	}

	public int landingSamples() {
		return landingSamples;
	}

	/** The movement planner's time this trip, all its plans together. */
	public double planMillisTotal() {
		return planNanos / 1.0E6;
	}

	public double meanPlanMillis() {
		return planSamples == 0 ? 0.0 : planNanos / planSamples / 1.0E6;
	}

	public int serverCorrections() {
		return serverCorrections;
	}

	public int impulses() {
		return impulses;
	}

	public PhysicsCalibrator calibrator() {
		return calibrator;
	}
}
