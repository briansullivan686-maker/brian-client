package com.pathwalker.aotv;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Finds a way through open space, for travelling by teleport: up from where the player is, over whatever lies between,
 * and down to the destination. It has nothing to do with the walking search and doesn't use its route. Walking has to
 * know every block that can be stood on and every jump that can be made; flying only has to know where there is nothing.
 *
 * Space is taken in cubes of CELL blocks (AirSpace), and a cube counts as open only when every block in it is clear, so
 * anything that fits through open cubes has room to spare. The search is A* from cube to cube in all 26 directions. Two things
 * are priced on top of distance: a cube with something solid right under it, and a cube with something solid beside it.
 * That is what puts the way up in the air instead of along the ground: a few cubes of climbing at the start cost less
 * than a long stretch skimming the floor, so anything but a short trip rises, crosses above the terrain and comes down
 * at the far end, the way a player with the item does it.
 *
 * What comes out is a line of points through the air, not teleports. AotvTravel flies it, aiming each teleport
 * along it from wherever the player really is.
 *
 * Only loaded world can be searched. Where the destination lies beyond it, or can't be reached through open cubes at
 * all, the way ends at the open cube that got nearest.
 */
public final class AirPathfinder {
	public enum Status { RUNNING, FOUND, PARTIAL, FAILED }

	public static final int CELL = AirSpace.CELL;
	public static final int MAX_EXPANSIONS = 60_000;
	private static final double HEURISTIC_WEIGHT = 1.25;
	/** How far round the start and the destination to look for an open cube to begin and end in, in cubes. */
	private static final int REACH_UP = 4;

	private static final class Node implements Comparable<Node> {
		final int x, y, z;
		double cost = Double.POSITIVE_INFINITY;
		double total;
		Node parent;
		boolean done;
		/** What the cube costs beyond its length, worked out once: the world doesn't change under a search. */
		double extra = -1.0;

		Node(int x, int y, int z) {
			this.x = x;
			this.y = y;
			this.z = z;
		}

		@Override
		public int compareTo(Node other) {
			return Double.compare(total, other.total);
		}
	}

	private record Entry(Node node, double total) implements Comparable<Entry> {
		@Override
		public int compareTo(Entry other) {
			return Double.compare(total, other.total);
		}
	}

	private final AirSpace space;
	private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>();
	private final int goalX, goalY, goalZ;
	private Status status = Status.RUNNING;
	private Node end;
	private Node nearest;
	private double nearestLeft = Double.POSITIVE_INFINITY;
	/** How many cubes had been looked at when the nearest so far was found, and the most looked at in a row without finding a nearer one. */
	private int nearestAt;
	private int longestStall;
	/** How many cubes the search may look at without getting nearer before it ends (endWhenStalled); 0 for as many as it likes. */
	private int stall;
	private boolean stalled;
	/** The cube the edge of the loaded world was last looked for beside, and whether it was there. */
	private Node edgeLookedFrom;
	private boolean edgeThere;
	private int expanded;
	private final int limit;
	private boolean hitLimit;
	/** The open cube at the player, where the search begins; none when nothing there is open. */
	private long ownStart = Long.MIN_VALUE;
	/**
	 * Whether the open cube at the destination is shut in: one of a pocket of a few cubes with no way through the air into
	 * it, or there is no open cube there at all. Only then may the search end somewhere else (alsoTo).
	 */
	private boolean goalShutIn;
	private static final int POCKET_CUBES = 40;
	/** Cubes the search may end in besides the one at the destination: places the destination can be clicked onto from. */
	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet ends = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	public AirPathfinder(Level level, BlockPos start, BlockPos goal) {
		this(level, start, goal, MAX_EXPANSIONS);
	}

