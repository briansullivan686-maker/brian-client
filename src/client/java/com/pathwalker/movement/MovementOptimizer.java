package com.pathwalker.movement;

import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.MoveType;
import com.pathwalker.navigation.WorldScanner;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Model-predictive control. Every tick it simulates a set of input strategies over the prediction horizon, throws out any
 * that fall, hit a hazard or take a damaging landing, and plays the first tick of whichever gets furthest along the path.
 * The horizon grows with speed so the controller can still see far enough ahead to brake in time.
 *
 * <p>Expert mode steers through the simulated camera and picks movement keys to cover any difference, and it commits to a
 * strategy unless another is clearly better. The v2 and v1 strategy sets are kept for side-by-side comparison.
 */
public final class MovementOptimizer {
	private enum JumpMode { NEVER, NOW, HOLD, AT_EDGE }
	/**
	 * COAST and BRAKE let go of the keys, or hold back, for slowTicks and then run on again.
	 *
	 * RUN_THEN_COAST runs for slowTicks and then lets go. Only its first tick is ever played, since the plan is made again every
	 * tick, but it shows that running on now is safe as long as the player eases off later. Without it, any plan at full speed
	 * that overshoots something far ahead, such as one step too many down a hillside, would rule out moving at all.
	 * With no ticks, in the air only, it lets go at once: that is what "one tick more, then let go" from the tick before
	 * becomes, and without it the same plan won every tick and the player never let go (see the constructor).
	 *
	 * WALK_UP climbs a step at walking pace: it lets go of forward for slowTicks (which ends a sprint, as in the game) and
	 * then walks on without the sprint key. A sprint jump throws the player forward at take-off, and on a staircase with
	 * short treads that carried them into the next riser before they were a block up: on the Deep Caverns ascent most
	 * wall contacts were exactly that, at the second tick of the jump.
	 *
	 * STOP holds back for slowTicks and then stays off the keys for good. It is to slowing what RUN_THEN_COAST is to running:
	 * COAST and BRAKE go back to a flat-out sprint afterwards, so at the top of a chain of drops each one was ruled out for a
	 * fall many ticks later, further down the chain, that the next plans would never have made. At the lip of the Hub's
	 * spiral stairwell that left a jump off the edge as the only plan counted safe; it sailed over the step below and the
	 * player had to turn round (2 spins). STOP shows that slowing down now is safe as long as the player doesn't then charge on.
	 */
	private enum KeyMode { FORWARD, FORWARD_RIGHT, FORWARD_LEFT, COAST, BRAKE, RUN_THEN_COAST, WALK_UP, STOP, RUN_THEN_BRAKE, BACK_UP }

	private record Candidate(float yawBias, KeyMode keys, JumpMode jump, int slowTicks, float lookScale) {
		Candidate(float yawBias, KeyMode keys, JumpMode jump, int slowTicks) {
			this(yawBias, keys, jump, slowTicks, 1.0F);
		}

		String label() {
			String slow = slowTicks > 0 ? Integer.toString(slowTicks) : "";
			String look = lookScale == 1.0F ? "" : String.format(" x%.1f", lookScale);
			return jump + "/" + keys + slow + (yawBias == 0.0F ? "" : String.format(" %+.0f", yawBias)) + look;
		}

		boolean isSlowing() {
			return keys == KeyMode.COAST || keys == KeyMode.BRAKE || keys == KeyMode.STOP;
		}
	}

	/** overshoot: the plan comes down on a drop well above its bottom, sailing over the hole, or on the rim beside it. */
	private record Outcome(double score, double penalty, boolean overshoot) {
		static final Outcome UNSAFE = new Outcome(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, false);

		boolean safe() {
			return score != Double.NEGATIVE_INFINITY;
		}
	}

	/** Camera and key state carried through a simulation, so each step knows how the real controls would respond. */
	public static final class Steering {
		public float yaw;
		public float rate;
		/** Which of the eight key directions is held, as chooseKeys numbers them. */
		public int keys;

		void set(float yaw, float rate, int keys) {
			this.yaw = yaw;
			this.rate = rate;
			this.keys = keys;
		}
	}

	/**
	 * gain: how far along the route the best of all the plans weighed (before commitment) gets over the horizon, from where
	 * the player is now, in the score's own blocks (progress, penalties taken off). Under a block over the whole horizon on
	 * the ground means no plan sees a way on from here.
	 */
	public record Plan(Controls controls, List<Vec3> predicted, Vec3 landing, String label, double score, int evaluated, boolean braking, double gain) {}

	private static final float[] YAW_BIASES = {0.0F, -8.0F, 8.0F, -20.0F, 20.0F, -40.0F, 40.0F};
	private static final float[] BRAKE_BIASES = {0.0F, -20.0F, 20.0F};
	private static final int[] COAST_TICKS = {2, 5, 10};
	private static final int[] BRAKE_TICKS = {3, 6};
	/** How long a STOP holds back before letting go: not at all (a plain coast to rest), or long enough to kill a sprint in the air. */
	private static final int[] STOP_BRAKE_TICKS = {0, 3, 6};
	/** Development aid: PATHWALKER_STOP=0 leaves the STOP candidates out, to compare runs with and without them on the same code. */
	private static final boolean STOP_ENABLED = !"0".equals(System.getenv("PATHWALKER_STOP"));
	// Development switches, each on unless its PATHWALKER_ variable is 0, so a gate run can measure what one change is worth:
	// the cost of landing below the route's level, slowing having to beat the best plan before commitment, letting go when
	// a brake would throw the player back, and the cost of a landing stopped against a wall.
	private static final boolean JUMP_BACK_ENABLED = !"0".equals(System.getenv("PATHWALKER_JUMP_BACK"));
	private static final boolean SLOW_TOP_ENABLED = !"0".equals(System.getenv("PATHWALKER_SLOW_TOP"));
	private static final boolean BRAKE_LETGO_ENABLED = !"0".equals(System.getenv("PATHWALKER_BRAKE_LETGO"));
	private static final boolean BLOCKED_LANDING_ENABLED = !"0".equals(System.getenv("PATHWALKER_BLOCKED_LANDING"));
	private static final boolean WATER_LANDING_ENABLED = !"0".equals(System.getenv("PATHWALKER_WATER_LANDING"));
	/**
	 * A tick on the ground counts as on the rim of a drop only with something under the player's feet (F016). Minecraft
	 * moves a player up or down before it moves them across, so on the tick they walk off a lip they still count as on the
	 * ground, past the lip with nothing under them. On Galatea's ledge above the shaft into water every plan that stepped
	 * off at a walk was charged as walking along the rim for that one tick and called a miss, and the planner jumped
	 * straight up instead, to hang in the air while it lined up: 12 ticks lost.
	 */
	private static final boolean RIM_SUPPORT_ENABLED = !"0".equals(System.getenv("PATHWALKER_RIM_SUPPORT"));
	/**
	 * A plan to run and then let go can be followed through on the ground (F016). Letting go at once on the ground is
	 * otherwise left out, as it could win every tick and stand the player still, so a plan chosen as "one tick more, then let
	 * go" was gone the tick after, when letting go was all that was left of it. On Galatea's ledge above the shaft into water
	 * the only plans left were running on, which carried the player past the water, and a jump straight up. Allowed only
	 * after such a plan and while the player is still moving.
	 */
	private static final boolean COAST_ON_ENABLED = !"0".equals(System.getenv("PATHWALKER_COAST_ON"));
	/**
	 * A step into a hole (F018): at the lip of a drop, nearly still, a plan can walk a tick or two (no sprint) and then brake,
	 * and once it has started, braking goes on. Under Speed VIII one tick of a sprint covers 0.44 of a block, more than the
	 * 0.4 a body has to spare in a one-block hole, and every plan offered went on running or coasting after its first tick:
	 * on the tick after the step Minecraft still counts the player as on the ground, so a body that reaches the far side of
	 * the hole steps up onto it. At Galatea's lake dock the player stood 0.02 of a block onto the rim of the one-block shaft
	 * down to the water, every plan that moved crossed it, and stopping won until a replan.
	 */
	private static final boolean NUDGE_ENABLED = !"0".equals(System.getenv("PATHWALKER_NUDGE"));
	/** Walking ticks a step into a hole may take before it brakes; 0 is the brake that carries one on. */
	private static final int[] NUDGE_TICKS = {0, 1, 2};
	/** A step into a hole starts only from slower than this (blocks a tick). */
	private static final double NUDGE_MAX_SPEED = 0.15;
	/**
	 * Development aid: PATHWALKER_STEER_VARIANTS=0 leaves out the driving candidates that aim a few degrees to one side or look
	 * nearer or further ahead, so the camera only ever chases the one continuous heading. For measuring how much of the view's
	 * left-right flicking comes from the planner switching between them.
	 */
	private static final boolean STEER_VARIANTS = !"0".equals(System.getenv("PATHWALKER_STEER_VARIANTS"));
	/**
	 * Development aid: PATHWALKER_KEYS=forward goes back to always holding W, with A or D added at most, so the walker can only
	 * go within 45 degrees of where the view points. For comparing against walking with all eight key directions.
	 */
	private static final boolean EIGHT_WAY_KEYS = !"forward".equals(System.getenv("PATHWALKER_KEYS"));
	private static final float[] LEGACY_YAW_BIASES = {0.0F, -10.0F, 10.0F, -25.0F, 25.0F};
	/** Steering variants: a few degrees to one side of the route heading, held for the first ticks of a plan. */
	private static final float[] EXPERT_BIASES = {0.0F, -6.0F, 6.0F, -14.0F, 14.0F};
	private static final float[] EXPERT_LOOK_SCALES = {1.0F, 0.6F, 1.5F};
	private static final float[] EASE_OFF_BIASES = {0.0F, -6.0F, 6.0F};
	/** A single tick is a nudge: just enough to step off an edge onto the ledge right below, even at Speed VIII. */
	private static final int[] EASE_OFF_TICKS = {1, 2, 4, 8};
	private static final long TIME_BUDGET_NANOS = 12_000_000L;
	/** Ticks simulated past a plan's end on the ground to see how far running on gets (runOnTravel). */
	private static final int RUN_ON_TICKS = 6;
	/** Running on: forward along the route, no jump. */
	private static final Candidate RUN_ON = new Candidate(0.0F, KeyMode.FORWARD, JumpMode.NEVER, 0);
	/**
	 * The planner's real budget is work, not time: candidates stop being tried once this many simulation steps have been
	 * taken, with half as much again for braking and coasting. About 12 ms on the development machine (4 to 5.5
	 * microseconds a step). Cutting by time made the choice depend on how fast the machine happened to be that tick, so
	 * the same route went differently from run to run; cutting by steps gives every machine the same choice.
	 */
	private static final int STEP_BUDGET = 2400;
	/** Normal play only: a safety cap on top, for machines far slower than expected. Benchmarks don't use it. */
	private static final long SAFETY_EXTRA_NANOS = 2 * TIME_BUDGET_NANOS;
	/**
	 * Benchmarks only: ignore the safety time cap, so nothing about a run depends on the machine's speed. The step budget
	 * still applies, so a benchmark evaluates exactly the candidates normal play does.
	 */
	private static volatile boolean deterministic;

	public static void setDeterministic(boolean on) {
		deterministic = on;
	}
	private static final int MAX_LANDING_TICKS = 80;
	private static final int LEGACY_HORIZON = 16;
	/** Distance a player slides per unit of stored speed with no keys held, on ordinary ground and in the air. */
	private static final double GROUND_STOP_FACTOR = 1.2;
	private static final double AIR_STOP_FACTOR = 3.0;
	private static final double ARRIVAL_SLIDE_ALLOWED = 0.5;
	private static final double ARRIVAL_SLIDE_COST = 12.0;
	private static final Candidate BASELINE = new Candidate(0.0F, KeyMode.FORWARD, JumpMode.AT_EDGE, 0);

