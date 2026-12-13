package com.pathwalker.navigation;

import com.pathwalker.movement.MovementProfile;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Turns block-by-block A* output into long straight runs, keeping jumps, drops and climbs pinned where A* put them. It can
 * then round walking corners into curves, so the player follows a continuous line rather than aiming at one point after another.
 */
public final class PathSmoother {
	/**
	 * Set while a caller lays the route out point by point (NavigationController.continueTo, the Sand Miner's loops): the
	 * route's shape is the point of it, so a straight line replaces only nodes that lie along it (within KEEP_SHAPE_BLOCKS),
	 * and a route that comes round on itself is left to. A trip's route is tidied as ever.
	 */
	public static volatile boolean keepShape;
	private static final double KEEP_SHAPE_BLOCKS = 0.6;

	/** How far the nodes between two of a route lie from the straight line joining them, at most, in blocks. */
	private static double offLine(List<AStarPathfinder.Node> nodes, int from, int to) {
		AStarPathfinder.Node a = nodes.get(from);
		AStarPathfinder.Node b = nodes.get(to);
		double dx = b.x - a.x;
		double dz = b.z - a.z;
		double length = Math.hypot(dx, dz);
		double most = 0.0;
		for (int i = from + 1; i < to && length > 0.0; i++) {
			AStarPathfinder.Node node = nodes.get(i);
			most = Math.max(most, Math.abs((node.x - a.x) * dz - (node.z - a.z) * dx) / length);
		}
		return most;
	}
	private static final double SAMPLE_STEP = 0.25;
	private static final double SIDE_EXTRA = 0.04;
	private static final double MIN_CURVE_DEGREES = 8.0;
	private static final double MAX_CURVE_DEGREES = 150.0;
	private static final double MIN_CURVE_REACH = 0.4;
	private static final double CURVE_REACH_BLOCKS = 2.0;
	private static final double CURVE_REACH_PER_SPEED = 6.0;
	private static final int CURVE_SAMPLES = 3;
	private static final int MIN_DOUBLE_BACK_NODES = 2;
	/** Corridor centring: sections shorter than this aren't measured, nor passages wider than CORRIDOR_MAX_WIDTH blocks. */
	private static final double CORRIDOR_MIN_LENGTH = 3.0;
	private static final double CORRIDOR_MAX_WIDTH = 4.0;
	/** Keeping to the middle (PathWalkerConfig.keepToMiddle): room is measured further out, wider spaces are centred, and the line may move further. */
	private static final double MIDDLE_MAX_WIDTH = 9.0;
	private static final double MIDDLE_PROBE_MAX = 5.0;
	private static final double MIDDLE_MAX_SHIFT = 1.5;
	/** A line carried sideways gets this many blocks along for each block across, so a big move is a slant and not a step. */
	private static final double EASE_PER_SHIFT = 2.5;
	/** Two walking sections that turn less than this where they meet become one straight section, if that is walkable. */
	private static final double STRAIGHT_DEGREES = 4.0;
	private static final double CORRIDOR_SAMPLE_STEP = 1.0;
	private static final double CORRIDOR_PROBE_STEP = 0.25;
	private static final double CORRIDOR_PROBE_MAX = 3.0;
	/** Shifts smaller than this aren't worth making; larger than this are capped, since the measure is per column. */
	private static final double CORRIDOR_MIN_SHIFT = 0.1;
	private static final double CORRIDOR_MAX_SHIFT = 0.75;
	/** How far in from each end of a centred section the line reaches the middle. */
	private static final double CORRIDOR_EASE_BLOCKS = 1.0;
	/**
	 * Route variety's bend in the open (bendInOpen): only straight walks at least this long bend, by at most a tenth of their
	 * length, and not by less than BEND_MIN_BLOCKS; the side bent towards must have a block of room to spare beyond the bend.
	 */
	private static final double BEND_MIN_LENGTH = 10.0;
	private static final double BEND_LENGTH_PER_BLOCK = 10.0;
	private static final double BEND_MIN_BLOCKS = 0.15;
	private static final double BEND_SPARE_ROOM = 1.0;

	/** Walking sections moved onto a corridor centreline since the last reset, for the benchmark log. */
	private static int centredSections;

	static synchronized void noteCentred(int sections) {
		centredSections += sections;
	}

	public static synchronized int takeCentredSections() {
		int count = centredSections;
		centredSections = 0;
		return count;
	}

	private final WorldScanner scanner;
	private final double sideMargin;
	private final double maxStep;
	private final double maxCurveReach;
	private final boolean curved;
	private final boolean keepToPaths;
	private final boolean keepToMiddle;
	private final double maxWidth;
	private final double probeMax;
	private final double maxShift;
	/** This trip's route variety (RouteVariety), which leans and bends the line; null when routes are not varied. */
	private final RouteVariety variety;
	/** How much more rough ground a straightened line may cross than the nodes it replaces, in blocks: a clipped corner. */
	private static final double OFF_PATH_SLACK = 0.75;
	private static final double OFF_PATH_SAMPLE_STEP = 0.5;

	public PathSmoother(WorldScanner scanner, MovementProfile profile, boolean curved) {
		this(scanner, profile, curved, false, false);
	}

