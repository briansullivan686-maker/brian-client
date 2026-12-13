package com.pathwalker.safety;

import com.pathwalker.navigation.AStarPathfinder;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.MoveType;
import com.pathwalker.navigation.WorldScanner;
import java.util.List;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Notices when the bot is stuck, off course or facing a changed world, and picks the mildest fix that might work. Every
 * retry counts against a limit, so no situation can replan forever, and giving up always comes with a stated reason.
 */
public final class RecoveryController {
	public enum Action { NONE, JUMP, REPLAN, GIVE_UP }

	private static final int STUCK_JUMP_TICKS = 16;
	private static final int STUCK_REPLAN_TICKS = 40;
	private static final int MAX_FRUITLESS_REPLANS = 6;
	/** Replans allowed without getting any closer to the destination, however good each one looked at the time. */
	private static final int MAX_REPLANS_WITHOUT_GOAL_PROGRESS = 24;
	private static final double GOAL_PROGRESS_BLOCKS = 1.0;
	private static final double OFF_PATH_BLOCKS = 2.5;
	private static final int VALIDATE_INTERVAL = 10;
	private static final double VALIDATE_MIN_BLOCKS = 16.0;
	private static final double VALIDATE_SECONDS_AHEAD = 40.0;
	private static final int UNEXPECTED_STOP_TICKS = 6;
	private static final double ORBIT_DEGREES = 360.0;
	/** Coming down faster than this, in blocks a tick, is falling: about four ticks after stepping off an edge. */
	private static final double FALLING_SPEED = -0.3;
	private static final double ABOVE_ROUTE_BLOCKS = 2.5;
	private static final int LOOP_WINDOW_TICKS = 60;
	private static final double LOOP_TURN_DEGREES = 540.0;
	private static final double LOOP_MAX_BLOCKS = 4.0;

	private double bestProgress;
	private int ticksSinceProgress;
	/**
	 * Ticks on trajectory plans without progress along the route. A plan is simulated to get on, so following one keeps the
	 * stuck timer at 0; but a chain of plans can get nowhere: in a pit three blocks under the route, E13 (with PASS=3, whose
	 * drop waypoints pass by height alone) started a new 8-tick plan every tick for 75 s, the keys flipping every tick, and
	 * nothing ever called it stuck (e13rp-islands, Deep Caverns north to south, timed out).
	 */
	private int planTicksSinceProgress;
	private static final int PLAN_STUCK_TICKS = 100;
	/** exp/guidance: the guidance field navigation is guided by (PATHWALKER_GUIDANCE=1), or null. */
	private com.pathwalker.movement.TimeField guide;

	public void useGuide(com.pathwalker.movement.TimeField field) {
		guide = field;
	}
	/** PATHWALKER_PLAN_STUCK_CHECK=0 turns the check off, as before 44314f7: for the regression moment's A/B only. */
	private static final boolean PLAN_STUCK_CHECK = !"0".equals(System.getenv("PATHWALKER_PLAN_STUCK_CHECK"));
	private int fruitlessReplans;
	private int replansWithoutGoalProgress;
	private double bestGoalDistance = Double.POSITIVE_INFINITY;
	private int ticks;
	private int missedJumps;
	private int unexpectedCollisions;
	private boolean wasBelowPath;
	private boolean reachedRoute;
	private double turnSinceProgress;
	private float lastYaw = Float.NaN;
	private boolean wasColliding;
	private final Vec3[] loopPositions = new Vec3[LOOP_WINDOW_TICKS];
	private final Double[] loopTurns = new Double[LOOP_WINDOW_TICKS];
	private double loopTurn;
	private float previousLoopYaw = Float.NaN;
	private String status = "OK";
	private String giveUpReason = "";

	public void resetForNewTrip() {
		resetForNewPath();
		fruitlessReplans = 0;
		replansWithoutGoalProgress = 0;
		bestGoalDistance = Double.POSITIVE_INFINITY;
		missedJumps = 0;
		unexpectedCollisions = 0;
		wasBelowPath = false;
		wasColliding = false;
		java.util.Arrays.fill(loopPositions, null);
		java.util.Arrays.fill(loopTurns, null);
		loopTurn = 0.0;
		previousLoopYaw = Float.NaN;
		status = "OK";
		giveUpReason = "";
	}