	/** A new strategy has to beat the current one by this many blocks of progress. Stops flip-flopping between near-ties. */
	private static final double SWITCH_MARGIN = 0.15;
	/** Just enough to ignore rounding-level differences when choosing when to jump. */
	private static final double JUMP_TIMING_MARGIN = 0.02;
	/** Ticks to hold a strategy before even a clearly better one may replace it, unless the current one becomes unsafe. */
	private static final int MIN_COMMIT_TICKS = 3;
	/**
	 * Within MIN_COMMIT_TICKS, a plan this many blocks of progress better than the kept one replaces it anyway. The hold is
	 * there to stop the view wobbling between near-equal aims, not to keep a plan clearly worse: on the Deep Caverns a two-tick
	 * old commitment to holding jump made the player hop off a bump with a plan 4.4 better in hand (23 ticks in the air).
	 */
	private static final double COMMIT_OVERRIDE_MARGIN = 1.0;
	/**
	 * Development aid: PATHWALKER_COMMIT_AGE=0 goes back to the commitment's age counting only ticks with the very same
	 * candidate. A change of jump timing or coast length then restarted the count, so the hold never ran out: on the Dwarven
	 * long-02 drop a coast was kept for five ticks in the air with running on 6 to 8 blocks better, as RUN_THEN_COAST and
	 * RUN_THEN_COAST8 took turns. On, the age counts ticks on the same steering, and COMMIT_OVERRIDE_MARGIN applies.
	 */
	private static final boolean COMMIT_AGE_ENABLED = !"0".equals(System.getenv("PATHWALKER_COMMIT_AGE"));
	private static final double COMMIT_RELEASE_PENALTY = 0.25;
	private static final double BRAKE_HOLD_MARGIN = 0.3;
	private static final double BRAKE_START_MARGIN = 0.4;
	private static final int BRAKE_COOLDOWN_TICKS = 8;
	private static final double STOPPED_SPEED = 0.05;
	private static final double LOW_LANDING_COST = 3.0;
	/** Of a jump back up's flight, the share of its distance lost against running on: in the air a sprinter keeps about half the speed. */
	private static final double JUMP_BACK_UP_SHARE = 0.5;
	/** How far over a step below the route a landing may be before only a jump gets back up (jumpBackUpCost). */
	private static final double JUMP_BACK_UP_SLACK = 0.05;
	private static final double HIGH_LANDING_COST = 1.5;
	private static final double HIGH_LANDING_SLACK = 0.5;
	/** On a walking stretch the route's height is a straight line between its ends, so real slopes need room either side of it. */
	private static final double WALK_LANDING_SLACK = 1.5;
	private static final double WALK_HIGH_LANDING_COST = 3.0;
	private static final double HEAD_BUMP_COST = 0.6;
	/** How far a predicted move must keep clear of a hazard, to allow for the prediction drifting. */
	private static final double HAZARD_MARGIN = 0.3;
	/** Speed along the route, blocks a tick, below which a player against a wall counts as blocked (futureTravel). */
	private static final double BLOCKED_ALONG_SPEED = 0.05;
	/** Ticks of travel before a gap's take-off point from which an early jump is allowed again (isRunUpToGap). */
	private static final double TAKE_OFF_FREE_TICKS = 2.0;
	private static final double ESCAPE_TICK_COST = 0.3;
	/** Forward+strafe is 45 degrees off forward, so halfway between them is 22.5. The gap either side stops it chattering. */
	private static final float STRAFE_ENTER_DEGREES = 25.0F;
	private static final float STRAFE_EXIT_DEGREES = 19.0F;
	/** A key direction is kept while the need is within this of it: 3 degrees past halfway to the next one. */
	private static final float KEY_HOLD_DEGREES = 25.5F;
	/** Small enough never to outweigh real speed, large enough to break ties in favour of the calmer option. */
	private static final double TURN_ACCEL_COST = 0.004;
	/** What steering away from the continuous default costs: per degree of offset, and per unit of log look-ahead scale. */
	private static final double OFFSET_COST_PER_DEGREE = 0.012;
	/** Ground a player needs between landing from a hop and taking off across a gap, for the run-up rule. */
	private static final double RUN_UP_ROOM_BLOCKS = 1.5;
	/** A jump up whose take-off is this close counts as a step to climb, so the walking-pace candidates are tried. */
	private static final double STEP_AHEAD_BLOCKS = 2.5;
	/** Extra cost of running into a wall on a climb, where contact throws the speed away and the next take-off with it. */
	private static final double CLIMB_CONTACT_COST = 0.5;
	private static final double LOOK_SCALE_COST = 0.2;
	private static final double KEY_CHANGE_COST = 0.02;
	private static final double JUMP_COST = 0.08;

	private final List<Candidate> driving = new ArrayList<>();
	private final List<Candidate> slowing = new ArrayList<>();
	private final List<Candidate> legacyDriving = new ArrayList<>();
	private final List<Candidate> legacySlowing = new ArrayList<>();
	private final List<Candidate> expertDriving = new ArrayList<>();
	private final List<Candidate> expertSlowing = new ArrayList<>();
	private final PathWalkerConfig config;
	private final Steering steering = new Steering();
	private final PhysicsSimulator.State runOnState = new PhysicsSimulator.State();
	private final int[] runOnUnsafeCounts = new int[5];
	/** For the plan dump: the last rollout's run-on ticks and its credit for travel after the horizon. */
	private int lastRunOnTicks;
	private double lastFutureTravel;
	private Candidate previousBest = BASELINE;
	private int committedTicks;
	/**
	 * The chosen plan's controls tick by tick over its horizon (tick 0 is the one played), from its last rollout: E13 plays
	 * the next few as the run-in to a planned trajectory where the ground ahead isn't plain walking. Empty when nothing was chosen.
	 */
	private List<Controls> chosenControls = List.of();
	/** While the chosen plan is rolled out once more, its controls go here. */
	private List<Controls> recording;
	private int ticksSinceSlowing = BRAKE_COOLDOWN_TICKS;
	private Vec3 landingScratch;
	/** Why options were ruled out on the last plan: below the route, hazard, off the route, fall too far, world not loaded. */
	private final int[] unsafeCounts = new int[5];
	/** The rollout began within the hazard margin and hasn't cleared it yet; escapingInside, it began touching the hazard. */
	private boolean escaping;
	private boolean escapingInside;
	private double hazardMargin = HAZARD_MARGIN;
	private int jumpTried;
	/** This plan is on the walking stretch that leads straight into a jump across a gap. */
	private boolean runUpToGap;
	/** A one-block step up is here or just ahead. */
	private boolean stepAhead;
	/** The player is sprinting as this plan is made: letting go first to end a sprint (WALK_UP) only means anything then. */
	private boolean sprintingNow;
	/** The player is in the air as this plan is made: letting go at once (RUN_THEN_COAST with no ticks) is offered only then. */
	private boolean airborneNow;
	/** The last plan ran and then let go, and its run is over: letting go now is following it (see COAST_ON_ENABLED). */
	private boolean coastingOn;
	/** The last plan was a step into a hole (NUDGE_ENABLED): its brake may carry on, whatever the speed. */
	private boolean nudgeStarted;
	/** Nearly still on the ground at the lip of a drop: a step into the hole may start here (NUDGE_ENABLED). */
	private boolean nudgeFromHere;
	/** On the ground in under the ledge of the jump up ahead: a plan may step back out first (KeyMode.BACK_UP). */
	private boolean backUpFromHere;
	/**
	 * Still on the ground after stepping back out from under a ledge (the last plan was a BACK_UP, or the walk up that
	 * follows one): the walk up holding jump that the step back was for may be chosen on its own (WALK_UP, see
	 * BACK_UP_WALK_ENABLED), though the jump up ahead is no one-block step.
	 */
	private boolean afterBackUp;
	/**
	 * Nearly still on the ground at the take-off of a jump up taller than a step (more than STEP_RISE): the walk up holding
	 * jump (WALK_UP) may be chosen here as after a step back (see SLOW_TAKEOFF_WALK_ENABLED).
	 */
	private boolean slowAtJumpUp;
	/** This plan may come to rest: see where plan() sets it. */
	private boolean stopAllowed;
	private double lastPenalty;
	private String lastSlowing = "-";
	private double bestJumpScore;

	/** A short summary of why the last plan ruled options out, for the failure trace. */
	/** For traces: how many jumping plans were tried and the best safe one's score. */
	public String jumpSummary() {
		return String.format(" [jumps %d best %s pen %.2f slow %s]", jumpTried, bestJumpScore == Double.NEGATIVE_INFINITY ? "unsafe" : String.format("%.2f", bestJumpScore),
			lastPenalty, lastSlowing);
	}

	/** Every option it tried was refused only for leaving the route: nothing in the way is dangerous. */
	public boolean onlyOffRoute() {
		return unsafeCounts[2] > 0 && unsafeCounts[0] == 0 && unsafeCounts[1] == 0 && unsafeCounts[3] == 0 && unsafeCounts[4] == 0;
	}

	public String unsafeSummary() {
		return String.format("low %d hazard %d offroute %d fall %d unloaded %d", unsafeCounts[0], unsafeCounts[1], unsafeCounts[2], unsafeCounts[3], unsafeCounts[4]);
	}

	public MovementOptimizer(PathWalkerConfig config) {
		this.config = config;
		for (float bias : YAW_BIASES) {
			for (JumpMode jump : JumpMode.values()) {
				driving.add(new Candidate(bias, KeyMode.FORWARD, jump, 0));
				if (jump == JumpMode.NEVER || jump == JumpMode.AT_EDGE) {
					driving.add(new Candidate(bias, KeyMode.FORWARD_RIGHT, jump, 0));
					driving.add(new Candidate(bias, KeyMode.FORWARD_LEFT, jump, 0));
				}
			}
		}
		// First in the expert list, so the step budget can never cut them off; isAllowed skips them wherever they don't apply.
		for (float bias : BRAKE_BIASES) {
			for (int ticks : STOP_BRAKE_TICKS) {
				expertSlowing.add(new Candidate(bias, KeyMode.STOP, JumpMode.NEVER, ticks));
			}
		}
		for (float bias : BRAKE_BIASES) {
			for (JumpMode jump : new JumpMode[] {JumpMode.NEVER, JumpMode.AT_EDGE}) {
				for (int ticks : COAST_TICKS) {
					slowing.add(new Candidate(bias, KeyMode.COAST, jump, ticks));
					expertSlowing.add(new Candidate(bias, KeyMode.COAST, jump, ticks));
				}
				for (int ticks : BRAKE_TICKS) {
					slowing.add(new Candidate(bias, KeyMode.BRAKE, jump, ticks));
					expertSlowing.add(new Candidate(bias, KeyMode.BRAKE, jump, ticks));
				}
			}
		}
		for (float bias : LEGACY_YAW_BIASES) {
			for (JumpMode jump : JumpMode.values()) {
				legacyDriving.add(new Candidate(bias, KeyMode.FORWARD, jump, 0));
				if (jump == JumpMode.NEVER || jump == JumpMode.AT_EDGE) {
					legacyDriving.add(new Candidate(bias, KeyMode.FORWARD_RIGHT, jump, 0));
				}
			}
			legacySlowing.add(new Candidate(bias, KeyMode.COAST, JumpMode.NEVER, 3));
		}
		for (float look : EXPERT_LOOK_SCALES) {
			for (float bias : EXPERT_BIASES) {
				for (JumpMode jump : JumpMode.values()) {
					expertDriving.add(new Candidate(bias, KeyMode.FORWARD, jump, 0, look));
				}
			}
		}
		for (float bias : EASE_OFF_BIASES) {
			for (JumpMode jump : new JumpMode[] {JumpMode.NEVER, JumpMode.AT_EDGE}) {
				for (int ticks : EASE_OFF_TICKS) {
					expertDriving.add(new Candidate(bias, KeyMode.RUN_THEN_COAST, jump, ticks));
				}
			}
		}
		// Letting go now, in the air. In the Dwarven Mines (tour-07 to the King) a gap jump planned to come down on the route
		// ran on every tick, as "one tick more, then let go" won each time, and came down on a block two higher, 1.4 blocks
		// past where it was meant to: it walked back down and jumped up again. With no key held the view makes no
		// difference to where the player goes, so one heading does.
		for (JumpMode jump : new JumpMode[] {JumpMode.NEVER, JumpMode.AT_EDGE}) {
			expertDriving.add(new Candidate(0.0F, KeyMode.RUN_THEN_COAST, jump, 0));
		}
		for (JumpMode jump : new JumpMode[] {JumpMode.HOLD, JumpMode.AT_EDGE}) {
			for (int ticks : new int[] {0, 1}) {
				expertDriving.add(new Candidate(0.0F, KeyMode.WALK_UP, jump, ticks));
			}
		}
		for (int ticks : NUDGE_TICKS) {
			expertDriving.add(new Candidate(0.0F, KeyMode.RUN_THEN_BRAKE, JumpMode.NEVER, ticks));
		}
		// Stepping back out from under a ledge for slowTicks, then walking up to it holding jump (KeyMode.BACK_UP, F017).
		for (int ticks : BACK_UP_TICKS) {
			expertDriving.add(new Candidate(0.0F, KeyMode.BACK_UP, JumpMode.HOLD, ticks));
		}
	}

	/**
	 * How many ticks a plan may step back out from under a ledge. A tick at walking pace is about a third of a block, and the
	 * body is never more than a block in under a ledge it can stand beneath.
	 */
	private static final int[] BACK_UP_TICKS = {1, 2, 3};

	/** Forgets the last strategy, so every trip starts the same way whatever came before it. */
	/**
	 * Time-budget figures for one trip: how many plans ran over TIME_BUDGET_NANOS, how many of those had candidates cut, and
	 * the slowest plan. In deterministic mode nothing is cut, but a plan that would have been still counts as over budget.
	 */
	private int plans;
	private int overBudget;
	private int cutPlans;
	private long slowestNanos;
	private long totalNanos;
	/** Simulation steps the rollouts have taken: this plan, and this trip in total. */
	private long steps;
	private long totalSteps;
	private long maxSteps;

	private void recordBudget(long nanos, boolean cut) {
		plans++;
		totalSteps += steps;
		maxSteps = Math.max(maxSteps, steps);
		totalNanos += nanos;
		slowestNanos = Math.max(slowestNanos, nanos);
		if (nanos > TIME_BUDGET_NANOS) {
			overBudget++;
		}
		if (cut) {
			cutPlans++;
		}
	}

	public void resetBudgetStats() {
		plans = 0;
		overBudget = 0;
		cutPlans = 0;
		slowestNanos = 0;
		totalNanos = 0;
		totalSteps = 0;
		maxSteps = 0;
	}

	public String budgetSummary() {
		return String.format("%d plans, mean %.2f ms, slowest %.1f ms, %d over the %d ms budget, %d cut short; steps mean %d max %d, %.0f ns a step", plans,
			plans == 0 ? 0.0 : totalNanos / 1.0E6 / plans, slowestNanos / 1.0E6, overBudget, TIME_BUDGET_NANOS / 1_000_000, cutPlans,
			plans == 0 ? 0 : totalSteps / plans, maxSteps, totalSteps == 0 ? 0.0 : (double) totalNanos / totalSteps);
	}