	/** keepToPaths: straightening may not take the line off a built surface the A* route kept to (PathWalkerConfig.preferPaths). */
	public PathSmoother(WorldScanner scanner, MovementProfile profile, boolean curved, boolean keepToPaths, boolean keepToMiddle) {
		this.keepToPaths = keepToPaths;
		this.keepToMiddle = keepToMiddle;
		this.maxWidth = keepToMiddle ? MIDDLE_MAX_WIDTH : CORRIDOR_MAX_WIDTH;
		this.probeMax = keepToMiddle ? MIDDLE_PROBE_MAX : CORRIDOR_PROBE_MAX;
		this.maxShift = keepToMiddle ? MIDDLE_MAX_SHIFT : CORRIDOR_MAX_SHIFT;
		this.scanner = scanner;
		this.sideMargin = profile.width / 2.0 + SIDE_EXTRA;
		this.maxStep = profile.stepHeight;
		this.maxCurveReach = CURVE_REACH_BLOCKS + profile.steadyMovePerTick() * CURVE_REACH_PER_SPEED;
		this.curved = curved;
		this.variety = curved ? RouteVariety.current() : null;
	}

	public FollowPath smooth(List<AStarPathfinder.Node> route, boolean complete) {
		List<AStarPathfinder.Node> nodes = clean(route);
		Piece piece = smoothPiece(nodes);
		centredSections += piece.centred();
		return new FollowPath(piece.points(), piece.types(), nodes, complete);
	}

	/** A smoothed stretch: its points (the first and last at their A* nodes' centres), section types and corridor sections centred. */
	public record Piece(List<Vec3> points, List<MoveType> types, int centred) {}

	/** The A* route with any back-and-forth taken out, which is what every piece is cut from. */
	public List<AStarPathfinder.Node> clean(List<AStarPathfinder.Node> route) {
		return curved && !keepShape ? removeDoubleBacks(route) : route;
	}

	/**
	 * Smooths one run of nodes on its own. Every step of smoothing only looks forward from where it is or at a point's
	 * neighbours, so smoothing a route piece by piece gives the same lines inside each piece as smoothing it whole; only the
	 * joins stay at their nodes, unrounded. That lets the route ahead be optimised while the player is already moving.
	 */
	public Piece smoothPiece(List<AStarPathfinder.Node> nodes) {
		return smoothPiece(nodes, null, false);
	}

	/**
	 * The same, for a piece cut from a longer route. start is where the line before this piece really ends, when that isn't
	 * the first node's centre; walksOn says the route goes on walking past the last node. Both are for passages: a piece cut
	 * from the middle of one hands its line on from the middle of the passage instead of bringing it back to a block centre
	 * at each cut (see centreInCorridors).
	 */
	public Piece smoothPiece(List<AStarPathfinder.Node> nodes, Vec3 start, boolean walksOn) {
		List<Vec3> points = new ArrayList<>();
		List<MoveType> types = new ArrayList<>();
		points.add(center(nodes.get(0)));
		int anchor = 0;
		while (anchor < nodes.size() - 1) {
			int next = anchor + 1;
			MoveType type = nodes.get(next).via;
			if (type == MoveType.WALK) {
				// Rough ground the nodes from the anchor to the candidate walk over, in blocks: what a straight line may cross too.
				double roughByNodes = keepToPaths && !isOnPath(nodes.get(next)) ? distance(nodes.get(anchor), nodes.get(next)) : 0.0;
				// Whether the nodes from the anchor on keep WALL_ROOM clear of walls and edges, so far.
				boolean nodesClear = curved && isClearLine(nodes.get(anchor), nodes.get(next));
				for (int candidate = anchor + 2; candidate < nodes.size(); candidate++) {
					if (nodes.get(candidate).via != MoveType.WALK || !isWalkableLine(nodes.get(anchor), nodes.get(candidate))) {
						break;
					}
					if (keepShape && offLine(nodes, anchor, candidate) > KEEP_SHAPE_BLOCKS) {
						break;
					}
					if (curved) {
						nodesClear = nodesClear && isClearLine(nodes.get(candidate - 1), nodes.get(candidate));
						// Where the route keeps its distance from walls, so must the line that replaces it.
						if (nodesClear && !isClearLine(nodes.get(anchor), nodes.get(candidate))) {
							break;
						}
					}
					if (keepToPaths) {
						if (!isOnPath(nodes.get(candidate))) {
							roughByNodes += distance(nodes.get(candidate - 1), nodes.get(candidate));
						}
						// A* went round by the road; the straight line between two points on it cuts the corner across the stone.
						// Straightening is for tidying a line, not for undoing the route, so it stops where it would leave the road.
						if (roughAlong(nodes.get(anchor), nodes.get(candidate)) > roughByNodes + OFF_PATH_SLACK) {
							break;
						}
					}
					next = candidate;
				}
			} else if (type == MoveType.SWIM && curved) {
				next = swimLineEnd(nodes, anchor, next);
			}
			points.add(center(nodes.get(next)));
			types.add(type);
			anchor = next;
		}
		if (points.size() == 1) {
			points.add(points.get(0));
			types.add(MoveType.WALK);
		}
		if (!curved) {
			if (start != null) {
				points.set(0, start);
			}
			return new Piece(points, types, 0);
		}
		int centred = centreInCorridors(points, types, start, walksOn);
		if (keepToMiddle) {
			straighten(points, types);
		}
		pullStraight(points, types);
		if (variety != null) {
			bendInOpen(points, types);
		}
		return roundCorners(points, types, centred);
	}