	/** A search that gives up after this many cubes. */
	public AirPathfinder(Level level, BlockPos start, BlockPos goal, int limit) {
		this.limit = limit;
		this.space = new AirSpace(level);
		int[] goalCell = openCellNear(goal);
		// With no open cube at the destination (it is indoors, or under a low roof) the way still heads for it, and ends
		// wherever it got nearest.
		this.goalX = goalCell != null ? goalCell[0] : Math.floorDiv(goal.getX(), CELL);
		this.goalY = goalCell != null ? goalCell[1] : Math.floorDiv(goal.getY() + 2, CELL);
		this.goalZ = goalCell != null ? goalCell[2] : Math.floorDiv(goal.getZ(), CELL);
		goalShutIn = goalCell == null ? space.cell(goalX, goalY, goalZ) != AirSpace.UNLOADED : isShutIn(goalX, goalY, goalZ);
		int[] startCell = openCellNear(start);
		if (startCell == null) {
			// Nothing open at the player. The search may still be given the places a click comes out (alsoFrom); with none
			// of those either, its first step finds nothing to do and it has failed.
			return;
		}
		ownStart = BlockPos.asLong(startCell[0], startCell[1], startCell[2]);
		Node first = node(startCell[0], startCell[1], startCell[2]);
		first.cost = 0.0;
		first.total = estimate(first);
		open.add(new Entry(first, first.total));
	}

	public Status status() {
		return status;
	}

	/** Whether the cube this place lies in is open. */
	public boolean isOpenAt(Vec3 place) {
		return space.isOpenAt(place.x, place.y, place.z);
	}

	/**
	 * Lets the search begin in the cube this place lies in as well, counted as having cost this much (in cubes) to get
	 * into. Call before the first step. It is for the places a teleport from where the player stands comes out. The open
	 * cube at the player can be a pocket with no way out of it (under a roof, in a hollow) while a click through a gap
	 * comes out in the open air: begun only from the pocket, the search found nothing at all, and the trip went off along
	 * the route on foot, whichever way that led.
	 */
	public boolean alsoFrom(Vec3 place, double cost) {
		int x = Math.floorDiv((int) Math.floor(place.x), CELL);
		int y = Math.floorDiv((int) Math.floor(place.y), CELL);
		int z = Math.floorDiv((int) Math.floor(place.z), CELL);
		if (status != Status.RUNNING || expanded > 0 || space.cell(x, y, z) != AirSpace.OPEN) {
			return false;
		}
		Node node = node(x, y, z);
		if (cost < node.cost) {
			node.cost = cost;
			node.total = cost + estimate(node);
			open.add(new Entry(node, node.total));
		}
		return true;
	}

	/**
	 * Lets the search end in the cube this place lies in as well. Call before the first step. It is for the places the
	 * destination's floor can be clicked onto from: the open cube at a destination under a roof or in a hollow can be a
	 * pocket no way through the air leads into, and a search for that cube alone never ends.
	 */
	public boolean alsoTo(Vec3 place) {
		if (!goalShutIn || status != Status.RUNNING || expanded > 0 || !isOpenAt(place)) {
			return false;
		}
		return ends.add(AirSpace.keyAt(place.x, place.y, place.z));
	}

	/** Whether the destination has no open cube a way through the air could lead into: see alsoTo. */
	public boolean goalIsShutIn() {
		return goalShutIn;
	}