	/**
	 * For a replay (testing/Replay): carries on as if the plan with this label (as a trace writes it, without its score) had
	 * been the choice for the last ticks + 1 ticks, so commitment to it is what it was at that moment of the original run.
	 * A plan that jumped "now" is carried on as jumping at the edge, as plan() itself does. Whether the label was found.
	 */
	public boolean resume(String label, int ticks) {
		String wanted = label.startsWith("NOW/") ? "AT_EDGE/" + label.substring(4) : label;
		for (List<Candidate> list : List.of(expertDriving, expertSlowing, driving, slowing)) {
			for (Candidate candidate : list) {
				if (candidate.label().equals(wanted)) {
					previousBest = candidate;
					committedTicks = Math.max(0, ticks);
					ticksSinceSlowing = candidate.isSlowing() ? 0 : BRAKE_COOLDOWN_TICKS;
					return true;
				}
			}
		}
		return false;
	}

	public void reset() {
		previousBest = BASELINE;
		committedTicks = 0;
		ticksSinceSlowing = BRAKE_COOLDOWN_TICKS;
		landingScratch = null;
		escaping = false;
		escapingInside = false;
		hazardMargin = HAZARD_MARGIN;
		chosenControls = List.of();
	}

	/** The chosen plan's controls tick by tick, as the last plan() rolled it out (tick 0 is the one it returned). */
	public List<Controls> chosenControls() {
		return chosenControls;
	}

	/** Returns the best plan, or null when every strategy ends in an unsafe state. */
	public Plan plan(
		PhysicsSimulator simulator, MovementProfile profile, PhysicsSimulator.State current, double fallDistance,
		float yaw, float yawRate, int strafe, FollowPath path, int segment, Level level
	) {
		long planStart = System.nanoTime();
		steps = 0;
		long deadline = planStart + TIME_BUDGET_NANOS;
		boolean cutShort = false;
		java.util.Arrays.fill(unsafeCounts, 0);
		runUpToGap = isExpert() && isRunUpToGap(path, segment, current, profile);
		stepAhead = isExpert() && isStepAhead(path, segment, current);
		sprintingNow = current.sprinting;
		airborneNow = !current.onGround && !current.inWater && !current.climbing;
		coastingOn = COAST_ON_ENABLED && isExpert() && previousBest.keys() == KeyMode.RUN_THEN_COAST && previousBest.slowTicks() <= 1
			&& Math.sqrt(current.vx * current.vx + current.vz * current.vz) >= STOPPED_SPEED;
		// Only while it still has something to brake: at rest it would be standing still, and could win every tick.
		nudgeStarted = previousBest.keys() == KeyMode.RUN_THEN_BRAKE
			&& (!current.onGround || Math.sqrt(current.vx * current.vx + current.vz * current.vz) >= STOPPED_SPEED);
		nudgeFromHere = NUDGE_ENABLED && isExpert() && current.onGround && isDropAhead(path, segment)
			&& Math.sqrt(current.vx * current.vx + current.vz * current.vz) < NUDGE_MAX_SPEED;
		boolean followsBackUp = previousBest.keys() == KeyMode.BACK_UP || previousBest.keys() == KeyMode.WALK_UP && afterBackUp;
		afterBackUp = BACK_UP_WALK_ENABLED && UNDER_LEDGE_ENABLED && isExpert() && current.onGround && followsBackUp;
		jumpTried = 0;
		bestJumpScore = Double.NEGATIVE_INFINITY;
		PhysicsSimulator.State working = new PhysicsSimulator.State();
		boolean legacy = config.legacyController;
		boolean expert = isExpert();
		List<Candidate> drivingSet = legacy ? legacyDriving : expert ? expertDriving : driving;
		List<Candidate> slowingSet = legacy ? legacySlowing : expert ? expertSlowing : slowing;
		double speed = Math.sqrt(current.vx * current.vx + current.vz * current.vz);
		int horizon = legacy ? LEGACY_HORIZON : Mth.clamp(config.horizonTicks + (int) (speed * 10.0), 10, 40);
		double searchAhead = searchAhead(speed);
		backUpFromHere = UNDER_LEDGE_ENABLED && expert && current.onGround
			&& path.underLedge(path.project(current.x, current.y, current.z, segment, searchAhead), current.x, current.y, current.z) > 0.0;
		slowAtJumpUp = SLOW_TAKEOFF_WALK_ENABLED && expert && current.onGround && speed < SLOW_TAKEOFF_SPEED
			&& isTallJumpUpHere(path, segment, current);
		boolean wayOutHere = backUpFromHere || afterBackUp || slowAtJumpUp;

		Candidate best = null;
		Outcome bestOutcome = Outcome.UNSAFE;
		Outcome committedOutcome = Outcome.UNSAFE;
		int evaluated = 0;

		// The last winner goes first, so running out of time still leaves a good answer.
		boolean previousAvailable = drivingSet.contains(previousBest) && isAllowed(previousBest);
		if (previousAvailable) {
			committedOutcome = rollout(previousBest, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, null);
			bestOutcome = committedOutcome;
			best = bestOutcome.safe() ? previousBest : null;
			evaluated++;
		}
		Candidate sameSteeringBest = previousBest;
		Outcome sameSteeringOutcome = committedOutcome;
		List<Candidate> order = drivingSet;
		// Under a ledge, or just stepped back out from under one, the way out goes first (BACK_UP_FIRST).
		if (BACK_UP_FIRST_ENABLED && expert && wayOutHere) {
			order = new ArrayList<>(drivingSet.size());
			for (Candidate candidate : drivingSet) {
				if (candidate.keys() == KeyMode.BACK_UP || candidate.keys() == KeyMode.WALK_UP) {
					order.add(candidate);
				}
			}
			for (Candidate candidate : drivingSet) {
				if (candidate.keys() != KeyMode.BACK_UP && candidate.keys() != KeyMode.WALK_UP) {
					order.add(candidate);
				}
			}
		}
		for (Candidate candidate : order) {
			if (candidate.equals(previousBest) || !isAllowed(candidate)) {
				continue;
			}
			if (steps > STEP_BUDGET || !deterministic && System.nanoTime() > deadline + SAFETY_EXTRA_NANOS) {
				cutShort = true;
				break;
			}
			Outcome outcome = rollout(candidate, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, null);
			evaluated++;
			if (candidate.jump() == JumpMode.NOW || candidate.jump() == JumpMode.HOLD) {
				jumpTried++;
				if (outcome.safe()) {
					bestJumpScore = Math.max(bestJumpScore, outcome.score());
				}
			}
			if (outcome.score() > bestOutcome.score()) {
				bestOutcome = outcome;
				best = candidate;
			}
			if (expert && outcome.score() > sameSteeringOutcome.score() + JUMP_TIMING_MARGIN && sameSteering(candidate, previousBest)) {
				sameSteeringOutcome = outcome;
				sameSteeringBest = candidate;
			}
		}

		// The best of all the plans, before commitment narrows the choice. Slowing down has to beat this one: commitment can
		// keep a plan that is worse than the best, and a coast measured against that won with running on still clearly
		// better. In the Gold Mine the kept plan's look-ahead ended on the rim of a one-block drop, a coast beat it, and the
		// player coasted twice from 14.6 to 1.3 b/s with a plan 1.1 better in hand.
		Outcome topOutcome = SLOW_TOP_ENABLED ? bestOutcome : Outcome.UNSAFE;
		double topScore = bestOutcome.score();

		// Commitment: stick with the current steering unless another is clearly better, or the current plan is about to hit
		// something or go somewhere unsafe. Those have to release at once, or commitment just holds the player against a wall.
		// Jump timing stays free within it. It doesn't move the camera, and holding it back wastes run-up between gaps.
		// Judged against the alternative rather than in absolute terms: on rough ground every option grazes something, and an
		// absolute limit then releases the commitment every tick, so the view wobbles between near-equal left and right aims.
		double bestPenalty = bestOutcome.safe() ? bestOutcome.penalty() : 0.0;
		boolean committedStillGood = committedOutcome.safe() && committedOutcome.penalty() <= bestPenalty + COMMIT_RELEASE_PENALTY;
		boolean holdStillYoung = committedTicks < MIN_COMMIT_TICKS
			&& (!COMMIT_AGE_ENABLED || bestOutcome.score() < sameSteeringOutcome.score() + COMMIT_OVERRIDE_MARGIN);
		// A way out from under a ledge, or up from a slow take-off, isn't held back by commitment (WAY_OUT_FREE_ENABLED).
		boolean wayOutBest = WAY_OUT_FREE_ENABLED && expert && wayOutHere && best != null && bestOutcome.safe()
			&& (best.keys() == KeyMode.BACK_UP || best.keys() == KeyMode.WALK_UP);
		if (expert && previousAvailable && committedStillGood && !wayOutBest && !(best != null && sameSteering(best, previousBest))
			&& (holdStillYoung || bestOutcome.score() < sameSteeringOutcome.score() + SWITCH_MARGIN)) {
			best = sameSteeringBest;
			bestOutcome = sameSteeringOutcome;
		}

		// A brake or coast, once started, runs its course unless going again has become clearly better. Otherwise it
		// chatters between throttle and brake every other tick, which is slower than either one.
		if (expert && previousBest.isSlowing() && previousBest.slowTicks() > 1) {
			Candidate continuing = new Candidate(previousBest.yawBias(), previousBest.keys(), previousBest.jump(), previousBest.slowTicks() - 1, previousBest.lookScale());
			Outcome outcome = rollout(continuing, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, null);
			evaluated++;
			if (outcome.safe() && outcome.score() > bestOutcome.score() - BRAKE_HOLD_MARGIN) {
				best = continuing;
				bestOutcome = outcome;
			}
		}

		// Slowing down always looks slightly safer than committing, which would stall the bot if it could win outright.
		// So it only gets a turn when nothing else is safe, or when going fast and the best option still hits something.
		// In expert mode it also has to be clearly worth it, and can't start again right after the last one.
		double brakeGate = 0.2 + 0.25 * config.aggressiveness;
		boolean allowedByCooldown = !expert || ticksSinceSlowing >= BRAKE_COOLDOWN_TICKS;
		boolean considerSlowing = best == null || !legacy && speed > brakeGate && bestOutcome.penalty() > 0.25 && allowedByCooldown && !best.isSlowing();
		// Someone already stopped can't slow down any further, so coasting would just mean standing still. The exception is
		// waiting at a gap, where recovery needs the pause to take a run-up.
		if (expert && speed < STOPPED_SPEED && !isGapAhead(path, segment)) {
			considerSlowing = false;
		}
		// Going down a planned drop, landing costs make every safe plan look a little risky, so the bot kept coasting and
		// braking at the lip. If going on is safe, go: slowing is only for when nothing else is, or when the best plan clearly
		// misses, like sprinting clean over a one-block hole and landing on the stairs beyond it.
		if (expert && best != null && isDropAhead(path, segment)) {
			// A clear miss is worth checking whatever the speed: even at a walk, the best plan was a hop that sailed over the hole.
			// Not from a standstill, though: there slowing down only means standing still, which froze the bot on a Crimson ledge.
			considerSlowing = bestOutcome.overshoot() && !best.isSlowing() && speed >= STOPPED_SPEED;
		}
		lastPenalty = bestOutcome.safe() ? bestOutcome.penalty() : -1.0;
		lastSlowing = considerSlowing ? "tried" : "no";
		// Coming to rest is offered in two cases only. At a drop where the best plan sails over its landing, it lets the player
		// brake onto the step the route meant. In the air with nothing safe, it replaces the fall-back to plain pursuit. On
		// the ground with nothing safe it stays out: there the controller already holds still, and counts the ticks until
		// navigation replans, which a "safe" plan to stand still would put off for ever.
		stopAllowed = STOP_ENABLED && expert && (best == null
			? !current.onGround && !current.inWater && !current.climbing
			: isDropAhead(path, segment) && bestOutcome.overshoot());
		if (considerSlowing) {
			double margin = expert && best != null ? BRAKE_START_MARGIN : 0.0;
			for (Candidate candidate : slowingSet) {
				if (!isAllowed(candidate)) {
					continue;
				}
				if (steps > STEP_BUDGET * 3 / 2 || !deterministic && System.nanoTime() > deadline + TIME_BUDGET_NANOS / 2 + SAFETY_EXTRA_NANOS) {
					cutShort = true;
					break;
				}
				Outcome outcome = rollout(candidate, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, null);
				evaluated++;
				if (outcome.score() > Math.max(bestOutcome.score(), topOutcome.score()) + margin) {
					bestOutcome = outcome;
					best = candidate;
					margin = 0.0;
				}
			}
		}
		// Mid-air there is no stopping, and handing control to plain pursuit steered straight into the lava beside the landing.
		// The margin is a buffer for drift, not the hazard itself, so if nothing clears it, pick the best plan that clears the
		// hazard exactly.
		if (best == null && expert && !current.onGround && !current.inWater && !current.climbing) {
			hazardMargin = 0.0;
			for (Candidate candidate : drivingSet) {
				if (!isAllowed(candidate)) {
					continue;
				}
				Outcome outcome = rollout(candidate, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, null);
				evaluated++;
				if (outcome.score() > bestOutcome.score()) {
					bestOutcome = outcome;
					best = candidate;
				}
			}
			hazardMargin = HAZARD_MARGIN;
		}
		if (best == null) {
			chosenControls = List.of();
			recordBudget(System.nanoTime() - planStart, cutShort);
			return null;
		}
		ticksSinceSlowing = best.isSlowing() ? 0 : ticksSinceSlowing + 1;
		committedTicks = (COMMIT_AGE_ENABLED ? sameSteering(best, previousBest) : best.equals(previousBest)) ? committedTicks + 1 : 0;
		previousBest = best;
		List<Vec3> predicted = new ArrayList<>();
		landingScratch = null;
		recording = new ArrayList<>();
		rollout(best, simulator, profile, current, fallDistance, working, yaw, yawRate, strafe, path, segment, level, horizon, searchAhead, predicted);
		chosenControls = recording;
		recording = null;
		FollowPath.Projection projection = path.project(current.x, current.y, current.z, segment, searchAhead);
		steering.set(yaw, yawRate, strafe);
		Controls controls = controlsFor(best, 0, simulator, current, steering, path, projection, config, expert);
		// "Jump now" only means this tick. Carrying on with it would hold the key down and turn it into something else.
		if (best.jump() == JumpMode.NOW) {
			previousBest = new Candidate(best.yawBias(), best.keys(), JumpMode.AT_EDGE, best.slowTicks(), best.lookScale());
		}
		recordBudget(System.nanoTime() - planStart, cutShort);
		double gain = Math.max(topScore, bestOutcome.score()) - progress(path, projection, current);
		return new Plan(controls, predicted, landingScratch, best.label(), bestOutcome.score(), evaluated, best.isSlowing(), gain);
	}