	public void resetForNewPath() {
		bestProgress = 0.0;
		ticksSinceProgress = 0;
		planTicksSinceProgress = 0;
		reachedRoute = false;
		turnSinceProgress = 0.0;
		lastYaw = Float.NaN;
	}

	public int missedJumps() {
		return missedJumps;
	}

	public int unexpectedCollisions() {
		return unexpectedCollisions;
	}

	public String status() {
		return status;
	}

	public String giveUpReason() {
		return giveUpReason;
	}

	/**
	 * In place of tick while the player follows a trajectory plan, which was simulated to reach the route further on: that is
	 * progress, its turns are meant, and where its flight puts the player against the route in between is no sign of being
	 * lost. The checks resume from here when the player leaves the plan or it ends.
	 */
	public Action followingPlan(LocalPlayer player, FollowPath path, FollowPath.Projection projection) {
		double progress = projection.distance() + path.descent(projection, player.getY(), player.onGround());
		boolean falling = !player.onGround() && !player.isInWater() && !player.onClimbable() && player.getDeltaMovement().y < FALLING_SPEED;
		if (progress > bestProgress + 0.2) {
			bestProgress = progress;
			planTicksSinceProgress = 0;
			fruitlessReplans = 0;
		} else if (!falling) {
			planTicksSinceProgress++;
		}
		if (PLAN_STUCK_CHECK && planTicksSinceProgress >= PLAN_STUCK_TICKS && (player.onGround() || player.isInWater())) {
			planTicksSinceProgress = 0;
			return replanOrGiveUp("Stuck on plans that get nowhere, replanning", "Stuck and can't make progress from here");
		}
		ticks++;
		ticksSinceProgress = 0;
		turnSinceProgress = 0.0;
		lastYaw = player.getYRot();
		previousLoopYaw = player.getYRot();
		java.util.Arrays.fill(loopPositions, null);
		java.util.Arrays.fill(loopTurns, null);
		loopTurn = 0.0;
		status = "OK";
		return Action.NONE;
	}

	/** Forgives a replan that wasn't the route's fault, such as a server correction or a change in movement speed. */
	public void noteProgressOnGoal(double goalDistance) {
		if (goalDistance < bestGoalDistance - GOAL_PROGRESS_BLOCKS) {
			bestGoalDistance = goalDistance;
			replansWithoutGoalProgress = 0;
		}
	}