	/**
	 * Moves the walking line to the middle of the room it has. A* puts every point at a block centre and the shortest line
	 * between them runs along the inside wall of every bend, so left alone the line hugs walls: a quarter of a body from
	 * the side of a two-wide tunnel, along one edge of a five-wide walkway.
	 *
	 * The points move, and the sections stay straight lines between them. At each point the line walks through, the room to
	 * either side is measured across the way the line runs there: how far the whole body could stand on the same floor, clear
	 * of walls, drops and hazards (and, on a built track, still on the track). Where there is a side within reach, the point
	 * goes to the middle, or as far towards it as maxShift allows. A long section whose ends have nothing beside them but
	 * whose length runs through a passage gets two new points part-way along, carrying it over to the middle and back on a
	 * shallow slant. In open ground nothing moves, since the direct line is already the best one.
	 *
	 * Points where a jump, drop or climb begins or ends stay exactly where A* put them, as does the last point of a route.
	 * The ends of a piece cut from the middle of a walk are ordinary points on the line: start is where the piece before
	 * left its last point, and walksOn says the route walks on past this piece, so its last point may move too. Every moved
	 * stretch is checked against the world, and a point that can't move the whole way tries half, then stays.
	 *
	 * The version before this slid each straight section sideways by its own amount and joined it back to its unmoved ends
	 * with a short diagonal at each. Every end was then a sideways step: half a block every 15 to 40 blocks along a
	 * straight walkway in the Dwarven Mines, where a route optimised a window at a time is cut, and worse once sections could
	 * move further. Returns how many points moved or were added.
	 */
	int centreInCorridors(List<Vec3> points, List<MoveType> types, Vec3 start, boolean walksOn) {
		int count = points.size();
		List<Vec3> placed = new ArrayList<>(points);
		if (start != null) {
			placed.set(0, start);
		}
		int moved = 0;
		for (int v = 1; v < count; v++) {
			boolean last = v == count - 1;
			// Arriving or leaving by a jump, a drop or a climb, or the real end of the route: the point stays.
			if (types.get(v - 1) != MoveType.WALK || !last && types.get(v) != MoveType.WALK || last && !walksOn) {
				continue;
			}
			Vec3 p = points.get(v);
			Vec3 before = points.get(v - 1);
			double inX = p.x - before.x;
			double inZ = p.z - before.z;
			double inLength = Math.sqrt(inX * inX + inZ * inZ);
			if (inLength < 1.0E-6) {
				continue;
			}
			double wayX = inX / inLength;
			double wayZ = inZ / inLength;
			if (!last) {
				Vec3 after = points.get(v + 1);
				double outX = after.x - p.x;
				double outZ = after.z - p.z;
				double outLength = Math.sqrt(outX * outX + outZ * outZ);
				if (outLength < 1.0E-6) {
					continue;
				}
				wayX += outX / outLength;
				wayZ += outZ / outLength;
				double wayLength = Math.sqrt(wayX * wayX + wayZ * wayZ);
				// The line all but doubles back here, so it has no one direction to measure across.
				if (wayLength < 0.5) {
					continue;
				}
				wayX /= wayLength;
				wayZ /= wayLength;
			}
			double sideX = -wayZ;
			double sideZ = wayX;
			double left = freeDistance(p.x, p.z, sideX, sideZ, p.y);
			double right = freeDistance(p.x, p.z, -sideX, -sideZ, p.y);
			if (left + right >= maxWidth) {
				continue;
			}
			double offset = Mth.clamp((left - right) / 2.0 + lean(p.x, p.z, left, right), -maxShift, maxShift);
			if (Math.abs(offset) < CORRIDOR_MIN_SHIFT) {
				continue;
			}
			for (double share = 1.0; share >= 0.5; share -= 0.5) {
				Vec3 q = new Vec3(p.x + sideX * offset * share, p.y, p.z + sideZ * offset * share);
				if (sectionWalkable(placed.get(v - 1), q) && (last || sectionWalkable(q, placed.get(v + 1)))) {
					placed.set(v, q);
					moved++;
					break;
				}
			}
		}

		List<Vec3> outPoints = new ArrayList<>();
		List<MoveType> outTypes = new ArrayList<>();
		outPoints.add(placed.get(0));
		for (int i = 0; i < types.size(); i++) {
			Vec3 a = placed.get(i);
			Vec3 b = placed.get(i + 1);
			if (types.get(i) == MoveType.WALK) {
				double dx = b.x - a.x;
				double dz = b.z - a.z;
				double length = Math.sqrt(dx * dx + dz * dz);
				if (length >= CORRIDOR_MIN_LENGTH && Math.abs(b.y - a.y) <= maxStep) {
					double ux = dx / length;
					double uz = dz / length;
					double sideX = -uz;
					double sideZ = ux;
					double sum = 0.0;
					int samples = 0;
					int constrained = 0;
					for (double along = CORRIDOR_SAMPLE_STEP * 0.5; along < length; along += CORRIDOR_SAMPLE_STEP) {
						double floor = a.y + (b.y - a.y) * along / length;
						double left = freeDistance(a.x + ux * along, a.z + uz * along, sideX, sideZ, floor);
						double right = freeDistance(a.x + ux * along, a.z + uz * along, -sideX, -sideZ, floor);
						samples++;
						if (left + right < maxWidth) {
							constrained++;
							sum += (left - right) / 2.0 + lean(a.x + ux * along, a.z + uz * along, left, right);
						}
					}
					// A passage, not a gap in the open: most of the section must have a side within reach, or its middle means nothing.
					if (samples > 0 && constrained * 3 >= samples * 2) {
						double offset = Mth.clamp(sum / constrained, -maxShift, maxShift);
						// Each end needs room for its slant, with something left between them, or the line gives up some of the move.
						double room = (length - 1.0) / 2.0 / EASE_PER_SHIFT;
						offset = Mth.clamp(offset, -room, room);
						double ease = Math.max(CORRIDOR_EASE_BLOCKS, Math.abs(offset) * EASE_PER_SHIFT);
						if (Math.abs(offset) >= CORRIDOR_MIN_SHIFT && length >= 2.0 * ease + 1.0) {
							Vec3 in = new Vec3(a.x + ux * ease + sideX * offset, a.y + (b.y - a.y) * ease / length, a.z + uz * ease + sideZ * offset);
							Vec3 out = new Vec3(b.x - ux * ease + sideX * offset, b.y - (b.y - a.y) * ease / length, b.z - uz * ease + sideZ * offset);
							if (sectionWalkable(a, in) && sectionWalkable(in, out) && sectionWalkable(out, b)) {
								outPoints.add(in);
								outTypes.add(MoveType.WALK);
								outPoints.add(out);
								outTypes.add(MoveType.WALK);
								moved++;
							}
						}
					}
				}
			}
			outPoints.add(b);
			outTypes.add(types.get(i));
		}
		points.clear();
		points.addAll(outPoints);
		types.clear();
		types.addAll(outTypes);
		return moved;
	}

