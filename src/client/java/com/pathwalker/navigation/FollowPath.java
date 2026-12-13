package com.pathwalker.navigation;

import java.util.List;
import net.minecraft.world.phys.Vec3;

/** A smoothed polyline the movement code follows by distance travelled instead of by waypoint. */
public final class FollowPath {
	public record Projection(int segment, double distance, double lateral) {}

	private final Vec3[] points;
	private final MoveType[] segmentTypes;
	private final double[] cumulative;
	/** For each section, whether it starts at the top of a jump: the section before it is a jump that rises more than a step. */
	private final boolean[] startsOnALedge;
	/** For each section, whether it starts at the bottom of a fall: the section before it is a drop or gap jump down more than a step. */
	private final boolean[] startsBelowADrop;
	/** For each point, how far the route has come down its drop sections before it: their heights, added up. */
	private final double[] descentBefore;
	/** For each point, how far the route has gone up its jumps onto ledges before it: their rises, added up. */
	private final double[] ascentBefore;
	private final List<AStarPathfinder.Node> rawNodes;
	private boolean complete;

	public FollowPath(List<Vec3> points, List<MoveType> segmentTypes, List<AStarPathfinder.Node> rawNodes, boolean complete) {
		this.points = points.toArray(new Vec3[0]);
		this.segmentTypes = segmentTypes.toArray(new MoveType[0]);
		this.rawNodes = rawNodes;
		this.complete = complete;
		this.cumulative = new double[this.points.length];
		for (int i = 1; i < this.points.length; i++) {
			cumulative[i] = cumulative[i - 1] + segmentLength(i - 1);
		}
		this.descentBefore = new double[this.points.length];
		for (int i = 1; i < this.points.length; i++) {
			descentBefore[i] = descentBefore[i - 1] + dropHeight(i - 1);
		}
		this.ascentBefore = new double[this.points.length];
		for (int i = 1; i < this.points.length; i++) {
			ascentBefore[i] = ascentBefore[i - 1] + (risesOntoLedge(i - 1) ? this.points[i].y - this.points[i - 1].y : 0.0);
		}
		this.startsOnALedge = new boolean[this.segmentTypes.length];
		this.startsBelowADrop = new boolean[this.segmentTypes.length];
		for (int i = 1; i < this.segmentTypes.length && i < this.points.length - 1; i++) {
			MoveType before = this.segmentTypes[i - 1];
			startsOnALedge[i] = (before == MoveType.JUMP_UP || before == MoveType.GAP_JUMP)
				&& this.points[i].y - this.points[i - 1].y > LEDGE_MIN_RISE;
			startsBelowADrop[i] = (before == MoveType.DROP || before == MoveType.GAP_JUMP)
				&& this.points[i - 1].y - this.points[i].y > LEDGE_MIN_RISE;
		}
	}

	/** Whether this section is a jump (up, or across a gap) that ends more than a step higher than it starts: up onto a ledge. */
	public boolean risesOntoLedge(int segment) {
		if (segment < 0 || segment >= points.length - 1) {
			return false;
		}
		MoveType type = segmentTypes[Math.min(segment, segmentTypes.length - 1)];
		return (type == MoveType.JUMP_UP || type == MoveType.GAP_JUMP) && points[segment + 1].y - points[segment].y > LEDGE_MIN_RISE;
	}

	/** Whether this section is a drop, or a jump across a gap, that ends more than a step lower than it starts: down onto a ledge. */
	public boolean fallsOntoLedge(int segment) {
		if (segment < 0 || segment >= points.length - 1) {
			return false;
		}
		MoveType type = segmentTypes[Math.min(segment, segmentTypes.length - 1)];
		return (type == MoveType.DROP || type == MoveType.GAP_JUMP) && points[segment].y - points[segment + 1].y > LEDGE_MIN_RISE;
	}