	public Action tick(LocalPlayer player, FollowPath path, FollowPath.Projection projection, WorldScanner scanner) {
		ticks++;
		float yaw = player.getYRot();
		// Coming down one of the route's drops is getting on, though it is no distance along the route measured flat. And a
		// player falling fast is not stuck, whatever the route says, nor circling if the view turns on the way down. Without
		// either, a twenty-block fall into a pond on Galatea was "slowed", then "stuck" (with a jump pressed in mid-air), and
		// the turning on the way down was taken for circling: a replan as the player hit the water.
		double progress = projection.distance() + path.descent(projection, player.getY(), player.onGround());
		boolean falling = !player.onGround() && !player.isInWater() && !player.onClimbable() && player.getDeltaMovement().y < FALLING_SPEED;
		if (falling) {
			// Neither progress nor the lack of it.
		} else if (progress > bestProgress + 0.2) {
			bestProgress = progress;
			ticksSinceProgress = 0;
			planTicksSinceProgress = 0;
			turnSinceProgress = 0.0;
			fruitlessReplans = 0;
			status = "OK";
		} else {
			ticksSinceProgress++;
			if (!Float.isNaN(lastYaw)) {
				turnSinceProgress += Math.abs(yaw - lastYaw);
			}
		}
		lastYaw = yaw;
		// Going fast and turning hard, a player can circle a point right beside them forever without ever reaching it. That looks
		// busy but gets nowhere, so a full turn with no progress already counts as stuck.
		if (turnSinceProgress > ORBIT_DEGREES && (player.onGround() || player.isInWater())) {
			turnSinceProgress = 0.0;
			return replanOrGiveUp("Circling, replanning", "Keeps circling and can't reach the route");
		}
		// On a spiral, progress along the route rises and falls with each lap, which keeps resetting the check above. Turning a
		// lot over the last few seconds while staying in one small spot is circling too, whatever the route says.
		int slot = ticks % LOOP_WINDOW_TICKS;
		Vec3 here = player.position();
		Vec3 windowStart = loopPositions[slot];
		loopTurn += loopTurns[slot] == null ? 0.0 : -loopTurns[slot];
		double turnNow = Float.isNaN(previousLoopYaw) ? 0.0 : Math.abs(Mth.wrapDegrees(yaw - previousLoopYaw));
		previousLoopYaw = yaw;
		loopTurns[slot] = turnNow;
		loopTurn += turnNow;
		loopPositions[slot] = here;
		if (windowStart != null && loopTurn > LOOP_TURN_DEGREES && windowStart.distanceTo(here) < LOOP_MAX_BLOCKS && (player.onGround() || player.isInWater())) {
			java.util.Arrays.fill(loopPositions, null);
			java.util.Arrays.fill(loopTurns, null);
			loopTurn = 0.0;
			return replanOrGiveUp("Going in circles, replanning", "Keeps going in circles and can't reach the route");
		}

		boolean colliding = player.horizontalCollision && !player.minorHorizontalCollision;
		if (colliding && !wasColliding) {
			unexpectedCollisions++;
		}
		wasColliding = colliding;

		// Being below a route only counts as missing it after having been up on it. A brand new route can begin above the
		// player's feet on uneven ground, and that's no reason to throw it away and plan again.
		double floor = path.floorNear(projection.segment());
		if (player.getY() >= floor - 0.5) {
			reachedRoute = true;
		}
		// floorNear is the lowest floor nearby, so stepping down off a raised walkway beside a lower stretch doesn't register. Walking
		// into a wall well below this stretch's own floor does: that is the side of the walkway, and pushing on just stalls.
		boolean againstWallBelow = colliding && player.getY() < path.floorAt(projection.segment()) - 1.2;
		boolean belowPath = reachedRoute && player.onGround() && (player.getY() < floor - 1.2 || againstWallBelow)
			&& !underTheSwim(player, path, projection.segment(), scanner, floor);
		// The same wall push from a floor well above the route, such as a loft over it, gets nowhere either.
		boolean againstWallAbove = colliding && player.onGround() && path.segmentType(projection.segment()) == MoveType.WALK
			&& player.getY() > path.pointAtDistance(projection.distance()).y + ABOVE_ROUTE_BLOCKS;
		if (againstWallAbove) {
			return replanOrGiveUp("On a floor above the route, replanning", "Keeps ending up on a floor above the route");
		}
		if (belowPath && !wasBelowPath) {
			missedJumps++;
		}
		wasBelowPath = belowPath;

		// Mid-air, a replan has to wait for the landing anyway, so being off course up there mustn't use up retries tick by tick.
		boolean canReplanNow = player.onGround() || player.isInWater() || player.onClimbable();
		double speed = player.getDeltaMovement().horizontalDistance();
		// exp/guidance (G2): standing where the guidance field has a way on, the player is not lost, wherever the route's line
		// is: below a jump's ledge or beside the line, the field knows the way from here, and the trajectory search is charged
		// by it. Replanning there would throw away a route that is still right.
		boolean onField = guide != null && (player.onGround() || player.isInWater()) && !Double.isNaN(guide.ticks(player.getX(), player.getY(), player.getZ()));
		if (belowPath && !onField) {
			return replanOrGiveUp("Missed a jump, finding a way back", "Missed a jump and can't find a way back to the route");
		}
		if (canReplanNow && projection.lateral() > OFF_PATH_BLOCKS + speed * 4.0 && !onField) {
			return replanOrGiveUp("Off course, replanning", "Keeps going off course and can't get back on the route");
		}
		if (ticks % VALIDATE_INTERVAL == 0 && isAheadBlocked(path, projection, scanner, speed)) {
			return replanOrGiveUp("Route blocked, replanning", "The route keeps getting blocked");
		}
		if (ticksSinceProgress >= STUCK_REPLAN_TICKS) {
			return replanOrGiveUp("Stuck, replanning", "Stuck and can't make progress from here");
		}
		if (ticksSinceProgress == STUCK_JUMP_TICKS) {
			status = "Stuck, trying to get free";
			return Action.JUMP;
		}
		if (ticksSinceProgress == UNEXPECTED_STOP_TICKS) {
			status = "Slowed unexpectedly";
		}
		return Action.NONE;
	}