	/**
	 * With route variety, how far off the middle of the room the line leans here: towards one side by up to a share of the room
	 * on that side, the side and the share changing slowly along the ground (RouteVariety.lean). Without it, nothing.
	 */
	private double lean(double x, double z, double left, double right) {
		return variety == null ? 0.0 : variety.lean(x, z) * variety.leanShare() * (left + right) / 2.0;
	}

	/**
	 * With route variety, a long straight walk bends a little to one side at its middle, as nobody walks to a ruler: by up to
	 * RouteVariety.bendBlocks, never more than a tenth of its length, and only where there is a block of room to spare on that
	 * side and both halves are walkable. Otherwise it stays straight. The ends of every section stay where they were.
	 */
	private void bendInOpen(List<Vec3> points, List<MoveType> types) {
		for (int i = 0; i < types.size(); i++) {
			if (types.get(i) != MoveType.WALK) {
				continue;
			}
			Vec3 a = points.get(i);
			Vec3 b = points.get(i + 1);
			double dx = b.x - a.x;
			double dz = b.z - a.z;
			double length = Math.sqrt(dx * dx + dz * dz);
			if (length < BEND_MIN_LENGTH || Math.abs(b.y - a.y) > maxStep) {
				continue;
			}
			double mx = (a.x + b.x) / 2.0;
			double my = (a.y + b.y) / 2.0;
			double mz = (a.z + b.z) / 2.0;
			double offset = variety.lean(mx, mz) * Math.min(variety.bendBlocks(), length / BEND_LENGTH_PER_BLOCK);
			if (Math.abs(offset) < BEND_MIN_BLOCKS) {
				continue;
			}
			double sideX = -dz / length;
			double sideZ = dx / length;
			double toward = Math.signum(offset);
			if (freeDistance(mx, mz, sideX * toward, sideZ * toward, my) < Math.abs(offset) + BEND_SPARE_ROOM) {
				continue;
			}
			Vec3 bend = new Vec3(mx + sideX * offset, my, mz + sideZ * offset);
			if (sectionWalkable(a, bend) && sectionWalkable(bend, b)) {
				points.add(i + 1, bend);
				types.add(i + 1, MoveType.WALK);
				i++;
			}
		}
	}

	/** How far from this spot, in this direction, the player's whole body still stands clear on the same floor. */
	private double freeDistance(double px, double pz, double dirX, double dirZ, double floor) {
		double previous = floor;
		// On a built track the room ends where the track does: its middle is what counts, not the middle of the open
		// ground it crosses.
		boolean trackOnly = keepToPaths && keepToMiddle && isPathAt(Mth.floor(px), Mth.floor(pz), floor);
		for (double d = CORRIDOR_PROBE_STEP; d <= probeMax; d += CORRIDOR_PROBE_STEP) {
			double edge = d + sideMargin;
			int x = Mth.floor(px + dirX * edge);
			int z = Mth.floor(pz + dirZ * edge);
			double next = floorNear(x, z, previous);
			if (Double.isNaN(next) || trackOnly && !isPathAt(x, z, next)) {
				return d - CORRIDOR_PROBE_STEP;
			}
			previous = next;
		}
		return probeMax;
	}

	private boolean isPathAt(int x, int z, double stand) {
		return scanner.pathArea(x, Mth.floor(stand + 1.0E-6), z);
	}