	/**
	 * Whether a player at this spot has got up onto the ledge that section i starts on: they are at about its height, and either
	 * within reach of the ledge point or past it in the direction the jump goes. Being high enough isn't enough by itself: a
	 * player hopping on the block below comes level with the ledge without ever being on it.
	 */
	private boolean hasReachedLedge(int i, double x, double y, double z) {
		Vec3 ledge = points[i];
		if (y < ledge.y - LEDGE_TOLERANCE) {
			return false;
		}
		double dx = x - ledge.x;
		double dz = z - ledge.z;
		// Over the ledge's block, by a tenth of a block at least, in both directions. Near enough to its middle isn't enough:
		// in the Dwarven Mines a player rising past the ledge 0.8 to the east of its middle, beside its block and only
		// touching it, counted as up on it, followed the route on back east over a gap, and came down on the ledge's corner
		// with 0.02 of a block to spare.
		if (Math.abs(dx) <= LEDGE_REACH && Math.abs(dz) <= LEDGE_REACH && dx * dx + dz * dz <= LEDGE_REACH_DIAGONAL * LEDGE_REACH_DIAGONAL) {
			return true;
		}
		Vec3 takeOff = points[i - 1];
		double jx = ledge.x - takeOff.x;
		double jz = ledge.z - takeOff.z;
		double lengthSquared = jx * jx + jz * jz;
		// A jump straight up has no direction to be past: height is all there is.
		return lengthSquared < 1.0E-9 || ((x - takeOff.x) * jx + (z - takeOff.z) * jz) / lengthSquared >= 1.0;
	}

	/**
	 * How far a drop section comes down; nothing for any other kind. A fall into water (fallsIntoWater) counts for
	 * WATER_FALL_CREDIT_BLOCKS at most, however deep. Credited block for block, those falls (twenty blocks and more) were worth
	 * more to the planner than anything else in its horizon, so it came at a one-block hole above a 21-block fall into a pool
	 * on Galatea at full sprint and jumped at the lip. Credited nothing, standing at that hole's lip scored as well as going
	 * down it, and the player stood there or detoured (F018).
	 */
	private double dropHeight(int segment) {
		if (segment < 0 || segment >= points.length - 1) {
			return 0.0;
		}
		if (segmentTypes[Math.min(segment, segmentTypes.length - 1)] == MoveType.DROP) {
			return Math.max(0.0, points[segment].y - points[segment + 1].y);
		}
		if (WATER_DESCENT && fallsIntoWater(segment)) {
			return Math.min(WATER_FALL_CREDIT_BLOCKS, points[segment].y - points[segment + 1].y);
		}
		return 0.0;
	}

	/**
	 * Whether a section is a fall into water from the land: a swimming section that starts where walking ends and comes down
	 * WATER_FALL_MIN_BLOCKS or more. To the planner that is a drop, with a hole to go down and a rim beside it. Swimming down
	 * under water isn't a fall, and a step down into the water has no hole to miss.
	 */
	public boolean fallsIntoWater(int segment) {
		if (segment < 0 || segment + 1 >= points.length || segmentType(segment) != MoveType.SWIM
			|| segment > 0 && segmentType(segment - 1) == MoveType.SWIM) {
			return false;
		}
		return points[segment].y - points[segment + 1].y >= WATER_FALL_MIN_BLOCKS;
	}

	/** A swimming section from the land that comes down this far is a fall into water. */
	private static final double WATER_FALL_MIN_BLOCKS = 2.0;
	/**
	 * What a fall into water counts for as a drop, in blocks, at most: as much as a modest drop, enough that falling in beats
	 * standing at the lip by more than brushing the hole's sides costs (about a block), and no more.
	 */
	private static final double WATER_FALL_CREDIT_BLOCKS = 3.0;
	/** Whether a fall into water counts as coming down a drop, up to WATER_FALL_CREDIT_BLOCKS (F018). */
	private static final boolean WATER_DESCENT = !"0".equals(System.getenv("PATHWALKER_WATER_DESCENT"));