	/** Whether the open space this cube is part of is only a few cubes, with nothing leading out of it. */
	private boolean isShutIn(int x, int y, int z) {
		it.unimi.dsi.fastutil.longs.LongOpenHashSet seen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		java.util.ArrayDeque<int[]> queue = new java.util.ArrayDeque<>();
		seen.add(BlockPos.asLong(x, y, z));
		queue.add(new int[] {x, y, z});
		while (!queue.isEmpty()) {
			int[] cube = queue.poll();
			space.lookFrom(cube[0], cube[1], cube[2]);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0) {
							continue;
						}
						if (space.canMove(dx, dy, dz) && seen.add(BlockPos.asLong(cube[0] + dx, cube[1] + dy, cube[2] + dz))) {
							if (seen.size() > POCKET_CUBES) {
								return false;
							}
							queue.add(new int[] {cube[0] + dx, cube[1] + dy, cube[2] + dz});
						}
					}
				}
			}
		}
		return true;
	}

	/** Whether a way that starts with this point starts at the player, as against at a place a click comes out. */
	public boolean beginsAtPlayer(Vec3 first) {
		return AirSpace.keyAt(first.x, first.y, first.z) == ownStart;
	}

	public int expanded() {
		return expanded;
	}

	/** Whether the search ran into world that isn't loaded yet: a way that stops short may simply have reached its edge. */
	public boolean reachedUnloaded() {
		return space.reachedUnloaded();
	}

	/**
	 * Ends the search once the nearest cube it has found lies at the edge of the loaded world and it has looked at this many
	 * more without getting any nearer the destination. It is for a destination in world that isn't loaded. Such a search
	 * can't end at the destination, so it ran to its limit whatever it found: once it had reached the edge nearest the
	 * destination, everything it looked at after that was further away, and the player stood half a second while it
	 * looked. A search held up short of the edge (by a cliff it has to find its way round, say) is not ended: on the tours
	 * a search that did find its way went as many as 12,400 cubes in a row without getting nearer. Call before the first step.
	 */
	public void endWhenStalled(int cubes) {
		stall = cubes;
	}

	/** Whether world that isn't loaded lies within two cubes of this one, on its level. Looked for once for each cube asked about. */
	private boolean isAtEdge(Node node) {
		if (node == null) {
			return false;
		}
		if (node != edgeLookedFrom) {
			edgeLookedFrom = node;
			edgeThere = false;
			for (int dx = -2; dx <= 2 && !edgeThere; dx++) {
				for (int dz = -2; dz <= 2 && !edgeThere; dz++) {
					edgeThere = space.cell(node.x + dx, node.y, node.z + dz) == AirSpace.UNLOADED;
				}
			}
		}
		return edgeThere;
	}

	/** Whether the search ended because it had stopped getting nearer: see endWhenStalled. */
	public boolean endedStalled() {
		return stalled;
	}

	/** How many cubes had been looked at when the nearest to the destination was found. */
	public int nearestAfter() {
		return nearestAt;
	}

	/** The most cubes the search looked at in a row without finding one nearer the destination. */
	public int longestWithoutNearer() {
		return Math.max(longestStall, expanded - nearestAt);
	}

	/** Where the way found ends: the middle of its last cube. Null until the search has ended with something. */
	public Vec3 endPoint() {
		return end == null ? null : new Vec3((end.x + 0.5) * CELL, (end.y + 0.5) * CELL, (end.z + 0.5) * CELL);
	}

	/** Searches a little further: at most this many cubes. */
	public Status step(int budget) {
		return step(budget, Long.MAX_VALUE);
	}

	/**
	 * Searches a little further: until this many entries have been taken off the queue or this much time has gone,
	 * whichever comes first. What is found is the same however the search is cut into steps; only how many ticks it
	 * takes differs.
	 */
	public Status step(int budget, long nanos) {
		space.beginTick();
		long began = System.nanoTime();
		for (int i = 0; i < budget && status == Status.RUNNING; i++) {
			if ((i & 127) == 127 && System.nanoTime() - began >= nanos) {
				break;
			}
			Entry entry = open.poll();
			if (entry == null || expanded >= limit || stall > 0 && expanded - nearestAt >= stall && isAtEdge(nearest)) {
				stalled = entry != null && expanded < limit;
				hitLimit = entry != null;
				end = nearest;
				status = end != null && end.parent != null ? Status.PARTIAL : Status.FAILED;
				break;
			}
			Node node = entry.node();
			if (node.done || entry.total() > node.total + 1.0E-9) {
				continue;
			}
			node.done = true;
			expanded++;
			if (node.x == goalX && node.y == goalY && node.z == goalZ || !ends.isEmpty() && ends.contains(BlockPos.asLong(node.x, node.y, node.z))) {
				end = node;
				status = Status.FOUND;
				break;
			}
			double left = distance(node.x - goalX, node.y - goalY, node.z - goalZ);
			if (left < nearestLeft) {
				longestStall = Math.max(longestStall, expanded - nearestAt);
				nearestLeft = left;
				nearest = node;
				nearestAt = expanded;
			}
			space.lookFrom(node.x, node.y, node.z);
			int inX = node.parent == null ? 0 : node.x - node.parent.x;
			int inY = node.parent == null ? 0 : node.y - node.parent.y;
			int inZ = node.parent == null ? 0 : node.z - node.parent.z;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0 || !space.canMove(dx, dy, dz)) {
							continue;
						}
						Node next = node(node.x + dx, node.y + dy, node.z + dz);
						if (next.done) {
							continue;
						}
						double cost = node.cost + distance(dx, dy, dz) * (1.0 + surcharge(next)) + cornerCost(inX, inY, inZ, dx, dy, dz);
						if (cost < next.cost - 1.0E-9) {
							next.cost = cost;
							next.parent = node;
							next.total = cost + estimate(next);
							open.add(new Entry(next, next.total));
						}
					}
				}
			}
		}
		return status;
	}

	/** The way found, as points in the world from the start to its end, each the middle of an open cube. Empty until the search has ended with something. */
	public List<Vec3> points() {
		return points(end);
	}

	/** Whether the search stopped because it had looked at as many cubes as it may, not because it ran out of open space. */
	public boolean hitLimit() {
		return hitLimit;
	}

	/**
	 * The way, straightened, to a place on the ground the search passed over: to the open cube it looked at that holds the
	 * place or lies just above or beside it. Null when it never got there. This is how a search that couldn't reach the
	 * destination is still used: for the furthest place along the walking route that it did reach.
	 */
	public List<Vec3> wayTo(BlockPos feet) {
		int x = Math.floorDiv(feet.getX(), CELL);
		int y = Math.floorDiv(feet.getY(), CELL);
		int z = Math.floorDiv(feet.getZ(), CELL);
		for (int up = 0; up <= 2; up++) {
			for (int ring = 0; ring <= 1; ring++) {
				for (int dx = -ring; dx <= ring; dx++) {
					for (int dz = -ring; dz <= ring; dz++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
							continue;
						}
						Node node = nodes.get(BlockPos.asLong(x + dx, y + up, z + dz));
						if (node != null && node.done) {
							return straightened(node);
						}
					}
				}
			}
		}
		return null;
	}

	private List<Vec3> points(Node end) {
		List<Vec3> points = new ArrayList<>();
		for (Node node = end; node != null; node = node.parent) {
			points.add(new Vec3((node.x + 0.5) * CELL, (node.y + 0.5) * CELL, (node.z + 0.5) * CELL));
		}
		Collections.reverse(points);
		return points;
	}

	/**
	 * The way with its stair-steps pulled straight. A search from cube to cube can only move in 26 directions, so a line
	 * that should run straight across the sky comes out as a staircase of short diagonal and level runs. From each point
	 * this takes the furthest later point that can be reached in one straight line through open space, and drops
	 * everything between, leaving a few long straight runs with a corner only where something is in the way.
	 *
	 * A line counts as open when everything within a block of it is, and away from the two ends also three blocks under
	 * it: the raw way climbed to get clear of the ground, and a straight line between two of its points mustn't dip back
	 * down to skim it.
	 */
	public List<Vec3> straightened() {
		return straightened(end);
	}

	private List<Vec3> straightened(Node end) {
		return straighten(points(end));
	}

	/** A line of points through open cubes with its stair-steps pulled straight, as straightened() does for the way found. */
	public List<Vec3> straighten(List<Vec3> raw) {
		space.beginTick();
		if (raw.size() < 3) {
			return raw;
		}
		Vec3 first = raw.get(0);
		Vec3 last = raw.get(raw.size() - 1);
		List<Vec3> out = new ArrayList<>();
		out.add(first);
		int i = 0;
		while (i < raw.size() - 1) {
			int j = Math.min(raw.size() - 1, i + STRAIGHTEN_REACH);
			while (j > i + 1 && !isLineOpen(raw.get(i), raw.get(j), first, last, false)) {
				j--;
			}
			// A line with room to either side, if one goes three quarters as far at least: see ROOM_BLOCKS. In a tunnel there
			// is none, and the line pulled tight is kept, as it was before: asked for room everywhere, a way through the Dwarven
			// Mines came out as the search's own staircase, 35 corners.
			int least = i + (int) Math.ceil(ROOM_SHARE * (j - i));
			for (int k = j; k >= least && k > i + 1; k--) {
				if (isLineOpen(raw.get(i), raw.get(k), first, last, true)) {
					j = k;
					break;
				}
			}
			out.add(raw.get(j));
			i = j;
		}
		return relaxed(out, first, last);
	}

	/**
	 * The corners moved where that makes the way shorter and turn less. Pulled straight, the way still turns at the
	 * middle of a cube the search passed through, which is seldom where it need turn: often the corner can come in
	 * towards the line between its neighbours (cutting it), or go up or aside a little, and leave a gentler turn there and
	 * at the corners either side. Every corner left is a turn of the view in flight, and most of the time spent on turns
	 * in flight was spent where the way itself turned (in the Dwarven Mines, two thirds of the turns over 10 degrees).
	 *
	 * Each corner is tried a little way towards the line between its neighbours and a block and a half each way along the
	 * axes, a few rounds over. A move is kept when the length plus the turning of the three corners it changes, priced at
	 * TURN_BLOCKS a degree, comes out less, and both lines to it are open in the same way as the lines they replace (with
	 * room to either side where those had it). The two ends never move. A corner left turning less than a degree is dropped.
	 */
	private List<Vec3> relaxed(List<Vec3> line, Vec3 first, Vec3 last) {
		if (line.size() < 3) {
			return line;
		}
		List<Vec3> out = new ArrayList<>(line);
		List<Boolean> roomy = new ArrayList<>();
		for (int i = 0; i + 1 < out.size(); i++) {
			roomy.add(isLineOpen(out.get(i), out.get(i + 1), first, last, true));
		}
		for (int round = 0; round < RELAX_ROUNDS; round++) {
			boolean moved = false;
			for (int i = 1; i + 1 < out.size(); i++) {
				Vec3 a = out.get(i - 1);
				Vec3 b = out.get(i);
				Vec3 c = out.get(i + 1);
				double now = score(out, i, b);
				List<Vec3> tries = new ArrayList<>();
				Vec3 ac = c.subtract(a);
				double t = Mth.clamp(b.subtract(a).dot(ac) / Math.max(1.0E-6, ac.lengthSqr()), 0.0, 1.0);
				Vec3 onLine = a.add(ac.scale(t));
				for (double share : RELAX_SHARES) {
					tries.add(b.lerp(onLine, share));
				}
				for (Vec3 step : RELAX_STEPS) {
					tries.add(b.add(step));
				}
				int corner = i;
				tries.sort(java.util.Comparator.comparingDouble(p -> score(out, corner, p)));
				int checked = 0;
				for (Vec3 p : tries) {
					if (score(out, corner, p) >= now - 1.0E-3 || checked++ >= RELAX_CHECKS) {
						break;
					}
					if (isLineOpen(a, p, first, last, roomy.get(i - 1)) && isLineOpen(p, c, first, last, roomy.get(i))) {
						out.set(i, p);
						moved = true;
						break;
					}
				}
			}
			if (!moved) {
				break;
			}
		}
		for (int i = out.size() - 2; i >= 1; i--) {
			if (turnAt(out, i, out.get(i)) < 1.0) {
				out.remove(i);
			}
		}
		return out;
	}

	/** The length of the two lines to corner i, put at this place, and the turning there and at the corners either side, priced in blocks. */
	private static double score(List<Vec3> line, int i, Vec3 at) {
		double length = line.get(i - 1).distanceTo(at) + at.distanceTo(line.get(i + 1));
		double turning = turnAt(line, i, at);
		if (i - 1 >= 1) {
			turning += turnAt(line.get(i - 2), line.get(i - 1), at);
		}
		if (i + 2 < line.size()) {
			turning += turnAt(at, line.get(i + 1), line.get(i + 2));
		}
		return length + TURN_BLOCKS * turning;
	}

	private static double turnAt(List<Vec3> line, int i, Vec3 at) {
		return turnAt(line.get(i - 1), at, line.get(i + 1));
	}

	/** How far a way through these three points turns at the middle one, in degrees. */
	private static double turnAt(Vec3 a, Vec3 b, Vec3 c) {
		Vec3 in = b.subtract(a);
		Vec3 on = c.subtract(b);
		if (in.lengthSqr() < 1.0E-6 || on.lengthSqr() < 1.0E-6) {
			return 0.0;
		}
		return Math.toDegrees(Math.acos(Mth.clamp(in.normalize().dot(on.normalize()), -1.0, 1.0)));
	}

	/** Rounds of moving the corners. */
	private static final int RELAX_ROUNDS = 6;
	/** How far towards the line between its neighbours a corner is tried. */
	private static final double[] RELAX_SHARES = {0.25, 0.5, 1.0};
	/** The other places a corner is tried, from where it is. */
	private static final Vec3[] RELAX_STEPS = {new Vec3(1.5, 0.0, 0.0), new Vec3(-1.5, 0.0, 0.0), new Vec3(0.0, 1.5, 0.0), new Vec3(0.0, -1.5, 0.0),
		new Vec3(0.0, 0.0, 1.5), new Vec3(0.0, 0.0, -1.5)};
	/** How many of a corner's places, best first, are looked at for open lines in a round. */
	private static final int RELAX_CHECKS = 3;
	/**
	 * What a degree of turning is worth, in blocks of way. A turn of 30 degrees takes the hand about a quarter of a second
	 * more than clicking straight on, in which the player would have gone some 9 blocks: 0.3 blocks a degree.
	 */
	private static final double TURN_BLOCKS = 0.3;

	/** Points this far apart along a line of points, with every corner kept. */
	public static List<Vec3> resample(List<Vec3> line, double spacing) {
		List<Vec3> out = new ArrayList<>();
		if (line.isEmpty()) {
			return out;
		}
		out.add(line.get(0));
		for (int i = 0; i + 1 < line.size(); i++) {
			Vec3 a = line.get(i);
			Vec3 b = line.get(i + 1);
			int pieces = Math.max(1, (int) Math.ceil(a.distanceTo(b) / spacing));
			for (int k = 1; k <= pieces; k++) {
				out.add(a.lerp(b, (double) k / pieces));
			}
		}
		return out;
	}

	private boolean isLineOpen(Vec3 a, Vec3 b, Vec3 first, Vec3 last, boolean room) {
		double length = a.distanceTo(b);
		int steps = Math.max(1, (int) Math.ceil(length));
		for (int k = 0; k <= steps; k++) {
			Vec3 p = a.lerp(b, (double) k / steps);
			if (!isOpenAt(p.x, p.y, p.z) || !isOpenAt(p.x + 1.0, p.y, p.z) || !isOpenAt(p.x - 1.0, p.y, p.z) || !isOpenAt(p.x, p.y, p.z + 1.0)
				|| !isOpenAt(p.x, p.y, p.z - 1.0) || !isOpenAt(p.x, p.y + 1.0, p.z) || !isOpenAt(p.x, p.y - 1.5, p.z)) {
				return false;
			}
			boolean nearAnEnd = p.distanceToSqr(first) < KEEP_ABOVE_FROM_BLOCKS * KEEP_ABOVE_FROM_BLOCKS || p.distanceToSqr(last) < KEEP_ABOVE_FROM_BLOCKS * KEEP_ABOVE_FROM_BLOCKS;
			if (!nearAnEnd && (!isOpenAt(p.x, p.y - 3.0, p.z) || room && (!isOpenAt(p.x + ROOM_BLOCKS, p.y, p.z) || !isOpenAt(p.x - ROOM_BLOCKS, p.y, p.z)
				|| !isOpenAt(p.x, p.y, p.z + ROOM_BLOCKS) || !isOpenAt(p.x, p.y, p.z - ROOM_BLOCKS)
				|| !isOpenAt(p.x + ROOM_BLOCKS, p.y - 3.0, p.z) || !isOpenAt(p.x - ROOM_BLOCKS, p.y - 3.0, p.z)
				|| !isOpenAt(p.x, p.y - 3.0, p.z + ROOM_BLOCKS) || !isOpenAt(p.x, p.y - 3.0, p.z - ROOM_BLOCKS)))) {
				return false;
			}
		}
		return true;
	}

	private boolean isOpenAt(double x, double y, double z) {
		return space.isOpenAt(x, y, z);
	}

	/** How many points ahead straightening looks for one it can reach in a straight line. */
	private static final int STRAIGHTEN_REACH = 80;
	/** Within this of either end the line may come down to the ground; beyond it, it stays three blocks clear above it. */
	private static final double KEEP_ABOVE_FROM_BLOCKS = 9.0;
	/**
	 * Beyond KEEP_ABOVE_FROM_BLOCKS of the ends, how far to each side of the line has to be open too. A click lands up to
	 * three blocks off the line, and a line pulled tight past a tree (a block clear of it) left the player beside the tree
	 * with every click along the way into its leaves: on Galatea's woodland bank the pilot could only click straight down,
	 * nine blocks under the way, and climb back. The three blocks under the line are kept open to either side too: the
	 * clicks come out with the body on the line and the player falls between them, so a tree top two blocks to one side
	 * and four under the line was in the way there.
	 */
	private static final double ROOM_BLOCKS = 2.5;
	/** How far a line with room has to go, as a share of the furthest line without it, to be taken instead. */
	private static final double ROOM_SHARE = 0.75;

	private Node node(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		Node node = nodes.get(key);
		if (node == null) {
			node = new Node(x, y, z);
			nodes.put(key, node);
		}
		return node;
	}

	private double estimate(Node node) {
		return distance(node.x - goalX, node.y - goalY, node.z - goalZ) * HEURISTIC_WEIGHT;
	}

	private static double distance(int dx, int dy, int dz) {
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	/**
	 * What a change of direction from one move to the next costs, in cubes. Every corner left in the way once it is
	 * straightened is a turn of the view in flight, and a turn of more than a few degrees costs the click after it most of
	 * a quarter of a second; a way with fewer, gentler corners is flown faster even where it is a little longer. A move
	 * from cube to cube can only go in 26 directions, so a straight line in any other direction is a staircase of moves 35
	 * to 55 degrees apart: those are free, and only a turn sharper than that is priced, more the sharper it is.
	 */
	private static double cornerCost(int inX, int inY, int inZ, int dx, int dy, int dz) {
		if (inX == 0 && inY == 0 && inZ == 0) {
			return 0.0;
		}
		double cos = (inX * dx + inY * dy + inZ * dz) / (distance(inX, inY, inZ) * distance(dx, dy, dz));
		return cos >= FREE_TURN_COS ? 0.0 : CORNER_COST * (FREE_TURN_COS - cos) / (FREE_TURN_COS + 1.0);
	}

	/** The cosine of the sharpest change of direction that costs nothing: 60 degrees, a little over the staircase's 55. */
	private static final double FREE_TURN_COS = 0.5;
	/** What turning right round costs, in cubes; a right angle costs a third of it. */
	private static final double CORNER_COST = 3.0;

	private double surcharge(Node node) {
		if (node.extra < 0.0) {
			node.extra = space.surcharge(node.x, node.y, node.z);
		}
		return node.extra;
	}

	/** The nearest open cube to a place on the ground: the one it is in, or failing that the ones above it and around those. */
	private int[] openCellNear(BlockPos feet) {
		return space.openCellNear(feet.getX(), feet.getY(), feet.getZ(), REACH_UP);
	}
}