	/**
	 * Takes out points the line barely turns at. Centring moves each straight section by its own amount, and a route
	 * optimised a window at a time is cut every 15 to 40 blocks, so a long straight walkway ends up as several sections
	 * a hair off one line. Where two walking sections meet at less than STRAIGHT_DEGREES and the single line between
	 * their far ends is walkable, they become that line. The first and last points never move.
	 */
	private void straighten(List<Vec3> points, List<MoveType> types) {
		for (int i = 1; i < points.size() - 1; ) {
			if (types.get(i - 1) == MoveType.WALK && types.get(i) == MoveType.WALK) {
				Vec3 a = points.get(i - 1);
				Vec3 b = points.get(i);
				Vec3 c = points.get(i + 1);
				double turn = Math.abs(Mth.wrapDegrees(Math.toDegrees(Math.atan2(c.z - b.z, c.x - b.x) - Math.atan2(b.z - a.z, b.x - a.x))));
				if (turn < STRAIGHT_DEGREES && sectionWalkable(a, c)) {
					points.remove(i);
					types.remove(i);
					continue;
				}
			}
			i++;
		}
	}

	/**
	 * Takes the zigzag out of a walking line. Centring measures the room at each point on its own, across the way the line
	 * runs there, so along a cave floor whose walls come and go every point lands at a different middle: half a block to one
	 * side, then a block to the other. Seen from the player that was a line turning 35 to 50 degrees every two or three
	 * blocks on flat ground, a box at every turn, "it went to the left when it should have just kept going straight" (the
	 * Royal Mines approach in the Dwarven Mines). Wherever the straight line past a point keeps PULL_CLEARANCE of open,
	 * level ground on both sides beyond the body, the point goes. That keeps what centring is for, room between the player
	 * and walls and edges, without the weave; where there is less room than that, the centred points stay as they were.
	 * Only points within PULL_MAX_OFFSET of the straight line go, so a real bend round something stays a bend. Points where
	 * a jump, drop or climb begins or ends, and the first and last points, never move.
	 */
	private void pullStraight(List<Vec3> points, List<MoveType> types) {
		for (int i = 1; i < points.size() - 1; ) {
			if (canPull(points, types, i)) {
				points.remove(i);
				types.remove(i);
				// The point before may come out too, now that it lines up with the next one.
				i = Math.max(1, i - 1);
				continue;
			}
			i++;
		}
	}

	/**
	 * The same across the join where a window of a route optimised a window at a time (ProgressiveRoute) meets the window
	 * before it. Each window is straightened on its own, so the line went back through the node at every join, a kink every
	 * window along a straight walk. Points from firstMovable on may go (the player can't be on the sections they end); only
	 * the few round the join are tried, so the cost stays that of a handful of line checks.
	 */
	public void pullJoin(List<Vec3> points, List<MoveType> types, int join, int firstMovable) {
		for (int removed = 0; removed < MAX_JOIN_PULLS; removed++) {
			int gone = -1;
			for (int i = Math.max(Math.max(1, firstMovable), join - 1); i <= Math.min(join + 1, points.size() - 2) && gone < 0; i++) {
				if (canPull(points, types, i)) {
					gone = i;
				}
			}
			if (gone < 0) {
				return;
			}
			points.remove(gone);
			types.remove(gone);
			if (gone <= join) {
				join--;
			}
		}
	}

	private static final int MAX_JOIN_PULLS = 6;

	/** Whether point i of a walking line can go: walking on both sides, close to the straight line past it, and room along that. */
	private boolean canPull(List<Vec3> points, List<MoveType> types, int i) {
		if (types.get(i - 1) != MoveType.WALK || types.get(i) != MoveType.WALK) {
			return false;
		}
		Vec3 a = points.get(i - 1);
		Vec3 b = points.get(i);
		Vec3 c = points.get(i + 1);
		return offLine(a, b, c) <= PULL_MAX_OFFSET && isRoomyLine(a, c, b);
	}

	/** Room the straightened line keeps beyond the body on each side, in blocks. */
	private static final double PULL_CLEARANCE = 0.6;
	/** How far off the straight line a point may be and still go: a block and a half, the most centring moves one. */
	private static final double PULL_MAX_OFFSET = 1.5;

	/** How far b lies from the straight line between a and c (from the nearer end, past either end). */
	private static double offLine(Vec3 a, Vec3 b, Vec3 c) {
		double dx = c.x - a.x;
		double dz = c.z - a.z;
		double lengthSquared = dx * dx + dz * dz;
		double t = lengthSquared < 1.0E-9 ? 0.0 : Mth.clamp(((b.x - a.x) * dx + (b.z - a.z) * dz) / lengthSquared, 0.0, 1.0);
		double px = a.x + dx * t - b.x;
		double pz = a.z + dz * t - b.z;
		return Math.sqrt(px * px + pz * pz);
	}