	/**
	 * How far down the route's drops a player matched to this spot, at this height, has come: every drop before their section,
	 * and as much of the one they are on as they have fallen, if they are over it. Distance along the route is measured flat,
	 * so a drop counts for its block or so of width there and nothing for its height: this is the rest. Standing part-way
	 * down counts for nothing: that is a ledge beside the hole, not the way down it.
	 */
	public double descent(Projection projection, double y, boolean standing) {
		int segment = projection.segment();
		double done = descentBefore[Math.min(segment, descentBefore.length - 1)];
		double height = dropHeight(segment);
		if (height > 0.0 && projection.lateral() <= DESCENT_REACH && (!standing || y <= points[segment + 1].y + DESCENT_BOTTOM_TOLERANCE)) {
			done += Math.max(0.0, Math.min(height, points[segment].y - y));
		}
		return done;
	}

	/**
	 * How far up the route's jumps onto ledges a player matched to this spot has come: the rises of every one before their
	 * section. A jump counts once the player is up on its ledge, which is when they are matched to the section after it (see
	 * project). Measured flat, a stair of jumps two up and one across was a block of progress for each jump, and with the
	 * God Potion's jump each one takes some 16 ticks: on Crimson Isle's stair to the east city the best plan's gain stayed
	 * under a block, and NO_WAY_ON replanned three times in 30 ticks on a stair being climbed as well as it can be.
	 */
	public double ascent(Projection projection) {
		return ascentBefore[Math.min(projection.segment(), ascentBefore.length - 1)];
	}

	/**
	 * How far a player has gone in under the ledge of the jump up they are matched to: past the point on the jump's line where
	 * their body first touches the ledge's block, with their body over the ledge's column and their feet below its top. Nothing
	 * anywhere else, nor in the air above the ledge, nor beside it. Measured flat, the jump's whole length was done once the
	 * player stood under its ledge, where a ledge has open space beneath it. Every jump from there hits the ceiling. On
	 * Crimson Isle a 3-block jump up had 2 blocks of headroom under its ledge. Every plan walked in under it and stood there,
	 * and the player was replanned round a 220-block detour (F017).
	 */
	public double underLedge(Projection projection, double x, double y, double z) {
		int segment = projection.segment();
		if (!risesOntoLedge(segment)) {
			return 0.0;
		}
		Vec3 a = points[segment];
		Vec3 b = points[segment + 1];
		if (y > b.y - LEDGE_TOLERANCE || Math.abs(x - b.x) >= LEDGE_BLOCK_TOUCH || Math.abs(z - b.z) >= LEDGE_BLOCK_TOUCH) {
			return 0.0;
		}
		return Math.max(0.0, projection.distance() - cumulative[segment] - ledgeTouchAlong(a, b));
	}