	/**
	 * The jump forced to get free couldn't get anywhere (the simulator said so and it was dropped): plan again from here at
	 * once rather than wait out the stuck timer. Counts against the same retry limits as any replan.
	 */
	public Action futileJump() {
		return replanOrGiveUp("Stuck, replanning", "Stuck and can't make progress from here");
	}

	/**
	 * No plan the movement planner weighs gets anywhere along the route from here, for a few ticks running: plan again now.
	 * Counts against the same retry limits as any replan.
	 */
	public Action noWayOn() {
		return replanOrGiveUp("No way on from here, replanning", "Can't find a way on from here");
	}

	/** The movement planner has found nothing safe to do for a while; counts against the same retry limits as any replan. */
	public Action nothingSafe() {
		return replanOrGiveUp("Nothing safe from here, replanning", "Can't find a safe way on from here");
	}

	private Action replanOrGiveUp(String activity, String failure) {
		ticksSinceProgress = 0;
		status = activity;
		if (++fruitlessReplans > MAX_FRUITLESS_REPLANS) {
			giveUpReason = failure;
			return Action.GIVE_UP;
		}
		if (++replansWithoutGoalProgress > MAX_REPLANS_WITHOUT_GOAL_PROGRESS) {
			giveUpReason = "Replanned " + MAX_REPLANS_WITHOUT_GOAL_PROGRESS + " times without getting any closer";
			return Action.GIVE_UP;
		}
		return Action.REPLAN;
	}

	/** Re-reads the blocks along the next stretch of path so new walls or broken floors trigger a replan early. */
	/**
	 * Whether a player below the route is only under the water it swims across: a drop into a pool takes them under, in a
	 * shallow one down to the bottom, and holding jump brings them back up. Water all the way from the body up to the route's
	 * surface means it is the same pool. On Galatea a 22-block drop into a pool three blocks deep put the player on the mud at
	 * the bottom; that counted as a missed jump, the plan made from down there failed, and the trip ended in the pool.
	 */
	private static boolean underTheSwim(LocalPlayer player, FollowPath path, int segment, WorldScanner scanner, double floor) {
		if (!player.isInWater() || path.segmentType(segment) != MoveType.SWIM) {
			return false;
		}
		int x = Mth.floor(player.getX());
		int z = Mth.floor(player.getZ());
		for (int y = Mth.floor(player.getY() + 0.5); y < Mth.floor(floor); y++) {
			if (!scanner.cell(x, y, z).water()) {
				return false;
			}
		}
		return true;
	}

	private static boolean isAheadBlocked(FollowPath path, FollowPath.Projection projection, WorldScanner scanner, double speed) {
		scanner.invalidate();
		List<AStarPathfinder.Node> nodes = path.rawNodes();
		int startIndex = closestNode(nodes, path.point(projection.segment()));
		// At high speed the same warning time covers more ground, so look further down the route.
		double range = Math.max(VALIDATE_MIN_BLOCKS, speed * VALIDATE_SECONDS_AHEAD);
		double walked = 0.0;
		for (int i = startIndex; i < nodes.size() && walked <= range; i++) {
			AStarPathfinder.Node node = nodes.get(i);
			if (i > startIndex) {
				AStarPathfinder.Node previous = nodes.get(i - 1);
				walked += Math.abs(node.x - previous.x) + Math.abs(node.z - previous.z);
			}
			double stand = scanner.standHeight(node.x, node.y, node.z);
			if (Double.isNaN(stand) || !scanner.fits(node.x, node.z, stand)) {
				return true;
			}
		}
		return false;
	}

	private static int closestNode(List<AStarPathfinder.Node> nodes, Vec3 point) {
		int best = 0;
		double bestSquared = Double.POSITIVE_INFINITY;
		for (int i = 0; i < nodes.size(); i++) {
			AStarPathfinder.Node node = nodes.get(i);
			double dx = node.x + 0.5 - point.x;
			double dy = node.standY - point.y;
			double dz = node.z + 0.5 - point.z;
			double squared = dx * dx + dy * dy + dz * dz;
			if (squared < bestSquared) {
				bestSquared = squared;
				best = i;
			}
		}
		return best;
	}
}