	/**
	 * Whether the straight line from a to c is walkable with PULL_CLEARANCE of the same ground beyond the body on both sides:
	 * nothing to bump, no edge, no hazard, no slow ground. On a built track (keepToPaths) the room must be track too, as long
	 * as the point it replaces was on one, so straightening never takes the line off a road it kept to.
	 */
	private boolean isRoomyLine(Vec3 a, Vec3 c, Vec3 replaced) {
		double dx = c.x - a.x;
		double dz = c.z - a.z;
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-6) {
			return true;
		}
		boolean trackOnly = keepToPaths && isPathAt(Mth.floor(replaced.x), Mth.floor(replaced.z), replaced.y);
		double ux = dx / length;
		double uz = dz / length;
		double[] lanes = {-(sideMargin + PULL_CLEARANCE), -sideMargin, 0.0, sideMargin, sideMargin + PULL_CLEARANCE};
		double[] floors = new double[lanes.length];
		java.util.Arrays.fill(floors, a.y);
		int steps = (int) Math.ceil(length / SAMPLE_STEP);
		for (int i = 0; i <= steps; i++) {
			double along = length * i / steps;
			for (int lane = 0; lane < lanes.length; lane++) {
				double px = a.x + ux * along - uz * lanes[lane];
				double pz = a.z + uz * along + ux * lanes[lane];
				int x = Mth.floor(px);
				int z = Mth.floor(pz);
				double floor = floorNear(x, z, floors[lane]);
				if (Double.isNaN(floor) || trackOnly && !isPathAt(x, z, floor)) {
					return false;
				}
				floors[lane] = floor;
			}
		}
		for (double floor : floors) {
			if (Math.abs(floor - c.y) > maxStep) {
				return false;
			}
		}
		return true;
	}

	private boolean sectionWalkable(Vec3 a, Vec3 b) {
		double[] floors = {a.y, a.y, a.y};
		if (!isStripWalkable(a.x, a.z, b.x, b.z, floors)) {
			return false;
		}
		for (double floor : floors) {
			if (Math.abs(floor - b.y) > maxStep) {
				return false;
			}
		}
		return true;
	}

	/**
	 * A route can go out and come straight back beside itself, most often where a partial leg ended in a dead end and the next one
	 * had to leave it. Following that means overshooting, spinning round and backtracking, so walk straight across instead wherever
	 * a later point of the route touches an earlier one on the same level.
	 */
	private List<AStarPathfinder.Node> removeDoubleBacks(List<AStarPathfinder.Node> route) {
		List<AStarPathfinder.Node> kept = new ArrayList<>(route.size());
		for (AStarPathfinder.Node node : route) {
			int rejoin = -1;
			for (int i = 0; i <= kept.size() - MIN_DOUBLE_BACK_NODES && rejoin < 0; i++) {
				AStarPathfinder.Node earlier = kept.get(i);
				boolean touching = earlier.y == node.y && Math.abs(earlier.x - node.x) + Math.abs(earlier.z - node.z) <= 1;
				if (touching && isWalkableLine(earlier, node)) {
					rejoin = i;
				}
			}
			if (rejoin < 0) {
				kept.add(node);
				continue;
			}
			AStarPathfinder.Node earlier = kept.get(rejoin);
			kept.subList(rejoin + 1, kept.size()).clear();
			if (earlier.x != node.x || earlier.z != node.z) {
				AStarPathfinder.Node walked = new AStarPathfinder.Node(node.x, node.y, node.z, node.standY);
				kept.add(walked);
			}
		}
		return kept;
	}

	/**
	 * Replaces sharp walking corners with curves that run through the corner point itself, swinging wide on the way in and
	 * out. That's the line a good player takes: the apex stays clear of the inside corner, which is why curving toward the
	 * inside isn't an option. Every curve is checked against the world, and reduced or left sharp if it wouldn't fit.
	 */
	private Piece roundCorners(List<Vec3> points, List<MoveType> types, int centred) {
		List<Vec3> outPoints = new ArrayList<>();
		List<MoveType> outTypes = new ArrayList<>();
		outPoints.add(points.get(0));
		for (int i = 1; i < points.size(); i++) {
			MoveType incoming = types.get(i - 1);
			Vec3 corner = points.get(i);
			boolean roundable = i < points.size() - 1 && incoming == MoveType.WALK && types.get(i) == MoveType.WALK;
			List<Vec3> curve = roundable ? fitCurve(points.get(i - 1), corner, points.get(i + 1)) : null;
			if (curve == null) {
				outPoints.add(corner);
				outTypes.add(incoming);
				continue;
			}
			for (Vec3 point : curve) {
				outPoints.add(point);
				outTypes.add(MoveType.WALK);
			}
		}
		return new Piece(outPoints, outTypes, centred);
	}

	private List<Vec3> fitCurve(Vec3 previous, Vec3 corner, Vec3 next) {
		double inX = corner.x - previous.x;
		double inZ = corner.z - previous.z;
		double outX = next.x - corner.x;
		double outZ = next.z - corner.z;
		double inLength = Math.sqrt(inX * inX + inZ * inZ);
		double outLength = Math.sqrt(outX * outX + outZ * outZ);
		if (inLength < 1.0E-3 || outLength < 1.0E-3 || Math.abs(corner.y - previous.y) > 1.0E-3 || Math.abs(next.y - corner.y) > 1.0E-3) {
			return null;
		}
		inX /= inLength;
		inZ /= inLength;
		outX /= outLength;
		outZ /= outLength;
		double turn = Math.toDegrees(Math.acos(Mth.clamp(inX * outX + inZ * outZ, -1.0, 1.0)));
		if (turn < MIN_CURVE_DEGREES || turn > MAX_CURVE_DEGREES) {
			return null;
		}
		double tangentX = inX + outX;
		double tangentZ = inZ + outZ;
		double tangentLength = Math.sqrt(tangentX * tangentX + tangentZ * tangentZ);
		tangentX /= tangentLength;
		tangentZ /= tangentLength;

		// Half of each straight is available, leaving the other half for the curve at its far end.
		double reach = Math.min(maxCurveReach, Math.min(inLength, outLength) / 2.0);
		while (reach >= MIN_CURVE_REACH) {
			List<Vec3> curve = new ArrayList<>();
			for (int k = 0; k <= CURVE_SAMPLES; k++) {
				curve.add(hermite(corner.x - inX * reach, corner.z - inZ * reach, inX, inZ, corner.x, corner.z, tangentX, tangentZ, reach, k / (double) CURVE_SAMPLES, corner.y));
			}
			for (int k = 1; k <= CURVE_SAMPLES; k++) {
				curve.add(hermite(corner.x, corner.z, tangentX, tangentZ, corner.x + outX * reach, corner.z + outZ * reach, outX, outZ, reach, k / (double) CURVE_SAMPLES, corner.y));
			}
			if (isCurveWalkable(curve)) {
				return curve;
			}
			reach /= 2.0;
		}
		return null;
	}

	private static Vec3 hermite(double ax, double az, double atx, double atz, double bx, double bz, double btx, double btz, double reach, double t, double y) {
		double t2 = t * t;
		double t3 = t2 * t;
		double h00 = 2.0 * t3 - 3.0 * t2 + 1.0;
		double h10 = t3 - 2.0 * t2 + t;
		double h01 = -2.0 * t3 + 3.0 * t2;
		double h11 = t3 - t2;
		return new Vec3(
			h00 * ax + h10 * reach * atx + h01 * bx + h11 * reach * btx,
			y,
			h00 * az + h10 * reach * atz + h01 * bz + h11 * reach * btz
		);
	}

	private boolean isCurveWalkable(List<Vec3> curve) {
		double[] floors = {curve.get(0).y, curve.get(0).y, curve.get(0).y};
		for (int i = 0; i + 1 < curve.size(); i++) {
			Vec3 a = curve.get(i);
			Vec3 b = curve.get(i + 1);
			if (!isStripWalkable(a.x, a.z, b.x, b.z, floors)) {
				return false;
			}
		}
		return true;
	}

	static Vec3 center(AStarPathfinder.Node node) {
		return new Vec3(node.x + 0.5, node.standY, node.z + 0.5);
	}

	/**
	 * Checks that a player-wide strip between two nodes stays on continuous, safe, full-speed ground, and that the ground it
	 * follows is the end node's own floor. Where two floors share the same columns, such as a loft over a ground floor, a strip
	 * that kept to the upper one would otherwise pass while the end node lay on the lower one.
	 */
	private boolean isWalkableLine(AStarPathfinder.Node from, AStarPathfinder.Node to) {
		double[] floors = {from.standY, from.standY, from.standY};
		if (!isStripWalkable(from.x + 0.5, from.z + 0.5, to.x + 0.5, to.z + 0.5, floors)) {
			return false;
		}
		for (double floor : floors) {
			if (Math.abs(floor - to.standY) > maxStep) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Whether a straight line between two nodes keeps WALL_ROOM of the same ground beyond the body on both sides: no wall,
	 * edge, hazard or slow ground that close. The planner keeps its route off walls where there is room (the edge cost in
	 * AStarPathfinder), but straightening only asked that the body fit, so a line drawn past a corner or along a wall came
	 * within a few hundredths of a block of it: "make so its not too closer to a wall". A line that would come closer to
	 * walls than the nodes it replaces now stops short, at a node that keeps the room; where the nodes themselves go close
	 * (a doorway, a narrow passage) the line may too.
	 */
	private boolean isClearLine(AStarPathfinder.Node from, AStarPathfinder.Node to) {
		double ax = from.x + 0.5;
		double az = from.z + 0.5;
		double dx = to.x + 0.5 - ax;
		double dz = to.z + 0.5 - az;
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-6) {
			return true;
		}
		double ux = dx / length;
		double uz = dz / length;
		double reach = sideMargin + WALL_ROOM;
		double[] floors = {from.standY, from.standY};
		int steps = (int) Math.ceil(length / SAMPLE_STEP);
		for (int i = 0; i <= steps; i++) {
			double along = length * i / steps;
			for (int lane = 0; lane < 2; lane++) {
				double offset = lane == 0 ? -reach : reach;
				double floor = floorNear(Mth.floor(ax + ux * along - uz * offset), Mth.floor(az + uz * along + ux * offset), floors[lane]);
				if (Double.isNaN(floor)) {
					return false;
				}
				floors[lane] = floor;
			}
		}
		return true;
	}

	/** Room a straightened line keeps beyond the body from walls and edges, where the route it replaces kept it (isClearLine). */
	private static final double WALL_ROOM = 0.5;

	/**
	 * Straightening for swimming. From a node in the water, the farthest node on along the same surface that a straight swim
	 * reaches through water no slower than the nodes it replaces (deep stays deep, still stays still), keeping WALL_ROOM from
	 * the banks where they did. Left block by block, a crossing was a diagonal and a straight in turn, 16% longer than a
	 * straight line, with a small turn at every block for a swimmer who turns slowly; the route drawing showed a zigzag.
	 */
	private int swimLineEnd(List<AStarPathfinder.Node> nodes, int anchor, int next) {
		AStarPathfinder.Node from = nodes.get(anchor);
		AStarPathfinder.Node first = nodes.get(next);
		if (!isSurfaceWater(from) || !isSurfaceWater(first) || first.y != from.y) {
			return next;
		}
		double slowest = Math.max(AStarPathfinder.waterTicksPerBlock(scanner, from.x, from.y, from.z), AStarPathfinder.waterTicksPerBlock(scanner, first.x, first.y, first.z));
		boolean nodesClear = isSwimLine(from, first, Double.POSITIVE_INFINITY, sideMargin + WALL_ROOM);
		for (int candidate = next + 1; candidate < nodes.size(); candidate++) {
			AStarPathfinder.Node to = nodes.get(candidate);
			if (to.via != MoveType.SWIM || to.y != from.y || !isSurfaceWater(to)) {
				break;
			}
			slowest = Math.max(slowest, AStarPathfinder.waterTicksPerBlock(scanner, to.x, to.y, to.z));
			if (!isSwimLine(from, to, slowest, sideMargin)) {
				break;
			}
			nodesClear = nodesClear && isSwimLine(nodes.get(candidate - 1), to, Double.POSITIVE_INFINITY, sideMargin + WALL_ROOM);
			if (nodesClear && !isSwimLine(from, to, Double.POSITIVE_INFINITY, sideMargin + WALL_ROOM)) {
				break;
			}
			next = candidate;
		}
		return next;
	}

	private boolean isSurfaceWater(AStarPathfinder.Node node) {
		return scanner.floorCell(node.x, node.y, node.z).water();
	}

	/**
	 * Whether a straight swim between two nodes stays in water at their surface, no slower than slowest ticks a block (see
	 * AStarPathfinder.waterTicksPerBlock), with room for the body, and no hazard beside it, on its middle and on lanes this far
	 * to either side.
	 */
	private boolean isSwimLine(AStarPathfinder.Node from, AStarPathfinder.Node to, double slowest, double reach) {
		double ax = from.x + 0.5;
		double az = from.z + 0.5;
		double dx = to.x + 0.5 - ax;
		double dz = to.z + 0.5 - az;
		double length = Math.sqrt(dx * dx + dz * dz);
		double ux = length < 1.0E-6 ? 0.0 : dx / length;
		double uz = length < 1.0E-6 ? 0.0 : dz / length;
		int steps = Math.max(1, (int) Math.ceil(length / SAMPLE_STEP));
		for (int i = 0; i <= steps; i++) {
			double along = length * i / steps;
			for (int lane = -1; lane <= 1; lane++) {
				int x = Mth.floor(ax + ux * along - uz * reach * lane);
				int z = Mth.floor(az + uz * along + ux * reach * lane);
				double stand = scanner.standHeight(x, from.y, z);
				if (Double.isNaN(stand) || Math.abs(stand - from.standY) > 0.01 || !scanner.floorCell(x, from.y, z).water()
					|| !scanner.fits(x, z, stand) || scanner.hazardNear(x, from.y, z)
					|| AStarPathfinder.waterTicksPerBlock(scanner, x, from.y, z) > slowest) {
					return false;
				}
			}
		}
		return true;
	}

	private boolean isOnPath(AStarPathfinder.Node node) {
		return scanner.pathArea(node.x, node.y, node.z);
	}

	private static double distance(AStarPathfinder.Node a, AStarPathfinder.Node b) {
		double dx = b.x - a.x;
		double dz = b.z - a.z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	/** How many blocks of the straight line between two nodes run over ground that isn't a built surface. Only called on walkable lines. */
	private double roughAlong(AStarPathfinder.Node from, AStarPathfinder.Node to) {
		double ax = from.x + 0.5;
		double az = from.z + 0.5;
		double dx = to.x + 0.5 - ax;
		double dz = to.z + 0.5 - az;
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-6) {
			return 0.0;
		}
		int steps = (int) Math.ceil(length / OFF_PATH_SAMPLE_STEP);
		double floor = from.standY;
		int rough = 0;
		for (int i = 1; i <= steps; i++) {
			int x = Mth.floor(ax + dx * i / steps);
			int z = Mth.floor(az + dz * i / steps);
			double next = floorNear(x, z, floor);
			if (Double.isNaN(next)) {
				continue;
			}
			floor = next;
			if (!scanner.pathArea(x, Mth.floor(floor + 1.0E-6), z)) {
				rough++;
			}
		}
		return rough * length / steps;
	}

	private boolean isStripWalkable(double ax, double az, double bx, double bz, double[] floors) {
		double dx = bx - ax;
		double dz = bz - az;
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 1.0E-6) {
			return true;
		}
		double ux = dx / length;
		double uz = dz / length;
		int steps = (int) Math.ceil(length / SAMPLE_STEP);
		for (int i = 0; i <= steps; i++) {
			double along = length * i / steps;
			for (int side = 0; side < 3; side++) {
				double offset = (side - 1) * sideMargin;
				double px = ax + ux * along - uz * offset;
				double pz = az + uz * along + ux * offset;
				double floor = floorNear(Mth.floor(px), Mth.floor(pz), floors[side]);
				if (Double.isNaN(floor)) {
					return false;
				}
				floors[side] = floor;
			}
		}
		return true;
	}

	private double floorNear(int x, int z, double previousFloor) {
		int base = Mth.floor(previousFloor);
		for (int y = base + 1 + (int) maxStep; y >= base - 1 - (int) maxStep; y--) {
			double stand = scanner.standHeight(x, y, z);
			if (Double.isNaN(stand) || Math.abs(stand - previousFloor) > maxStep) {
				continue;
			}
			WorldScanner.Cell floor = scanner.floorCell(x, y, z);
			boolean slow = floor.water() || floor.avoid() || floor.climbable() || floor.speedFactor() < 1.0F;
			if (!slow && scanner.fits(x, z, stand) && !scanner.hazardNear(x, y, z)) {
				return stand;
			}
			return Double.NaN;
		}
		return Double.NaN;
	}
}