	/** Where the route itself calls for a jump: up onto something or across a gap, here or on the next stretch. */
	private static boolean isJumpSegment(FollowPath path, int segment) {
		for (int s = segment; s <= segment + 1 && s < path.size() - 1; s++) {
			MoveType type = path.segmentType(s);
			if (type == MoveType.JUMP_UP || type == MoveType.GAP_JUMP) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether this walking section is the run-up to a jump across a gap: the next section is the gap jump, or walking sections
	 * are all that lie before one close enough that a hop started now would still be in the air at its take-off, or come down
	 * with no room left to run. The second case matters because a run-up is often more than one section: rounding a corner
	 * or centring a corridor leaves a short walking section before the take-off. On the Gold Mine's cliff climb the rule
	 * then didn't apply, the player hopped 1.4 blocks early with Jump Boost IV, fell short of a ledge three blocks up, and
	 * the turn-rounds that followed were counted as two spins.
	 *
	 * Only that close, though, even when the next section is the gap jump: a walking section can be long, and holding back
	 * every hop the whole length of it made the walker drop from hopping to running for no reason, which is slower without
	 * Jump Boost, and showed: "once the player gets to some nodes it cancels sprinting and jumping".
	 */
	private static boolean isRunUpToGap(FollowPath path, int segment, PhysicsSimulator.State s, MovementProfile profile) {
		if (path.segmentType(segment) != MoveType.WALK) {
			return false;
		}
		int last = path.size() - 1;
		double speed = Math.max(Math.sqrt(s.vx * s.vx + s.vz * s.vz), profile.bestMovePerTick());
		double reach = profile.airTicks(0.0) * speed + RUN_UP_ROOM_BLOCKS;
		for (int i = segment; i < last && path.segmentType(i) == MoveType.WALK; i++) {
			if (path.segmentType(i + 1) != MoveType.GAP_JUMP || i + 1 >= last) {
				continue;
			}
			Vec3 takeOff = path.point(i + 1);
			double dx = takeOff.x - s.x;
			double dz = takeOff.z - s.z;
			// The last ticks before the take-off point are the jump's, not the run-up's. Where lava is level with the floor, a
			// jump from the edge itself passes within the hazard margin, so only one a little before it is safe: on the Dwarven
			// Mines (king to forge) the player was 0.03 short of the take-off point when it had to commit, found nothing safe,
			// braked and took a run-up, 1.8 s.
			double free = speed * TAKE_OFF_FREE_TICKS;
			double distanceSquared = dx * dx + dz * dz;
			return distanceSquared <= reach * reach && distanceSquared > free * free;
		}
		return false;
	}

	/** A jump up of at most a block and a bit on this section, or one starting within STEP_AHEAD_BLOCKS on the next two. */
	private static boolean isStepAhead(FollowPath path, int segment, PhysicsSimulator.State s) {
		for (int i = segment; i <= segment + 2 && i < path.size() - 1; i++) {
			if (path.segmentType(i) != MoveType.JUMP_UP) {
				continue;
			}
			Vec3 from = path.point(i);
			Vec3 to = path.point(i + 1);
			if (to.y - from.y > 1.3) {
				continue;
			}
			double dx = from.x - s.x;
			double dz = from.z - s.z;
			if (i == segment || dx * dx + dz * dz <= STEP_AHEAD_BLOCKS * STEP_AHEAD_BLOCKS) {
				return true;
			}
		}
		return false;
	}

	/**
	 * At the take-off of a jump up taller than a step: matched to the jump itself, or to the section before it with its
	 * take-off within SLOW_TAKEOFF_REACH (measured flat).
	 */
	private static boolean isTallJumpUpHere(FollowPath path, int segment, PhysicsSimulator.State s) {
		for (int i = segment; i <= segment + 1 && i < path.size() - 1; i++) {
			if (path.segmentType(i) != MoveType.JUMP_UP) {
				continue;
			}
			Vec3 from = path.point(i);
			Vec3 to = path.point(i + 1);
			if (to.y - from.y <= STEP_RISE) {
				return false;
			}
			double dx = from.x - s.x;
			double dz = from.z - s.z;
			return i == segment || dx * dx + dz * dz <= SLOW_TAKEOFF_REACH * SLOW_TAKEOFF_REACH;
		}
		return false;
	}

	private static boolean isGapAhead(FollowPath path, int segment) {
		return path.segmentType(segment) == MoveType.GAP_JUMP || segment + 1 < path.size() - 1 && path.segmentType(segment + 1) == MoveType.GAP_JUMP;
	}

	private static boolean isDropAhead(FollowPath path, int segment) {
		return isFall(path, segment) || segment + 1 < path.size() - 1 && isFall(path, segment + 1);
	}

	/** Whether a section goes down a hole: a drop, or a fall into water from the land (fallsIntoWater). */
	private static boolean isFall(FollowPath path, int segment) {
		return path.segmentType(segment) == MoveType.DROP || fallsIntoWater(path, segment);
	}

	/**
	 * Whether a section is a fall into water from the land (FollowPath.fallsIntoWater). To the planner that is a drop, with a
	 * hole to go down and a rim beside it. On Galatea the lake dock is reached down a one-block-wide shaft into a pool 21
	 * blocks below, and with none of the drop rules for it the planner ran clean across the hole onto the far rim
	 * (fix28-god), where nothing said it had missed.
	 */
	private static boolean fallsIntoWater(FollowPath path, int segment) {
		return path.fallsIntoWater(segment);
	}

	private static boolean sameSteering(Candidate a, Candidate b) {
		return a.yawBias() == b.yawBias() && a.lookScale() == b.lookScale() && a.keys() == b.keys();
	}

	private boolean isExpert() {
		return config.expertMovement && !config.legacyController;
	}

	private static double searchAhead(double speed) {
		return Math.max(6.0, speed * 4.0);
	}

	private boolean isAllowed(Candidate candidate) {
		boolean early = candidate.jump() == JumpMode.NOW || candidate.jump() == JumpMode.HOLD;
		// On the run-up to a gap, the jump belongs at the edge. With Jump Boost IV an early hop spends about 20 ticks in the air,
		// where drag bled the speed from 0.40 to 0.15, and the player came down at the take-off too slow for the gap. The
		// rollout ends mid-air, so it never sees that. Over the Deep Caverns lava pools that meant nothing safe and a give-up.
		if (early && runUpToGap) {
			return false;
		}
		if (candidate.keys() == KeyMode.WALK_UP && !stepAhead
			&& !((afterBackUp || slowAtJumpUp) && candidate.jump() == JumpMode.HOLD && candidate.slowTicks() == 0)) {
			return false;
		}
		// Only a plan's first tick is played. Without a sprint to end, letting go first is just standing still for a tick, and
		// at a stair on Galatea's west hill that plan won every tick: the player stood at the foot of the step for 4 s.
		if (candidate.keys() == KeyMode.WALK_UP && candidate.slowTicks() > 0 && !sprintingNow) {
			return false;
		}
		if (candidate.keys() == KeyMode.STOP && !stopAllowed) {
			return false;
		}
		// On the ground letting go at once is braking without the brake, and it could win every tick as standing does above.
		if (candidate.keys() == KeyMode.RUN_THEN_BRAKE) {
			return NUDGE_ENABLED && (nudgeStarted || nudgeFromHere && candidate.slowTicks() > 0);
		}
		if (candidate.keys() == KeyMode.BACK_UP) {
			return backUpFromHere;
		}
		if (candidate.keys() == KeyMode.RUN_THEN_COAST && candidate.slowTicks() == 0 && !airborneNow && !coastingOn) {
			return false;
		}
		if (!STEER_VARIANTS && isExpert() && !candidate.isSlowing() && (candidate.yawBias() != 0.0F || candidate.lookScale() != 1.0F)) {
			return false;
		}
		return config.allowSprintJumping && !config.noSprintJumpsNow || !early;
	}

	private static final String[] UNSAFE_REASONS = {"too low", "hazard", "off route", "fall", "unloaded"};

	/**
	 * What a plan's penalty is made of, for the plan dump: the last simulated plan's penalty split by where it came from, and
	 * what made it an overshoot. A dump that gave only the total left a 4.6 charge on Galatea's ledge above the shaft into
	 * water (F016) to be guessed at.
	 */
	private static final String[] PENALTY_PARTS = {"edge", "low", "back", "high", "wrong", "lateral", "hit", "arrive", "escape"};
	private static final int PART_EDGE = 0, PART_LOW = 1, PART_BACK = 2, PART_HIGH = 3, PART_WRONG = 4, PART_LATERAL = 5, PART_HIT = 6,
		PART_ARRIVE = 7, PART_ESCAPE = 8;
	private final double[] penaltyParts = new double[PENALTY_PARTS.length];
	private String overshootWhy;

	private double charge(int part, double amount) {
		penaltyParts[part] += amount;
		return amount;
	}

	/**
	 * Development aid: while a list is set, every candidate plan() tries adds a line to it with its score, penalty and where it
	 * ends, or which safety check ruled it out and where. MovementController sets it for the ticks named in PATHWALKER_PLAN_DUMP.
	 */
	public void setDump(List<String> lines) {
		dump = lines;
	}

	private List<String> dump;

	private Outcome rollout(
		Candidate candidate, PhysicsSimulator simulator, MovementProfile profile, PhysicsSimulator.State start, double fallDistance,
		PhysicsSimulator.State s, float startYaw, float startRate, int startStrafe, FollowPath path, int startSegment, Level level, int horizon, double searchAhead, List<Vec3> trace
	) {
		if (dump == null) {
			return simulate(candidate, simulator, profile, start, fallDistance, s, startYaw, startRate, startStrafe, path, startSegment, level, horizon, searchAhead, trace);
		}
		int[] before = unsafeCounts.clone();
		long stepsBefore = steps;
		Outcome outcome = simulate(candidate, simulator, profile, start, fallDistance, s, startYaw, startRate, startStrafe, path, startSegment, level, horizon, searchAhead, trace);
		String end = String.format("after %d ticks at (%.2f %.2f %.2f) %s, then %.2f on", steps - stepsBefore - lastRunOnTicks, s.x, s.y, s.z, s.onGround ? "on ground" : "in air", lastFutureTravel);
		if (outcome.safe()) {
			StringBuilder parts = new StringBuilder();
			for (int i = 0; i < PENALTY_PARTS.length; i++) {
				if (Math.abs(penaltyParts[i]) >= 0.005) {
					parts.append(parts.length() == 0 ? " [" : " ").append(PENALTY_PARTS[i]).append(String.format(" %.2f", penaltyParts[i]));
				}
			}
			if (parts.length() > 0) {
				parts.append(']');
			}
			dump.add(String.format("%-30s score %6.2f pen %5.2f%s%s, %s", candidate.label(), outcome.score(), outcome.penalty(), parts,
				outcome.overshoot() ? " OVERSHOOT (" + overshootWhy + ")" : "", end));
		} else {
			String reason = "other";
			for (int i = 0; i < before.length; i++) {
				if (unsafeCounts[i] > before[i]) {
					reason = UNSAFE_REASONS[i];
				}
			}
			dump.add(String.format("%-30s UNSAFE (%s) %s", candidate.label(), reason, end));
		}
		return outcome;
	}

	private Outcome simulate(
		Candidate candidate, PhysicsSimulator simulator, MovementProfile profile, PhysicsSimulator.State start, double fallDistance,
		PhysicsSimulator.State s, float startYaw, float startRate, int startStrafe, FollowPath path, int startSegment, Level level, int horizon, double searchAhead, List<Vec3> trace
	) {
		boolean legacy = config.legacyController;
		boolean expert = isExpert();
		s.copyFrom(start);
		steering.set(startYaw, startRate, startStrafe);
		lastRunOnTicks = 0;
		lastFutureTravel = Double.NaN;
		int segment = startSegment;
		double penalty = 0.0;
		boolean overshoot = false;
		java.util.Arrays.fill(penaltyParts, 0.0);
		overshootWhy = null;
		double remainingBonus = 0.0;
		double safeFall = safeFall(profile);
		double peakY = start.y + Math.max(0.0, fallDistance);
		double penaltyScale = 1.5 - config.aggressiveness;
		// The continuous steering law is the default: pure pursuit to a look-ahead point whose distance grows with speed and
		// shrinks before corners, which corrects heading and drift smoothly by itself. The fixed offsets and look-ahead scales are
		// alternatives that pay for how far they move away from it, so they win only when they clearly help (round an
		// obstacle, more speed through a corner). Free before, they won near-ties on straight ground at random, -14 one tick and
		// +14 the next: the weave. Penalising a change from the last choice instead kept whatever offset had won, so the player
		// held an angle instead of coming back to the line; finer offsets only gave more near-ties to flip between.
		double smoothness = expert ? Math.abs(candidate.yawBias()) * OFFSET_COST_PER_DEGREE + Math.abs(Math.log(candidate.lookScale())) * LOOK_SCALE_COST : 0.0;
		FollowPath.Projection projection = path.project(s.x, s.y, s.z, segment, searchAhead);
		boolean wasColliding = start.horizontalCollision && !start.minorWanted;
		boolean recordedLanding = false;
		escaping = !legacy && WorldScanner.bodyTouchesHazard(level, start.x, start.y, start.z, hazardMargin);
		escapingInside = escaping && WorldScanner.bodyTouchesHazard(level, start.x, start.y, start.z);
		double takeoffAim = start.onGround ? Double.NaN : routeLandingLevel(path, startSegment);

		for (int tick = 0; tick < horizon; tick++) {
			float rateBefore = steering.rate;
			int keysBefore = steering.keys;
			Controls controls = controlsFor(candidate, tick, simulator, s, steering, path, projection, config, expert);
			if (recording != null) {
				recording.add(controls);
			}
			if (expert) {
				smoothness += Math.abs(steering.rate - rateBefore) * TURN_ACCEL_COST;
				if (steering.keys != keysBefore) {
					smoothness += KEY_CHANGE_COST;
				}
				if (controls.jump() && s.onGround) {
					smoothness += JUMP_COST;
				}
			}
			boolean wasGrounded = s.onGround;
			boolean wasInWater = s.inWater;
			double impactSpeed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
			steps++;
			int segmentBefore = segment;
			simulator.step(s, controls);
			projection = path.project(s.x, s.y, s.z, segment, searchAhead);
			segment = projection.segment();
			if (wasGrounded && !s.onGround) {
				takeoffAim = routeLandingLevel(path, segmentBefore);
			}
			if (trace != null) {
				trace.add(new Vec3(s.x, s.y, s.z));
			}
			peakY = Math.max(peakY, s.y);

			if (isUnsafe(simulator, s, path, projection, level, legacy, wasGrounded, peakY, safeFall)) {
				return Outcome.UNSAFE;
			}
			if (escaping) {
				penalty += charge(PART_ESCAPE, ESCAPE_TICK_COST);
			}
			if (s.inWater || s.climbing) {
				peakY = s.y;
			}
			if (!wasGrounded && s.onGround) {
				if (trace != null && !recordedLanding) {
					landingScratch = new Vec3(s.x, s.y, s.z);
					recordedLanding = true;
				}
				if (!legacy) {
					penalty += charge(PART_EDGE, edgePenalty(simulator, s) * penaltyScale);
				}
				if (expert) {
					penalty += charge(PART_LOW, Math.max(0.0, path.landingFloor(segment) - 0.8 - s.y) * LOW_LANDING_COST);
					penalty += charge(PART_BACK, jumpBackUpCost(takeoffAim, s, profile));
					takeoffAim = Double.NaN;
					// Landing on a drop but well above its bottom means overshooting the hole and coming down on whatever is beyond,
					// like the stairs past the one-block nook in the Hub's spiral stairwell, which then costs a turnaround.
					// Measured from the top of the drop, not its bottom: in a chain of drops, landing on the ledge where the next one
					// starts is exactly right, and counting it as an overshoot froze the bot at the top of a Crimson cliff.
					double tooHigh = path.segmentType(segment) == MoveType.DROP ? s.y - path.point(segment).y - HIGH_LANDING_SLACK : 0.0;
					if (tooHigh > 0.0) {
						penalty += charge(PART_HIGH, tooHigh * HIGH_LANDING_COST);
						overshoot = true;
						overshootWhy = "lands high, tick " + tick;
					}
					if (landsOnTheRim(path, segment, projection, s)) {
						overshoot = true;
						overshootWhy = "lands on the rim, tick " + tick;
					}
					// On level walking, coming down well above the route's own height at that spot means the jump has put the
					// player on another floor: with Jump Boost IV, a hop at a dip in front of the Barn landed on its loft, 5 blocks
					// over the route through the ground floor, and the player ran along the loft into the end wall.
					if (path.segmentType(segment) == MoveType.WALK) {
						double routeHeight = path.pointAtDistance(projection.distance()).y;
						penalty += charge(PART_HIGH, Math.max(0.0, s.y - routeHeight - WALK_LANDING_SLACK) * WALK_HIGH_LANDING_COST);
					}
				}
				peakY = s.y;
			} else if (s.onGround) {
				peakY = s.y;
			}
			// Coming down in water below where the route lands is as much a miss as coming down on the ground there, and slower
			// to get out of. By Galatea's bamboo pond a gap jump past a tree trunk was predicted to end in the pond 2.2 blocks
			// under its landing and still won, because a landing in water was never charged.
			if (expert && WATER_LANDING_ENABLED && !wasInWater && s.inWater && !s.onGround && !Double.isNaN(takeoffAim)) {
				penalty += charge(PART_LOW, Math.max(0.0, path.landingFloor(segment) - 0.8 - s.y) * LOW_LANDING_COST);
				penalty += charge(PART_BACK, jumpBackUpCost(takeoffAim, s, profile));
				takeoffAim = Double.NaN;
			}
			if (expert && s.onGround) {
				double wrong = wrongLevelCost(path, segment, projection, s);
				// Not the tick the player walks off the lip, still on the ground by Minecraft's order of moves with nothing under
				// them: that is going over the edge, not along the rim (RIM_SUPPORT_ENABLED).
				if (wrong > 0.0 && RIM_SUPPORT_ENABLED && !simulator.hasFloorUnder(s)) {
					wrong = 0.0;
				}
				penalty += charge(PART_WRONG, wrong);
				// Walking on past the lip, or along the rim beside the hole, misses a fall into water as surely as jumping over
				// it. Only a landing used to count, and at a drop braking is tried only for a miss: at Galatea's lake dock the
				// best plan ran across a one-block hole above a 21-block fall, nothing that stops over it was tried, and the
				// player jumped from the far rim. Not at a drop onto dry ground: at the start of Dwarven Mines king to forge,
				// beside a one-block step down, every plan "missed" it, braking was tried and a coast won (1.35 s, a stall),
				// where stepping down a stride later costs nothing.
				if (fallsIntoWater(path, segment) && wrong >= RIM_LANDING_COST) {
					overshoot = true;
					overshootWhy = String.format("on the rim of a fall into water, tick %d at (%.2f %.2f %.2f)", tick, s.x, s.y, s.z);
				}
			}

			boolean colliding = s.horizontalCollision && !s.minorWanted;
			if (colliding) {
				if (legacy) {
					penalty += charge(PART_HIT, 0.05);
				} else {
					penalty += charge(PART_HIT, 0.05 * penaltyScale);
					if (!wasColliding) {
						penalty += charge(PART_HIT, (0.3 + impactSpeed * 3.0) * penaltyScale);
						if (expert && stepAhead && !s.onGround && path.segmentType(segment) == MoveType.JUMP_UP) {
							penalty += charge(PART_HIT, CLIMB_CONTACT_COST * penaltyScale);
						}
					}
				}
			}
			wasColliding = colliding;
			// A head bump throws away the rest of the jump, so a hop under a low ceiling that the route doesn't call for costs extra.
			// Where the route does need a jump, up a step or across a gap, a bump is the price of getting there: costing it then
			// made every jumping option lose to not jumping at all, and the player stood stuck at the foot of the step.
			if (expert && s.ceilingHit && !isJumpSegment(path, segment)) {
				penalty += charge(PART_HIT, HEAD_BUMP_COST * penaltyScale);
			}
			if (projection.lateral() > 0.75) {
				penalty += charge(PART_LATERAL, (projection.lateral() - 0.75) * 0.3);
			}
			// Arriving means standing there. Passing the end's height in mid-air beside a hole isn't arriving, and a plan ended
			// early on that would never be followed down to where it really lands.
			if (projection.distance() >= path.length() - 0.5 && Math.abs(s.y - path.end().y) < 1.1 && (s.onGround || s.inWater)) {
				// Reaching the end sooner beats any amount of later movement, but not by arriving too fast to stop.
				if (legacy) {
					remainingBonus = (horizon - tick) * 0.5;
				} else {
					remainingBonus = (horizon - tick) * Math.max(0.5, profile.steadyMovePerTick());
					// Cost is per block of slide past the destination, so it stays meaningful at any speed.
					double arrivalSpeed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
					double slide = arrivalSpeed * (s.onGround ? GROUND_STOP_FACTOR : AIR_STOP_FACTOR);
					penalty += charge(PART_ARRIVE, Math.max(0.0, slide - ARRIVAL_SLIDE_ALLOWED) * ARRIVAL_SLIDE_COST * penaltyScale);
				}
				break;
			}
		}

		// On the ground, how far running on really gets: see runOnTravel. Arriving keeps the estimate, as running on past the end
		// means nothing there.
		lastRunOnTicks = 0;
		double futureTravel = legacy ? alongSpeed(s, path, projection) * 6.0
			: expert && s.onGround && remainingBonus == 0.0 ? runOnTravel(simulator, s, path, projection, level, searchAhead, safeFall)
			: futureTravel(s, path, projection, profile);
		lastFutureTravel = futureTravel;
		double jitter = !expert && Math.abs(Mth.wrapDegrees(steering.yaw - startYaw)) > 60.0 ? 0.03 : 0.0;
		double strafePenalty = candidate.keys() == KeyMode.FORWARD_RIGHT || candidate.keys() == KeyMode.FORWARD_LEFT ? 0.01 : 0.0;
		double score = (expert ? progress(path, projection, s) : projection.distance()) + futureTravel + remainingBonus - penalty - jitter - strafePenalty
			- smoothness;

		// A plan isn't safe just because the horizon ended mid-air: follow it through to the landing.
		if (!legacy && !s.onGround && !s.inWater && !s.climbing) {
			for (int extra = 0; extra < MAX_LANDING_TICKS; extra++) {
				Controls controls = controlsFor(candidate, horizon + extra, simulator, s, steering, path, projection, config, expert);
				boolean wasGrounded = s.onGround;
				steps++;
				simulator.step(s, controls);
				projection = path.project(s.x, s.y, s.z, segment, searchAhead);
				segment = projection.segment();
				peakY = Math.max(peakY, s.y);
				if (trace != null) {
					trace.add(new Vec3(s.x, s.y, s.z));
				}
				if (isUnsafe(simulator, s, path, projection, level, false, wasGrounded, peakY, safeFall)) {
					return Outcome.UNSAFE;
				}
				if (s.onGround || s.inWater || s.climbing) {
					if (trace != null && !recordedLanding) {
						landingScratch = new Vec3(s.x, s.y, s.z);
					}
					if (s.onGround) {
						double edge = charge(PART_EDGE, edgePenalty(simulator, s) * penaltyScale);
						score -= edge;
						penalty += edge;
						if (expert) {
							// Where the plan comes down hasn't cost it anything yet, because it was scored in the air. Down a chain of
							// drops that is the whole question: the player is committed from the moment they leave the ledge above, and
							// by the time a landing wide of the next hole was inside the horizon there was nothing left to choose.
							double wrong = charge(PART_WRONG, wrongLevelCost(path, segment, projection, s) * WRONG_LEVEL_LANDING_TICKS);
							score -= wrong;
							penalty += wrong;
							// And coming down below where the route lands costs what it does inside the horizon. On Galatea a diagonal
							// gap jump past a tree, taken a stride early, was predicted to end in a pit beside the trunk three blocks
							// under the ledge, and was still the best plan: nothing charged the low landing, as it came after the
							// horizon. Climbing out of the pit cost 2.9 s.
							double low = charge(PART_LOW, Math.max(0.0, path.landingFloor(segment) - 0.8 - s.y) * LOW_LANDING_COST);
							score -= low;
							penalty += low;
							double back = charge(PART_BACK, jumpBackUpCost(takeoffAim, s, profile));
							score -= back;
							penalty += back;
							if (landsOnTheRim(path, segment, projection, s)) {
								overshoot = true;
								overshootWhy = "lands on the rim after the horizon";
							}
							// Nor whether it comes down against a wall, stopped dead. Scored in the air, the plan still had all its speed.
							// On the Gold Mine's stairs a jump taken two ticks early came down at the foot of the next riser, as predicted,
							// instead of on top of it, and the hop up from a standstill took 20 ticks for a block. Not counted as a penalty:
							// when every plan lands there, as at the foot of a wall the route climbs, it is no reason to try slowing down.
							if (BLOCKED_LANDING_ENABLED && blockedOnLanding(s, path, projection)) {
								score -= profile.steadyMovePerTick() * BLOCKED_LANDING_TICKS;
							}
						}
					} else if (s.inWater && expert && WATER_LANDING_ENABLED) {
						// In water below where the route lands, as on the ground there: see the same check inside the horizon.
						double low = charge(PART_LOW, Math.max(0.0, path.landingFloor(segment) - 0.8 - s.y) * LOW_LANDING_COST)
							+ charge(PART_BACK, jumpBackUpCost(takeoffAim, s, profile));
						score -= low;
						penalty += low;
					}
					break;
				}
			}
		}
		return new Outcome(score, penalty, overshoot);
	}

	/**
	 * What a plan pays for each tick the player stands on a drop or a jump at the wrong level, where the route is in the air.
	 *
	 * Position along the route is measured flat, so both of these looked like progress, and a plan that ended there scored
	 * the same as one that did the thing properly. The planner couldn't tell them apart until nothing was left but a bad way
	 * out, and which it got came down to a few hundredths of a block.
	 *
	 * Past the lip of a drop but still up at the top: the player has walked along the rim beside the hole. In the Hub's
	 * stairwell the hole is one block wide; landing a third of a block wide of it, the player walked the rim to its end, had
	 * only a jump left, cleared the hole and stalled on a ledge beyond.
	 *
	 * Along a jump up but lower than its take-off: the player has cut the corner and walked in underneath. In the same
	 * stairwell the take-off for a three and a half block jump is a slab half a block up; the player passed beside it, walked
	 * under the ledge to the wall and jumped at it until the route was planned again.
	 */
	private static double wrongLevelCost(FollowPath path, int segment, FollowPath.Projection projection, PhysicsSimulator.State s) {
		if (segment >= path.size() - 1) {
			return 0.0;
		}
		Vec3 from = path.point(segment);
		Vec3 to = path.point(segment + 1);
		double length = path.distanceAtPoint(segment + 1) - path.distanceAtPoint(segment);
		if (length < 1.0E-6) {
			return 0.0;
		}
		// Measured along the longer of the two axes, so a diagonal counts block edges the way a straight one does.
		double along = (projection.distance() - path.distanceAtPoint(segment)) * Math.max(Math.abs(to.x - from.x), Math.abs(to.z - from.z)) / length;
		if (path.fallsOntoLedge(segment) || fallsIntoWater(path, segment)) {
			if (s.y <= to.y + WRONG_LEVEL_TOLERANCE) {
				return 0.0;
			}
			// Short of the lip, being off to the side is what leads to the rim: the hole may be one block wide, and a player
			// more than a few tenths off its line has a foot on the block beside it and won't fall in.
			return along > PAST_THE_LIP_BLOCKS ? WRONG_LEVEL_COST : Math.max(0.0, projection.lateral() - DROP_LINE_SLACK) * OFF_THE_DROP_LINE_COST;
		}
		if (path.risesOntoLedge(segment)) {
			return s.y < from.y - BELOW_TAKE_OFF_BLOCKS && along > PAST_THE_TAKE_OFF_BLOCKS ? WRONG_LEVEL_COST : 0.0;
		}
		return 0.0;
	}

	/**
	 * Whether a landing is on the rim of a drop: still up at its top, past its lip or off to the side of the hole. In a chain
	 * of drops that misses the ledge as clearly as sailing over it. At the start of Galatea's tour from the west hill
	 * (fix19-god) every plan but braking came down on the grass beside the second hole of the chain, and as only a landing
	 * above a drop's bottom counted as a miss, braking was never tried: the player bounced four blocks back up from the rim
	 * and lost 4 seconds.
	 */
	private static boolean landsOnTheRim(FollowPath path, int segment, FollowPath.Projection projection, PhysicsSimulator.State s) {
		return (path.fallsOntoLedge(segment) || fallsIntoWater(path, segment)) && wrongLevelCost(path, segment, projection, s) >= RIM_LANDING_COST;
	}

	/**
	 * The wrong-level cost a tick that puts a landing on the rim: past the lip, or this far off the drop's line (0.3 free and
	 * half a block more), where the player's body is clear of a one-block hole. Those Galatea landings were 1.1 off the line.
	 */
	private static final double RIM_LANDING_COST = 0.5;
	private static final double WRONG_LEVEL_COST = 1.0;
	/** A landing beyond the horizon in the wrong place is charged as this many ticks of standing there. */
	private static final double WRONG_LEVEL_LANDING_TICKS = 5.0;
	/** A landing beyond the horizon against a wall, at no speed along the route, is charged as this many ticks of standing there. */
	private static final double BLOCKED_LANDING_TICKS = 5.0;

	/** Whether a player who has just landed is pressed against a wall with no speed left along the route (as futureTravel judges it). */
	private static boolean blockedOnLanding(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		return s.horizontalCollision && !s.minorWanted && alongSpeed(s, path, projection) < BLOCKED_ALONG_SPEED;
	}
	/** At the top of a drop: how far to the side of its line is free, and what each block beyond that costs a tick. */
	private static final double DROP_LINE_SLACK = 0.3;
	private static final double OFF_THE_DROP_LINE_COST = 1.0;
	/** Still this far above the bottom of a drop counts as not having come down it. */
	private static final double WRONG_LEVEL_TOLERANCE = 0.6;
	/** From the middle of the top block, the lip is half a block on and the player's heels leave it 0.3 after that. */
	private static final double PAST_THE_LIP_BLOCKS = 0.85;
	/** More than a step's rounding below the take-off, but less than the half block a slab makes. */
	private static final double BELOW_TAKE_OFF_BLOCKS = 0.3;
	private static final double PAST_THE_TAKE_OFF_BLOCKS = 0.3;

	private double safeFall(MovementProfile profile) {
		if (config.legacyController) {
			return Double.POSITIVE_INFINITY;
		}
		return Math.max(0.0, profile.safeFallDistance - 3.0 + config.maxFallBlocks);
	}

	private boolean isUnsafe(
		PhysicsSimulator simulator, PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection, Level level,
		boolean legacy, boolean wasGrounded, double peakY, double safeFall
	) {
		double floor = isExpert() ? path.floorNear(projection.segment()) : path.floorAt(projection.segment());
		// In expert mode, ending up a little below the route is a cost rather than a veto. On natural slopes that's often fine,
		// and treating it as unsafe leaves nothing to do but stand still.
		boolean tooLow = s.y < floor - 2.5 || !isExpert() && s.onGround && s.y < floor - 0.8;
		if (tooLow) {
			unsafeCounts[0]++;
			return true;
		}
		if (isDangerous(level, s, peakY)) {
			unsafeCounts[1]++;
			return true;
		}
		if (legacy) {
			return projection.lateral() > 2.5;
		}
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		if (projection.lateral() > 2.5 + speed * 3.0) {
			unsafeCounts[2]++;
			return true;
		}
		if (!wasGrounded && s.onGround && !s.inWater && peakY - s.y > safeFall) {
			unsafeCounts[3]++;
			return true;
		}
		if (!simulator.isLoaded(s.x, s.z)) {
			unsafeCounts[4]++;
			return true;
		}
		return false;
	}

	/** Landing right on a block's edge may be survivable in theory but leaves nothing for error, so it costs extra. */
	private double edgePenalty(PhysicsSimulator simulator, PhysicsSimulator.State s) {
		double margin = config.safetyMargin;
		if (margin <= 0.0) {
			return 0.0;
		}
		int missing = 0;
		if (!simulator.hasFloorUnder(s.x + margin, s.y, s.z)) {
			missing++;
		}
		if (!simulator.hasFloorUnder(s.x - margin, s.y, s.z)) {
			missing++;
		}
		if (!simulator.hasFloorUnder(s.x, s.y, s.z + margin)) {
			missing++;
		}
		if (!simulator.hasFloorUnder(s.x, s.y, s.z - margin)) {
			missing++;
		}
		return missing * 0.15;
	}

	private static double alongSpeed(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		Vec3 ahead = path.pointAtDistance(projection.distance() + 1.5);
		double dx = ahead.x - s.x;
		double dz = ahead.z - s.z;
		double length = Math.sqrt(dx * dx + dz * dz);
		return length < 1.0E-6 ? 0.0 : (s.vx * dx + s.vz * dz) / length;
	}

	/**
	 * How far along the route the player gets in the RUN_ON_TICKS after a plan ends on the ground, running on without jumping:
	 * the plan's credit for the speed it ends with. Simulated rather than assumed, because what lies ahead decides it. Running
	 * into a wall gets no further than the wall, and a drop the route doesn't take ends the credit at its edge, so a plan that
	 * coasts up to the foot of a jump no longer outscores the plan that makes it (galatea-757706 tour-04: 99.63 to 98.56, and
	 * the player braked at the foot of the wall). Leaves the plan's own end state, steering and safety tallies as they were.
	 */
	private double runOnTravel(
		PhysicsSimulator simulator, PhysicsSimulator.State end, FollowPath path, FollowPath.Projection endProjection, Level level, double searchAhead, double safeFall
	) {
		runOnState.copyFrom(end);
		float yaw = steering.yaw;
		float rate = steering.rate;
		int keys = steering.keys;
		boolean wasEscaping = escaping;
		boolean wasEscapingInside = escapingInside;
		System.arraycopy(unsafeCounts, 0, runOnUnsafeCounts, 0, unsafeCounts.length);
		FollowPath.Projection projection = endProjection;
		int segment = projection.segment();
		double from = progress(path, projection, end);
		double reached = from;
		double peakY = end.y;
		int ticks = 0;
		for (int tick = 0; tick < RUN_ON_TICKS; tick++) {
			Controls controls = controlsFor(RUN_ON, tick, simulator, runOnState, steering, path, projection, config, true);
			boolean wasGrounded = runOnState.onGround;
			simulator.step(runOnState, controls);
			ticks++;
			projection = path.project(runOnState.x, runOnState.y, runOnState.z, segment, searchAhead);
			segment = projection.segment();
			peakY = Math.max(peakY, runOnState.y);
			if (isUnsafe(simulator, runOnState, path, projection, level, false, wasGrounded, peakY, safeFall)) {
				break;
			}
			if (runOnState.onGround || runOnState.inWater || runOnState.climbing) {
				peakY = runOnState.y;
			}
			reached = Math.max(reached, progress(path, projection, runOnState));
		}
		steering.set(yaw, rate, keys);
		escaping = wasEscaping;
		escapingInside = wasEscapingInside;
		System.arraycopy(runOnUnsafeCounts, 0, unsafeCounts, 0, unsafeCounts.length);
		steps += ticks;
		lastRunOnTicks = ticks;
		return reached - from;
	}

	/**
	 * How far along the route a spot is, for scoring: the distance along it, measured flat, plus DESCENT_CREDIT for each block
	 * come down its drops (FollowPath.descent).
	 */
	private static double progress(FollowPath path, FollowPath.Projection projection, PhysicsSimulator.State s) {
		double progress = projection.distance() + DESCENT_CREDIT * path.descent(projection, s.y, s.onGround);
		if (CLIMB_CREDIT_ENABLED) {
			progress += CLIMB_CREDIT * path.ascent(projection);
		}
		// In under a jump's ledge counts as that far short of the take-off, not past it: the way up is back out from under.
		if (UNDER_LEDGE_ENABLED) {
			progress -= UNDER_LEDGE_FOLD * path.underLedge(projection, s.x, s.y, s.z);
		}
		return progress;
	}

	/** Whether the height of the route's jumps up counts as progress once the player is up (FollowPath.ascent, F017). */
	private static final boolean CLIMB_CREDIT_ENABLED = !"0".equals(System.getenv("PATHWALKER_CLIMB_CREDIT"));
	/** What a block gone up one of the route's jumps is worth, in blocks along it, as DESCENT_CREDIT is for drops. */
	private static final double CLIMB_CREDIT = 1.0;
	/** Whether going in under the ledge of a jump up counts against progress (FollowPath.underLedge, F017). */
	private static final boolean UNDER_LEDGE_ENABLED = !"0".equals(System.getenv("PATHWALKER_UNDER_LEDGE"));
	/** Each block in under a ledge takes back the block it was credited with and one more. */
	private static final double UNDER_LEDGE_FOLD = 2.0;
	/**
	 * After a BACK_UP, the walk up holding jump that it planned (WALK_UP with HOLD) may be chosen on the next ticks too
	 * (afterBackUp; PATHWALKER_BACK_UP_WALK=0 turns it off). Only a plan's first tick is played: once the step back had the
	 * player out from under the ledge, BACK_UP was no longer offered, WALK_UP is offered only at a one-block step, and every
	 * jump left was a sprint jump, whose push at take-off carries the head in under the ledge's edge. On Crimson (south town
	 * to east city, ad-islands-rt t1140, the 3-block jump up at -110.5 107.75 -836.5) the step back won (0.53 against -9.71),
	 * the next tick's best jump scored -8.24, the player walked back in under the ledge, NO_WAY_ON replanned three times and
	 * the leg went 238 blocks round (+18 s); n8 does the same from that landing (replay crimson-under-ledge-rt with
	 * PATHWALKER_TRAJECTORY=0). Played on, the same walk up holding jump went up onto the ledge in 16 ticks.
	 */
	private static final boolean BACK_UP_WALK_ENABLED = !"0".equals(System.getenv("PATHWALKER_BACK_UP_WALK"));
	/**
	 * Under a ledge, or just stepped back out from under one, the plans that step back and walk up (BACK_UP, WALK_UP) are
	 * scored first (PATHWALKER_BACK_UP_FIRST=0 turns it off). They come last in the list, and in real time a plan that runs
	 * out of its time budget stops early: on the replay of Crimson's 3-block jump up with REALTIME_PLANNING=1 (ad-rgl-rt,
	 * tick 9) only 11 jumps were scored, none of the ways out, and the planner walked on in under the ledge; even the F017
	 * moment from n6, which passes in every waiting replay, failed so. In waiting runs every plan is scored, so the order
	 * changes nothing there but which of two equal scores wins.
	 */
	private static final boolean BACK_UP_FIRST_ENABLED = !"0".equals(System.getenv("PATHWALKER_BACK_UP_FIRST"));
	/**
	 * Nearly still at the take-off of a jump up taller than a step, the walk up holding jump (WALK_UP with HOLD, no let-go
	 * ticks) is offered (slowAtJumpUp; off by default, PATHWALKER_SLOW_TAKEOFF_WALK=1 turns it on). Every other jump there is a sprint jump,
	 * whose push at take-off carries the head in under a ledge before the feet are up to it; walking up holding jump rises
	 * against the ledge's face and steps on at the top, as n8 did arriving at speed. On Crimson (south town to east city,
	 * fx-islands-rt t1118, the 3-block jump up at -110.5 107.75 -836.5) the gap jump onto the take-off came down at 0.19 b/t,
	 * every jump scored below standing (282.7 against 292.7), the player slid in under the ledge, NO_WAY_ON replanned twice
	 * and the third route went 237 blocks round. A one-block step has WALK_UP already (stepAhead) and is not changed.
	 */
	/*
	 * Off by default since fx3 (PATHWALKER_SLOW_TAKEOFF_WALK=1 and PATHWALKER_WAY_OUT_FREE=1 turn F022b back on): not shown to
	 * help, and shown to hurt. The F022 moment came from fx-islands-rt, which ran two games at once in real time; replayed one
	 * at a time with both switches off it passed 4 of 4 (fx3-tso-rt-none1/2, -nowalk, -nofree), with both on 3 of 5
	 * (fx3-tso-rt1 and rt4 failed). Both failures were the same, further up the same staircase: after a short hop from the
	 * 111 ledge to 113 at 0.05-0.18 b/t, slowAtJumpUp held back every immediate held jump, nothing else got on, and NO_WAY_ON
	 * replanned 6 ticks later (rt4, t45-t51). Without the rule the player jumps again on landing and is at 117 twelve ticks
	 * later (none1, t47-t59).
	 */
	private static final boolean SLOW_TAKEOFF_WALK_ENABLED = "1".equals(System.getenv("PATHWALKER_SLOW_TAKEOFF_WALK"));
	/** Slower than this (stored ground speed, after friction: a sprint reads about 0.4) is a slow take-off. */
	private static final double SLOW_TAKEOFF_SPEED = 0.2;
	/** The take-off of the next section's jump up counts as here this near, measured flat. */
	private static final double SLOW_TAKEOFF_REACH = 1.5;
	/** A jump up this tall or less is a step (stepAhead's rule). */
	private static final double STEP_RISE = 1.3;
	/**
	 * A way out that scores best (BACK_UP, or WALK_UP under a ledge, after a step back or at a slow take-off) is played at
	 * once, not held back by commitment to the plan before it (off by default, PATHWALKER_WAY_OUT_FREE=1 turns it on). The kept plan walks
	 * in under the ledge, and every tick it is kept the way out gets worse: on the replay crimson-takeoff-slow-rt in real
	 * time (tick 22) the step back scored 9.81 against the kept walk forward's 8.91, short of the margin a young commitment
	 * needs; a tick later, deeper in, the best way out scored 1.84, and NO_WAY_ON replanned twice.
	 */
	private static final boolean WAY_OUT_FREE_ENABLED = "1".equals(System.getenv("PATHWALKER_WAY_OUT_FREE"));

	/**
	 * What a block come down one of the route's drops is worth, in blocks along it. Measured flat, a drop was worth its block
	 * or so of width: at the top of a six-block drop in the Dwarven Mines (royal mines to the ice walkers), whose foot is the
	 * top of a one-block drop, every plan that went down came out half a block ahead of standing at the lip, and landing a
	 * block wide of the second drop's line cost it 6.5 more. Standing cost nothing, so the player braked to a stop at the lip.
	 */
	private static final double DESCENT_CREDIT = 1.0;

	/**
	 * Estimated travel over the next 6 ticks from the horizon's end state. Stored ground velocity is measured after
	 * friction and stored air velocity isn't, so the two have to be converted before they can be compared.
	 */
	/**
	 * Where the route comes down after a jump, drop or gap taken from this section: its far end, and on down the drops that
	 * follow straight after it, as a chain of drops is one fall. NaN for a section the route walks, swims or climbs.
	 */
	private static double routeLandingLevel(FollowPath path, int segment) {
		MoveType type = path.segmentType(segment);
		if (type != MoveType.DROP && type != MoveType.GAP_JUMP && type != MoveType.JUMP_UP) {
			return Double.NaN;
		}
		int last = path.size() - 2;
		int from = Math.max(0, Math.min(segment, last));
		double level = path.point(from + 1).y;
		for (int next = from + 1; next <= last && path.segmentType(next) == MoveType.DROP; next++) {
			level = Math.min(level, path.point(next + 1).y);
		}
		return level;
	}

	/**
	 * What coming down more than a step below where the route lands costs, in blocks of progress: the jump it takes to get
	 * back up. Under Jump Boost IV even a one-block jump is a 20-tick flight at about half the running speed, some 7 blocks
	 * lost. Charged only through the slack in LOW_LANDING_COST, 0.6 for a block, such landings were taken freely. In The End a
	 * chain of drops came down one row over and a block low, the gap jump after it went from there and fell short, and getting
	 * back up cost a second; by Galatea's pond a gap jump past a tree trunk came down in the pit beside it, 1 to 1.3 s a time.
	 * Only after a jump, drop or gap: walking down a slope the route has straightened over is no miss.
	 */
	private static double jumpBackUpCost(double routeLevel, PhysicsSimulator.State s, MovementProfile profile) {
		if (!JUMP_BACK_ENABLED || Double.isNaN(routeLevel) || s.inWater && !WATER_LANDING_ENABLED) {
			return 0.0;
		}
		double below = routeLevel - s.y;
		if (below <= profile.stepHeight + JUMP_BACK_UP_SLACK) {
			return 0.0;
		}
		return profile.airTicks(Math.min(below, 1.0)) * profile.steadyMovePerTick() * JUMP_BACK_UP_SHARE;
	}

	private static double futureTravel(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection, MovementProfile profile) {
		double along = alongSpeed(s, path, projection);
		if (s.onGround) {
			// Pressed against a wall and not moving along the route, there is no speed to pick up. Counting a tick of acceleration
			// anyway gave a plan stuck at the foot of a step 1.9 blocks under Speed VIII, more than jumping it scored, so the
			// player held forward against the riser for up to 0.75 s before it jumped (Dwarven Mines, royal mines to the king).
			boolean blocked = s.horizontalCollision && !s.minorWanted && along < BLOCKED_ALONG_SPEED;
			return Math.max(0.0, along + (blocked ? 0.0 : profile.groundAccelPerTick())) * 6.0;
		}
		return along * 4.68 + 0.026 * 13.0;
	}

	private boolean isDangerous(Level level, PhysicsSimulator.State s, double peakY) {
		BlockPos feet = BlockPos.containing(s.x, s.y, s.z);
		// Every block the player's body overlaps, not just the column under their middle: mid-jump the head reaches up to three
		// blocks high and the body spans up to four columns, which is how a jump ends up in a cobweb overhead.
		if (WorldScanner.bodyTouchesHazard(level, s.x, s.y, s.z, hazardMargin)) {
			// Starting already too close to a hazard, every plan begins "unsafe" and the player froze beside the lava. Moving
			// out is allowed while it lasts, at a cost per tick, as long as it gets no closer than it started.
			if (escaping && (escapingInside || !WorldScanner.bodyTouchesHazard(level, s.x, s.y, s.z))) {
				return false;
			}
			return true;
		}
		escaping = false;
		if (s.onGround && WorldScanner.isHazard(level.getBlockState(feet.below()))) {
			return true;
		}
		// Things like cactus hurt on contact from the side, not only from inside.
		if (s.horizontalCollision) {
			return WorldScanner.isHazard(level.getBlockState(feet.east())) || WorldScanner.isHazard(level.getBlockState(feet.west()))
				|| WorldScanner.isHazard(level.getBlockState(feet.north())) || WorldScanner.isHazard(level.getBlockState(feet.south()));
		}
		return false;
	}

	private static Controls controlsFor(
		Candidate candidate, int tick, PhysicsSimulator simulator, PhysicsSimulator.State s, Steering steering,
		FollowPath path, FollowPath.Projection projection, PathWalkerConfig config, boolean expert
	) {
		if (expert) {
			return expertControls(candidate, tick, simulator, s, steering, path, projection, config);
		}
		float yaw = steering.yaw;
		float heading = MovementController.pursuitYaw(s.x, s.z, s.vx, s.vz, path, projection);
		float biased = heading + (tick < 6 ? candidate.yawBias() : 0.0F);
		float straightYaw = MovementController.limitTurn(yaw, biased, config.maxTurnDegreesPerTick);
		boolean slowing = candidate.isSlowing() && tick < candidate.slowTicks();
		boolean braking = slowing && candidate.keys() == KeyMode.BRAKE;
		Controls straight = new Controls(straightYaw, !slowing, braking, false, false, false, !slowing);
		boolean jump = switch (candidate.jump()) {
			case NEVER -> false;
			case NOW -> tick == 0;
			case HOLD -> true;
			case AT_EDGE -> s.onGround && simulator.wouldLeaveGround(s, straight);
		};
		boolean strafing = candidate.keys() == KeyMode.FORWARD_RIGHT || candidate.keys() == KeyMode.FORWARD_LEFT;
		// A sprint jump's boost goes where the player looks, so jump ticks face straight along the path.
		if (jump && s.onGround || !strafing) {
			steering.rate = Mth.wrapDegrees(straightYaw - yaw);
			steering.yaw = straightYaw;
			return new Controls(straightYaw, !slowing, braking, false, false, jump, !slowing);
		}
		// Forward+strafe moves 45 degrees to the side of where the player looks, so look 45 degrees the other way to hold the heading.
		boolean right = candidate.keys() == KeyMode.FORWARD_RIGHT;
		float diagonalYaw = MovementController.limitTurn(yaw, right ? biased - 45.0F : biased + 45.0F, config.maxTurnDegreesPerTick);
		steering.rate = Mth.wrapDegrees(diagonalYaw - yaw);
		steering.yaw = diagonalYaw;
		return new Controls(diagonalYaw, true, false, !right, right, jump, true);
	}

	/**
	 * How the view and the keys share the steering.
	 *
	 * Fine steering is the view's. The walker goes straight ahead with W, which is the only direction the keys give exactly, so
	 * the view has to point the way the walker is to go. It eases there through the damped camera controller, and to make up
	 * for the time that takes it chases the heading the walker will be steering a few ticks from now (see
	 * MovementController.viewHeading): it starts into a bend early and is lined up when the walker gets there.
	 *
	 * Big changes of direction are the keys'. The eight combinations of W, A, S and D reach every direction to within 22.5
	 * degrees wherever the view points, so at a sharp corner, or when the route starts beside or behind the player, the keys
	 * change at once and the view comes round in its own time instead of whipping round. A key direction is kept until the
	 * need is clearly nearer another one. Sprinting needs W held, as in the game, so it lasts while the view is within about
	 * 67 degrees of the way the player is going. PATHWALKER_KEYS=forward goes back to W always held, for comparison.
	 *
	 * What was tried and taken out. With the view chasing the present heading it trailed about 30 degrees behind in every
	 * bend, and the keys made that up: W+A into a left bend, W+D out of it, six times as many key changes as walking on W,
	 * a crab walk. Pointing the view along the route with the keys doing all the steering was smoother to look at and looser
	 * to walk, since nothing between two key directions can be walked exactly. Mixing two key directions over successive ticks
	 * held a line on average but wove from side to side, a fifth of a block a tick. Steering variants that were whole key
	 * directions (a tap of W+D or of D alone to step round something) won near-ties all the time: one to three tick taps on
	 * a tick in seven. The variants are small offsets to the heading again, which the view follows.
	 */
	private static Controls expertControls(
		Candidate candidate, int tick, PhysicsSimulator simulator, PhysicsSimulator.State s, Steering steering,
		FollowPath path, FollowPath.Projection projection, PathWalkerConfig config
	) {
		double speed = Math.sqrt(s.vx * s.vx + s.vz * s.vz);
		float offset = tick < 8 ? candidate.yawBias() : 0.0F;
		float moveHeading = MovementController.routeHeading(s.x, s.z, s.vx, s.vz, path, projection, candidate.lookScale()) + offset;
		float fallView = MovementController.fallViewHeading(s, path, projection);
		float viewHeading = Float.isNaN(fallView)
			? MovementController.viewHeading(s.x, s.z, s.vx, s.vz, path, projection, candidate.lookScale(), moveHeading - offset) + offset
			: fallView;
		float rate = CameraController.nextYawRate(steering.yaw, steering.rate, viewHeading, speed, config.maxTurnDegreesPerTick, config.walkTurn());
		float yaw = steering.yaw + rate;
		steering.rate = rate;
		steering.yaw = yaw;
		boolean nudging = candidate.keys() == KeyMode.RUN_THEN_BRAKE;
		// A step into a hole heads for the hole itself, by the nearest key direction: the route's heading goes on past it the
		// way the drop goes, and at Galatea's lake dock the player stood a third of a block to the side of the one-block shaft,
		// where a step along the route never brought their body over it (F018).
		float toFoot = nudging && tick < candidate.slowTicks() && EIGHT_WAY_KEYS ? headingToFallFoot(s, path, projection) : Float.NaN;
		boolean turningFirst = false;
		if (Float.isNaN(toFoot)) {
			float toGo = Mth.wrapDegrees(moveHeading - yaw);
			steering.keys = forwardOnly ? 0 : EIGHT_WAY_KEYS ? chooseKeys(toGo, steering.keys) : chooseStrafe(toGo, steering.keys);
			// H6: a sideways key becomes forward with it (the back keys are left to this planner: it drives only where the
			// trajectory search has no plan).
			boolean open = FACE_TRAVEL && EIGHT_WAY_KEYS && openGoing(path, projection.segment(), s.x, s.z);
			if (open && Math.abs(steering.keys) == 2) {
				steering.keys = Integer.signum(steering.keys);
			}
			// And where the way is behind the view, and the view is on its way round to it, on the ground nothing is held
			// until it has come round (h7-tours-rt: a leg begun on A+S for a tick before the trajectory search had its plan).
			// H9: and at a route's start, standing, on any going, with a sideways key as well.
			turningFirst = (open && Math.abs(steering.keys) >= 3 && s.onGround && !s.inWater && !s.climbing
				|| EIGHT_WAY_KEYS && Math.abs(steering.keys) >= 2 && standingAtStart(path, s))
				&& Math.abs(Mth.wrapDegrees(viewHeading - moveHeading)) < 45.0F;
		} else {
			int nearest = Math.round(Mth.wrapDegrees(toFoot - yaw) / 45.0F);
			steering.keys = nearest == -4 ? 4 : nearest;
		}
		// Stepping back out from under a ledge goes straight away from it, by the nearest key direction, with the view left
		// where it is (F017).
		boolean backingUp = candidate.keys() == KeyMode.BACK_UP && tick < candidate.slowTicks();
		if (backingUp) {
			int away = Math.round(Mth.wrapDegrees(moveHeading + 180.0F - yaw) / 45.0F);
			steering.keys = away == -4 ? 4 : away;
		}

		boolean stopping = candidate.keys() == KeyMode.STOP;
		boolean slowing = stopping || candidate.isSlowing() && tick < candidate.slowTicks() || candidate.keys() == KeyMode.RUN_THEN_COAST && tick >= candidate.slowTicks()
			|| candidate.keys() == KeyMode.WALK_UP && tick < candidate.slowTicks() || nudging && tick >= candidate.slowTicks();
		if (slowing) {
			boolean braking = candidate.keys() == KeyMode.BRAKE || stopping && tick < candidate.slowTicks() || nudging;
			Controls letGo = new Controls(yaw, false, false, false, false, false, false);
			Controls held = braking ? brakingKeys(yaw, s) : letGo;
			// Brake only while it slows the player more than letting go. At a crawl a tick of the keys throws them back the other
			// way, and the brake after it throws them forward again: on a one-block ledge in the Dwarven Mines' drop chain a STOP
			// went S, W, S, W for 12 ticks, the player shaking 0.12 blocks to and fro and never at rest, so the planner went on
			// seeing someone moving and went on choosing to stop.
			if (BRAKE_LETGO_ENABLED && braking && simulator.brakeOvershoots(s, held, letGo)) {
				held = letGo;
			}
			// Never off a drop, which is stepped off: the jumps a slowing plan is for are up a step or across a gap. In the shaft
			// down from the King in the Dwarven Mines, braking at the lip of a one-block hole and jumping as the player went over
			// took them four blocks up with the God Potion's jump boost and straight back down onto the lip, a second lost. It
			// won because its landing, on a ledge beside the hole, came after the horizon, where it cost less than the same
			// landing made sooner.
			boolean jump = candidate.jump() == JumpMode.AT_EDGE && s.onGround && !isFall(path, projection.segment())
				&& simulator.wouldLeaveGround(s, held);
			return new Controls(yaw, held.forward(), held.back(), held.left(), held.right(), jump, false);
		}
		if (turningFirst && !backingUp) {
			return new Controls(yaw, false, false, false, false, false, false);
		}
		int keys = steering.keys;
		boolean forward = Math.abs(keys) <= 1;
		boolean back = Math.abs(keys) >= 3;
		boolean right = keys >= 1 && keys <= 3;
		boolean left = keys <= -1 && keys >= -3;
		boolean sprint = forward && candidate.keys() != KeyMode.WALK_UP && candidate.keys() != KeyMode.BACK_UP && !nudging;
		Controls withoutJump = new Controls(yaw, forward, back, left, right, false, sprint);
		boolean jump = switch (candidate.jump()) {
			case NEVER -> false;
			case NOW -> tick == 0;
			case HOLD -> !backingUp;
			case AT_EDGE -> s.onGround
				&& (simulator.wouldLeaveGround(s, withoutJump) && !simulator.runsAcrossGap(s, withoutJump) || simulator.isLastChanceToClear(s, withoutJump));
		};
		if (jump && back && FACE_TRAVEL && !backingUp && s.onGround && !s.inWater && !s.climbing) {
			// H6: no jump off the ground on a back key (TrajectoryPlanner.realize).
			jump = false;
		}
		return new Controls(yaw, forward, back, left, right, jump, sprint);
	}

	/**
	 * The heading from the player to the foot of the fall they are at (the section they are on, or the next one), in the
	 * view's degrees; NaN when there is none or the player is already over it.
	 */
	private static float headingToFallFoot(PhysicsSimulator.State s, FollowPath path, FollowPath.Projection projection) {
		int segment = projection.segment();
		int fall = isFall(path, segment) ? segment : segment + 1 < path.size() - 1 && isFall(path, segment + 1) ? segment + 1 : -1;
		if (fall < 0) {
			return Float.NaN;
		}
		Vec3 foot = path.point(fall + 1);
		double dx = foot.x - s.x;
		double dz = foot.z - s.z;
		if (dx * dx + dz * dz < NUDGE_ON_TARGET * NUDGE_ON_TARGET) {
			return Float.NaN;
		}
		return (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
	}

	/** Nearer the foot of a fall than this across, a step into the hole just goes the route's way. */
	private static final double NUDGE_ON_TARGET = 0.05;

	/**
	 * The keys that push against the way the player is moving, wherever the view points: S when they are going the way they
	 * face, D when they are sliding left, and so on. Holding plain S only brakes a player who is facing the way they go, which
	 * was always the case while the walker could only go forward.
	 */
	private static Controls brakingKeys(float yaw, PhysicsSimulator.State s) {
		if (forwardOnly) {
			// No S either: it lets go and slows by itself.
			return Controls.idle(yaw);
		}
		if (!EIGHT_WAY_KEYS || s.vx * s.vx + s.vz * s.vz < 1.0E-4) {
			return new Controls(yaw, false, true, false, false, false, false);
		}
		float travelling = (float) (Mth.atan2(-s.vx, s.vz) * Mth.RAD_TO_DEG);
		int keys = chooseKeys(Mth.wrapDegrees(travelling + 180.0F - yaw), 4);
		return new Controls(yaw, Math.abs(keys) <= 1, Math.abs(keys) >= 3, keys <= -1 && keys >= -3, keys >= 1 && keys <= 3, false, false);
	}

	/**
	 * Which of the eight key directions is nearest the way the player needs to go, given how far that is from where the view
	 * points (positive is clockwise, to the right). 0 is W; 1, 2 and 3 are W+D, D and S+D; -1, -2 and -3 the same with A;
	 * 4 is S. Each is 45 degrees from the next. The direction held is kept until the need is clearly nearer another one,
	 * which stops the keys chattering on a boundary.
	 */
	public static int chooseKeys(float toGo, int current) {
		if (current == NO_KEYS) {
			current = 4;
		}
		if (Math.abs(Mth.wrapDegrees(toGo - current * 45.0F)) <= KEY_HOLD_DEGREES) {
			return current;
		}
		int nearest = Math.round(Mth.wrapDegrees(toGo) / 45.0F);
		return nearest == -4 ? 4 : nearest;
	}

	/**
	 * H6, with PathWalkerConfig.humanWalking (PATHWALKER_FACE_TRAVEL=0 or 1 for a test): the walker travels the way it faces.
	 * The user, 2026-12-11: "I don't like how it's jumping backwards facing the other way does not look very human like".
	 * Any of the eight key directions was used, so a leg that began behind the player, and a sharp corner, were begun on S or
	 * A or D, and sometimes jumped, while the view was still coming round (v331-tours-rt: 157 ticks travelling 67 degrees or
	 * more off the view, 63 of them in the air). Facing its travel it holds W, or W with A or D; where the way to go is
	 * behind it, it holds nothing until the view has come round. Braking is as it was: the key against the movement.
	 */
	public static volatile boolean FACE_TRAVEL = true;
	public static final int FACE_TRAVEL_SET = "0".equals(System.getenv("PATHWALKER_FACE_TRAVEL")) ? 0 : "1".equals(System.getenv("PATHWALKER_FACE_TRAVEL")) ? 1 : -1;
	/**
	 * Whether the route from this point is plain going for OPEN_BLOCKS: no step of more than a block and a quarter up or
	 * down. The facing rule holds only there. Up a tree by 4-block jumps from ledge to ledge (h7-tours-rt, Galatea tours 1
	 * and 4) the walker needs its short steps to the side and back to place itself: held to W alone it walked off a ledge
	 * it had just landed on and was 5 and 8 seconds longer about two climbs.
	 */
	public static boolean openGoing(com.pathwalker.navigation.FollowPath path, int from, double x, double z) {
		for (int i = Math.max(0, from); i + 1 < path.size(); i++) {
			net.minecraft.world.phys.Vec3 a = path.point(i), b = path.point(i + 1);
			if ((a.x - x) * (a.x - x) + (a.z - z) * (a.z - z) > OPEN_BLOCKS * OPEN_BLOCKS) {
				break;
			}
			if (Math.abs(b.y - a.y) > 1.25) {
				return false;
			}
		}
		return true;
	}

	private static final double OPEN_BLOCKS = 7.0;

	/**
	 * H9: standing at a route's start, within START_BLOCKS of its first point at under START_SPEED. There the walker turns
	 * to its way first and then walks, plain going or not: a trip begins wherever the player happens to look, and a leg
	 * begun at a hill's lip was walked backwards for half a second at 5 blocks a second while the view came round
	 * (h11-tours-rt, Galatea west hill, both seeds). Nothing moves while it stands, so nothing is lost but the turn.
	 */
	public static boolean standingAtStart(com.pathwalker.navigation.FollowPath path, PhysicsSimulator.State s) {
		if (!FACE_TRAVEL || !s.onGround || s.inWater || s.climbing || s.vx * s.vx + s.vz * s.vz > START_SPEED * START_SPEED || path.size() == 0) {
			return false;
		}
		net.minecraft.world.phys.Vec3 a = path.point(0);
		return (a.x - s.x) * (a.x - s.x) + (a.z - s.z) * (a.z - s.z) < START_BLOCKS * START_BLOCKS;
	}

	private static final double START_BLOCKS = 2.5;
	private static final double START_SPEED = 0.06;

	/**
	 * H9: where the view goes in the air. A jump was turned right round in: 330 degrees through the back in one hop of 22
	 * ticks, at up to 31 degrees a tick, and 7 and 8 ticks backwards at 6 blocks a second in two more (h11-tours-rt, Dwarven
	 * Mines; the three longest of the 82 airborne ticks travelled 67 degrees or more off the view). The keys do little in
	 * the air and work in every direction, so the view has no need to lead them: in the air, travelling at more than
	 * AIR_VIEW_SPEED, the view goes no further than AIR_VIEW_DEGREES off the way the body travels, and straight along it
	 * where the heading asked for is right behind (tapered from 130 degrees, so it does not flip from one side to the other).
	 */
	public static float airView(float heading, PhysicsSimulator.State s) {
		if (!FACE_TRAVEL || s.onGround || s.inWater || s.climbing || s.vx * s.vx + s.vz * s.vz < AIR_VIEW_SPEED * AIR_VIEW_SPEED) {
			return heading;
		}
		float travelling = (float) (Mth.atan2(-s.vx, s.vz) * Mth.RAD_TO_DEG);
		float off = Mth.wrapDegrees(heading - travelling);
		float most = Math.abs(off) <= 130.0F ? AIR_VIEW_DEGREES : AIR_VIEW_DEGREES * (180.0F - Math.abs(off)) / 50.0F;
		return travelling + Mth.clamp(off, -most, most);
	}

	private static final float AIR_VIEW_DEGREES = 50.0F;
	private static final double AIR_VIEW_SPEED = 0.1;

	/** No movement key: what chooseKeysFacing gives while the way to go is behind the view. */
	public static final int NO_KEYS = 9;

	/**
	 * Set by a module that walks the way a hand on W alone does (the Sand Miner): only W is ever held, never A, D or S, and the
	 * view does all the steering. Off for trips.
	 */
	public static volatile boolean forwardOnly;
	/** The view's unsteadiness on W alone (handWobble): its size in degrees, and where its waves start, set afresh each time. */
	public static volatile double wobbleDegrees;
	public static volatile double wobblePhase;

	/** Degrees the view aims off the way it means to go, at (x, z): smooth waves over a few blocks to a dozen and more. */
	public static float handWobble(double x, double z) {
		if (wobbleDegrees <= 0.0) {
			return 0.0F;
		}
		double p = wobblePhase;
		double w = 0.5 * Math.sin(x * 0.71 + z * 0.43 + p) + 0.3 * Math.sin(-x * 0.29 + z * 0.61 + 2.1 * p) + 0.2 * Math.sin(x * 0.13 - z * 0.17 + 3.7 * p);
		return (float) (wobbleDegrees * w);
	}

	public static int chooseKeysFacing(float toGo, int current) {
		int keys = chooseKeys(toGo, current);
		if (!FACE_TRAVEL) {
			return keys;
		}
		return Math.abs(keys) >= 3 ? NO_KEYS : Mth.clamp(keys, -1, 1);
	}

	/** The key direction these controls hold, as chooseKeys numbers them; `otherwise` when no movement key is down. */
	public static int keysHeld(Controls controls, int otherwise) {
		int side = controls.right() ? 1 : controls.left() ? -1 : 0;
		if (!EIGHT_WAY_KEYS) {
			return side;
		}
		if (controls.forward() && !controls.back()) {
			return side;
		}
		if (controls.back() && !controls.forward()) {
			return side == 0 ? 4 : side * 3;
		}
		return side == 0 ? otherwise : side * 2;
	}

	/** Forward-only keys: which strafe key best covers the gap between camera and route. Separate on and off points stop it chattering. */
	public static int chooseStrafe(float headingMinusYaw, int current) {
		float threshold = current == 0 ? STRAFE_ENTER_DEGREES : STRAFE_EXIT_DEGREES;
		if (Math.abs(headingMinusYaw) <= threshold) {
			return 0;
		}
		// Heading further clockwise (larger yaw) means the route is to the right.
		return headingMinusYaw > 0.0F ? 1 : -1;
	}
}