	/**
	 * How far along a jump's line, measured flat from its take-off, the body first touches the ledge's block: from there on the
	 * body's middle is within LEDGE_BLOCK_TOUCH of the ledge's middle both ways.
	 */
	private static double ledgeTouchAlong(Vec3 a, Vec3 b) {
		double dx = Math.abs(b.x - a.x);
		double dz = Math.abs(b.z - a.z);
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-9) {
			return 0.0;
		}
		double touch = 0.0;
		if (dx > 1.0E-9) {
			touch = Math.max(touch, (dx - LEDGE_BLOCK_TOUCH) / dx * length);
		}
		if (dz > 1.0E-9) {
			touch = Math.max(touch, (dz - LEDGE_BLOCK_TOUCH) / dz * length);
		}
		return Math.max(0.0, touch);
	}

	/** Half a block and half the body's width (0.3): nearer than this to a block's middle, both ways, the body is over it. */
	private static final double LEDGE_BLOCK_TOUCH = 0.8;

	/** Falling counts as coming down a drop only this near its line: further out, the player is going down beside it. */
	private static final double DESCENT_REACH = 1.0;
	/** Standing this near a drop's bottom is being down it. */
	private static final double DESCENT_BOTTOM_TOLERANCE = 0.6;

	/** Climbs are measured in three dimensions, since a ladder has no horizontal length at all. */
	private double segmentLength(int segment) {
		Vec3 a = points[segment];
		Vec3 b = points[segment + 1];
		double dx = b.x - a.x;
		double dz = b.z - a.z;
		double dy = segmentTypes[segment] == MoveType.CLIMB ? b.y - a.y : 0.0;
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	/** Whether the section from this point starts at the top of a jump up onto a ledge (see project). */
	public boolean startsOnALedge(int segment) {
		return segment > 0 && segment < startsOnALedge.length && startsOnALedge[segment];
	}

	/** Whether the section from this point starts at the foot of a drop (see project). */
	public boolean startsBelowADrop(int segment) {
		return segment > 0 && segment < startsBelowADrop.length && startsBelowADrop[segment];
	}

	/** Whether a player here counts as up on the ledge a section starts on, as project has it. */
	public boolean reachedLedge(int segment, double x, double y, double z) {
		return hasReachedLedge(segment, x, y, z);
	}

	/** How far above the foot of a drop a player may be and still count as down it, as project has it. */
	public static double dropTolerance() {
		return LEDGE_TOLERANCE;
	}

	/** The trip now goes on past this route's end (NavigationController.continueTo): it is a part of the way, as a far route's first leg is. */
	void reopen() {
		complete = false;
	}

	public boolean isComplete() {
		return complete;
	}

	public List<AStarPathfinder.Node> rawNodes() {
		return rawNodes;
	}

	public int size() {
		return points.length;
	}

	public Vec3 point(int index) {
		return points[index];
	}

	public MoveType segmentType(int segment) {
		return segmentTypes[Math.min(segment, segmentTypes.length - 1)];
	}

	public double length() {
		return cumulative[cumulative.length - 1];
	}

	public double distanceAtPoint(int index) {
		return cumulative[index];
	}

	/** How far the path bends at a point, in degrees. */
	public double turnAngleAt(int index) {
		if (index <= 0 || index >= points.length - 1) {
			return 0.0;
		}
		Vec3 a = points[index - 1];
		Vec3 b = points[index];
		Vec3 c = points[index + 1];
		double incoming = Math.atan2(b.z - a.z, b.x - a.x);
		double outgoing = Math.atan2(c.z - b.z, c.x - b.x);
		double difference = Math.toDegrees(outgoing - incoming);
		return Math.abs(((difference + 180.0) % 360.0 + 360.0) % 360.0 - 180.0);
	}

	public Vec3 end() {
		return points[points.length - 1];
	}

	/** Lowest ground the path expects on this segment, for telling a planned drop from a fall. */
	public double floorAt(int segment) {
		int s = Math.min(segment, points.length - 2);
		return Math.min(points[s].y, points[s + 1].y);
	}

	/** Lowest ground around this segment. Rollouts cross from one segment to the next, so they can't be judged by one alone. */
	public double floorNear(int segment) {
		double lowest = floorAt(segment);
		if (segment > 0) {
			lowest = Math.min(lowest, floorAt(segment - 1));
		}
		if (segment + 1 < points.length - 1) {
			lowest = Math.min(lowest, floorAt(segment + 1));
		}
		return lowest;
	}

	/**
	 * Lowest ground a landing on this section may come down on without having lost the route: floorNear, except on a section
	 * that starts up on a ledge (after a jump up onto it), where the level the jump started from is left out. Coming back down
	 * to that level means making the jump again; on the Dwarven Mines' climb to the King the planner, in the air over a step,
	 * went on for the next gap's far side and came down on the take-off level 2 blocks below, a cost the wider floor never saw.
	 */
	public double landingFloor(int segment) {
		if (segment > 0 && segment < startsOnALedge.length && startsOnALedge[segment]) {
			double lowest = floorAt(segment);
			if (segment + 1 < points.length - 1) {
				lowest = Math.min(lowest, floorAt(segment + 1));
			}
			return lowest;
		}
		return floorNear(segment);
	}

	/** The section a distance along the route falls in, counting on from a section that starts at or before it. */
	public int segmentAtDistance(double distance, int fromSegment) {
		int last = points.length - 2;
		int segment = Math.max(0, Math.min(fromSegment, last));
		while (segment < last && cumulative[segment + 1] <= distance) {
			segment++;
		}
		return segment;
	}

	public Vec3 pointAtDistance(double distance) {
		if (distance <= 0.0) {
			return points[0];
		}
		if (distance >= length()) {
			return end();
		}
		int low = 0;
		int high = points.length - 1;
		while (high - low > 1) {
			int mid = (low + high) >>> 1;
			if (cumulative[mid] <= distance) {
				low = mid;
			} else {
				high = mid;
			}
		}
		double span = cumulative[high] - cumulative[low];
		return span <= 1.0E-9 ? points[high] : points[low].lerp(points[high], (distance - cumulative[low]) / span);
	}

	/** A later pass is taken for the player's only when it runs within about 35 degrees of the one they are on. */
	private static final double LATER_SAME_WAY = 0.82;

	/**
	 * For a route that crosses itself (a module's loops): the same place matched to the route's later pass through it, within
	 * ahead blocks on and at least least on, or from itself where there is none. Where a loop crosses, the player standing at
	 * the crossing is matched to the first pass, which they have left (s63, s64).
	 */
	public Projection laterPass(double x, double y, double z, Projection from, double ahead, double least, double near) {
		int later = -1;
		// Only a later pass running the way this one does: where a loop crosses itself the player is on the pass they came
		// along, and a crossing pass taken for theirs dropped the loop between (s70: 41 blocks, then 4 blocks off it).
		int now = Math.min(Math.max(from.segment(), 0), points.length - 2);
		double alongX = points[now + 1].x - points[now].x;
		double alongZ = points[now + 1].z - points[now].z;
		double along = Math.hypot(alongX, alongZ);
		for (int i = from.segment() + 1; i < points.length - 1 && cumulative[i] - from.distance() <= ahead; i++) {
			Vec3 p = points[i];
			double dx = points[i + 1].x - p.x;
			double dz = points[i + 1].z - p.z;
			double length = Math.hypot(dx, dz);
			boolean sameWay = along < 1.0E-6 || length < 1.0E-6 || (dx * alongX + dz * alongZ) / (length * along) > LATER_SAME_WAY;
			if (sameWay && cumulative[i] - from.distance() > least && Math.abs(p.y - y) < 1.0 && Math.hypot(p.x - x, p.z - z) < Math.max(near, from.lateral() + 0.5)) {
				later = i;
			}
		}
		if (later < 0) {
			return from;
		}
		Projection on = project(x, y, z, later, 10.0);
		return on.distance() > from.distance() + least ? on : from;
	}

	/**
	 * Finds the closest point at or just ahead of the current segment, so stacked or looping paths can't skip ahead.
	 * Height only counts on climbs, and when the player is far above or below a segment, which keeps two routes stacked
	 * on top of each other apart.
	 */
	public Projection project(double x, double y, double z, int fromSegment, double searchAhead) {
		return project(x, y, z, fromSegment, searchAhead, -1);
	}

	/**
	 * As project, with the ledges and drops up to route point passedPoint taken as passed: a trajectory plan the player is
	 * following has passed them, by the same tests, on some tick of its own (TrajectoryPlanner.passedPoint), and the search
	 * reaches far enough past them to find the player.
	 */
	public Projection project(double x, double y, double z, int fromSegment, double searchAhead, int passedPoint) {
		int segments = points.length - 1;
		int start = Math.max(0, Math.min(fromSegment, segments - 1) - 1);
		double limit = cumulative[Math.min(Math.max(fromSegment, passedPoint) + 1, segments)] + searchAhead;
		double bestSquared = Double.POSITIVE_INFINITY;
		int bestSegment = start;
		double bestDistance = cumulative[start];
		double bestLateral = 0.0;
		for (int i = start; i < segments && cumulative[i] <= limit; i++) {
			// A section that starts at the top of a jump can only be reached by making the jump, so the player can't move on to
			// it, or to anything after it, until they have got up there. Routes that climb in a zigzag double back over
			// themselves: in the Mushroom Desert a gap jump ran straight over the block the player was still standing on, one
			// level down. Matched to it, they were credited with progress for standing there, and shuffling round on the block
			// beat jumping up for 13 ticks; matched to it again one ledge higher, they followed its direction along the lower
			// level and walked off the edge. On the Gold Mine cliff the same thing happened in mid-air: the section after the
			// ledge doubles back past it, the steering swung towards it before the landing, and the player missed the ledge.
			// Only sections not yet reached are held back. One the player is already on stays theirs through a dip or a hop.
			if (i > fromSegment && i > passedPoint && startsOnALedge[i] && !hasReachedLedge(i, x, y, z)) {
				break;
			}
			// The same the other way down: the player isn't past a drop until they have come down it. In the Hub's stairwell
			// a player who landed a third of a block wide stood on a neighbouring block level with the top of the next drop.
			// A block above a section still counted as on it, so they were matched to the section after that drop, followed
			// its direction along the wrong level, and came down on a shelf beside the route (a failed trip once, a spin once).
			if (i > fromSegment && i > passedPoint && startsBelowADrop[i] && y > points[i].y + LEDGE_TOLERANCE) {
				break;
			}
			Vec3 a = points[i];
			Vec3 b = points[i + 1];
			double abx = b.x - a.x;
			double aby = b.y - a.y;
			double abz = b.z - a.z;
			double t;
			if (segmentTypes[i] == MoveType.CLIMB) {
				double lengthSquared = abx * abx + aby * aby + abz * abz;
				t = lengthSquared < 1.0E-9 ? 0.0 : clamp01(((x - a.x) * abx + (y - a.y) * aby + (z - a.z) * abz) / lengthSquared);
			} else {
				double lengthSquared = abx * abx + abz * abz;
				t = lengthSquared < 1.0E-9 ? 0.0 : clamp01(((x - a.x) * abx + (z - a.z) * abz) / lengthSquared);
			}
			double px = a.x + abx * t - x;
			double pz = a.z + abz * t - z;
			double horizontal = px * px + pz * pz;
			double vertical;
			if (segmentTypes[i] == MoveType.CLIMB) {
				double py = a.y + aby * t - y;
				vertical = py * py;
			} else {
				double above = y - Math.max(a.y, b.y) - HEIGHT_TOLERANCE;
				double below = Math.min(a.y, b.y) - y - HEIGHT_TOLERANCE;
				double off = Math.max(0.0, Math.max(above, below));
				vertical = off * off;
			}
			double squared = horizontal + vertical;
			// Stepping back along the route puts the aim point behind the player and turns them round, so it has to be clearly right.
			double score = i < fromSegment ? squared + BACKWARD_PENALTY : squared;
			// A jump up is done once the player is up on its ledge, so a tie with the section from there goes to that one. Where
			// the route doubles back from the top of a stair, along the same line (Galatea's west hill: a stair of jumps up
			// southwards, then a gap jump straight back north over it), the player on the top step is as near the last jump up as
			// the gap jump, all the way along; kept on the jump up, the way to the gap was backwards, every plan scored the same
			// as standing, and the player stood two seconds changing keys every tick until a stall replanned the route.
			if (i + 1 < segments && startsOnALedge[i + 1] && y >= points[i + 1].y - JUMP_DONE_TOLERANCE && hasReachedLedge(i + 1, x, y, z)) {
				score += JUMP_DONE_PENALTY;
			}
			// And a jump or drop down onto a ledge once the player is down on it, level with the ledge. On Galatea's south-west
			// cliff the route makes an 8-block gap jump west, 2 blocks down onto a ledge, then falls back east a block into a
			// 19-block shaft of water, along the same line. On the ledge the player was as near the gap jump as the fall, the
			// tie kept them on the gap jump, so the way into the shaft was backwards and the steering aimed back at the ledge:
			// every plan the planner weighed ended there, and the player hopped on the ledge for 3.5 s until a replan (F015).
			if (DROP_DONE && i + 1 < segments && startsBelowADrop[i + 1] && y <= points[i + 1].y + JUMP_DONE_TOLERANCE
				&& hasReachedLedge(i + 1, x, y, z)) {
				score += JUMP_DONE_PENALTY;
			}
			// The same for a fall into water once the player is down in it. At the foot of Galatea's south-west cliff the route
			// falls 19 blocks into a pond, a block east, and swims on west from the bottom. Kept on the fall, the steering aimed
			// on east past its bottom (it never aims beyond the bottom of a drop), away from the swim, and the player swam round
			// that spot for a second and a half until a stall replanned the route.
			if (i + 1 < segments && segmentTypes[i] == MoveType.SWIM && points[i].y - points[i + 1].y > LEDGE_MIN_RISE
				&& y <= points[i + 1].y + LEDGE_TOLERANCE) {
				score += JUMP_DONE_PENALTY;
			}
			if (score < bestSquared - 1.0E-9) {
				bestSquared = score;
				bestSegment = i;
				bestDistance = cumulative[i] + (cumulative[i + 1] - cumulative[i]) * t;
				bestLateral = Math.sqrt(horizontal);
			}
		}
		return new Projection(bestSegment, bestDistance, bestLateral);
	}

	/**
	 * How far above or below a segment the player can be before height counts against it. It covers a normal jump, but no more:
	 * at 3 blocks, the floors of a spiral stair (2 to 3 blocks apart) all matched, the current segment hopped between them,
	 * and the aim point swung behind the player, spinning the camera.
	 */
	private static final double HEIGHT_TOLERANCE = 1.5;
	private static final double BACKWARD_PENALTY = 1.0;
	/** Up on a jump's ledge (feet no lower than this below it), the jump counts as done ... */
	private static final double JUMP_DONE_TOLERANCE = 0.1;
	/** ... and is charged this much (squared blocks, a fifth of a block) against the section after it: ties go on. */
	private static final double JUMP_DONE_PENALTY = 0.04;
	/** Whether a jump or drop down onto a ledge counts as done once the player is down on it, as a jump up does (F015). */
	private static final boolean DROP_DONE = !"0".equals(System.getenv("PATHWALKER_DROP_DONE"));
	/**
	 * A jump counts as going up onto a ledge when it rises more than a step. The player has reached the ledge once no more than
	 * LEDGE_TOLERANCE below it and within LEDGE_REACH of the ledge point in each direction (or past it): their body, 0.3 a
	 * side, then lies a tenth of a block over the ledge's block. That is under a block, so a player on the neighbouring
	 * block one level down is never within reach, and nor is one only touching the ledge's side. LEDGE_REACH_DIAGONAL is
	 * the old reach, kept for the corners.
	 */
	private static final double LEDGE_MIN_RISE = 0.6;
	private static final double LEDGE_TOLERANCE = 0.6;
	private static final double LEDGE_REACH = 0.7;
	private static final double LEDGE_REACH_DIAGONAL = 0.9;

	private static double clamp01(double value) {
		return Math.max(0.0, Math.min(1.0, value));
	}
}
