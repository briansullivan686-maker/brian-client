package com.pathwalker.navigation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/**
 * A route optimised while it is being followed, in three zones:
 * <ul>
 * <li>Committed: everything up to the join just ahead of the player. It never changes under them, so the section they are on
 * keeps its index and every distance up to it stays the same when the rest is replaced.</li>
 * <li>Optimising: the next window ahead, smoothed (string pulling, corridor centring, rounded corners) and checked against
 * the world, one window per call. NavigationController calls once a tick from the start, so the whole route is done within a
 * second or so of setting off. Where a window meets the one before, the join is pulled straight too, so a straight walk is
 * one straight line rather than one kinked at every join.</li>
 * <li>Planned: the A* nodes beyond, one section per node as A* found them. They are valid moves as they stand, so if the
 * player ever gets there first nothing breaks; the line is just less direct.</li>
 * </ul>
 * A smoothed window that fails the transition check is rejected and its raw sections are kept. A window is always smoothed
 * against the world as it is now, and only from a join far enough ahead that the player can't be on it; anything from an
 * older route is simply never applied, because a new route gets a new ProgressiveRoute.
 */
public final class ProgressiveRoute {
	/** A join closer than this ahead of the player is left alone: the sections up to it are committed. */
	public static final double COMMIT_BLOCKS = 4.0;

	private final List<AStarPathfinder.Node> nodes;
	private final boolean complete;
	/** Committed and optimised points and types, ending at the frontier node: at its centre, or in a passage at the passage's middle beside it. */
	private final List<Vec3> donePoints = new ArrayList<>();
	private final List<MoveType> doneTypes = new ArrayList<>();
	/** Node index where the planned (raw) part begins. */
	private int frontier;
	private FollowPath path;
	private int accepted;
	private int rejected;
	private String lastProblem;
	private int invalid;
	private String lastInvalid;

	public ProgressiveRoute(List<AStarPathfinder.Node> cleanNodes, boolean complete) {
		this.nodes = cleanNodes;
		this.complete = complete;
		donePoints.add(PathSmoother.center(nodes.get(0)));
		rebuild();
	}

	public FollowPath path() {
		return path;
	}

	public boolean isFullyOptimised() {
		return frontier >= nodes.size() - 1;
	}

	public int accepted() {
		return accepted;
	}

	public int rejected() {
		return rejected;
	}

	/** Raw sections handed over that failed the transition check, and the last such failure (cleared on reading). */
	public int invalid() {
		return invalid;
	}

	public String takeInvalid() {
		String problem = lastInvalid;
		lastInvalid = null;
		return problem;
	}

	/** Why the last rejected window failed its check, or null. Cleared on reading. */
	public String takeProblem() {
		String problem = lastProblem;
		lastProblem = null;
		return problem;
	}

	/**
	 * Optimises the first window, from the very start of the route. Nothing is being followed yet, so nothing is committed:
	 * the line starts smoothed right at the player, as it does when a route is smoothed whole. (Applying the committed margin
	 * here left the first COMMIT_BLOCKS of every new route, replan and local repair as raw block-to-block sections.)
	 */
	public void begin(PathSmoother smoother, TransitionValidator validator, double window) {
		if (isFullyOptimised()) {
			return;
		}
		optimiseWindow(smoother, validator, window, Double.NaN);
		rebuild();
	}

	/**
	 * Optimises the next window, window blocks long, wherever it is: the caller decides when (NavigationController does one
	 * a tick until the whole route is done). along is the player's distance on the path. Returns whether the path changed;
	 * when it did, path() is a new path whose points up to the player's section are exactly the old ones.
	 */
	public boolean step(PathSmoother smoother, TransitionValidator validator, double along, double window) {
		if (isFullyOptimised()) {
			return false;
		}
		// Raw sections the player is already on, or about to be, are committed as they are. That only happens when the player
		// has outrun the optimiser: normally the whole route is optimised long before they get far along it.
		int from = frontier;
		while (from < nodes.size() - 1 && path.distanceAtPoint(donePoints.size() - 1 + (from - frontier)) < along + COMMIT_BLOCKS) {
			from++;
		}
		commitRaw(frontier, from, validator);
		frontier = from;
		if (!isFullyOptimised()) {
			optimiseWindow(smoother, validator, window, along);
		}
		rebuild();
		return true;
	}

	/**
	 * Smooths and checks the window that starts at the frontier, takes it or keeps its raw sections, and moves the frontier on.
	 * along is the player's distance on the path, or NaN before the route is followed.
	 */
	private void optimiseWindow(PathSmoother smoother, TransitionValidator validator, double window, double along) {
		int from = frontier;
		int to = from;
		double run = 0.0;
		while (to < nodes.size() - 1 && run < window) {
			run += distance(nodes.get(to), nodes.get(to + 1));
			to++;
		}
		// Where a jump, drop or climb starts a little further on, end the window there instead: smoothing stops at such a node
		// anyway, so the join is exactly what smoothing the whole route would have made.
		int natural = to;
		double extra = 0.0;
		while (natural < nodes.size() - 1 && nodes.get(natural + 1).via == MoveType.WALK && extra < window / 2.0) {
			extra += distance(nodes.get(natural), nodes.get(natural + 1));
			natural++;
		}
		if (natural < nodes.size() - 1 && nodes.get(natural + 1).via != MoveType.WALK || natural == nodes.size() - 1) {
			to = natural;
		}

		// A window cut from the middle of a walk hands its line on as it is, and takes over the last window's the same way: in
		// a passage that is the middle of the passage, not the node's block centre.
		boolean walksOn = to < nodes.size() - 1 && nodes.get(to + 1).via == MoveType.WALK;
		PathSmoother.Piece piece = smoother.smoothPiece(nodes.subList(from, to + 1), donePoints.get(donePoints.size() - 1), walksOn);
		List<String> problems = validator.check(new FollowPath(piece.points(), piece.types(), List.of(), false));
		if (problems.isEmpty()) {
			int join = donePoints.size() - 1;
			for (int i = 1; i < piece.points().size(); i++) {
				donePoints.add(piece.points().get(i));
			}
			doneTypes.addAll(piece.types());
			pullJoin(smoother, validator, join, along);
			accepted++;
			PathSmoother.noteCentred(piece.centred());
		} else {
			rejected++;
			lastProblem = problems.get(0);
			commitRaw(from, to, validator);
		}
		frontier = to;
	}

	/**
	 * Straightens the line across the join between the window just taken and the one before (PathSmoother.pullJoin), on the
	 * sections the player can't be on: those starting at least COMMIT_BLOCKS ahead of them. The path is the one from before
	 * this window, whose points up to the join are the same as donePoints. The joined stretch is checked again, and the join
	 * is left as it was if the straightened line fails.
	 */
	private void pullJoin(PathSmoother smoother, TransitionValidator validator, int join, double along) {
		if (join < 1 || Double.isNaN(along)) {
			return;
		}
		int firstMovable = -1;
		for (int i = 1; i <= join && i < path.size(); i++) {
			if (path.distanceAtPoint(i - 1) >= along + COMMIT_BLOCKS) {
				firstMovable = i;
				break;
			}
		}
		if (firstMovable < 0) {
			return;
		}
		List<Vec3> points = new ArrayList<>(donePoints);
		List<MoveType> types = new ArrayList<>(doneTypes);
		smoother.pullJoin(points, types, join, firstMovable);
		if (points.size() == donePoints.size()) {
			return;
		}
		int lo = Math.max(0, firstMovable - 1);
		int hi = Math.min(points.size() - 1, join + 2);
		if (!validator.check(new FollowPath(points.subList(lo, hi + 1), types.subList(lo, hi), List.of(), false)).isEmpty()) {
			return;
		}
		donePoints.clear();
		donePoints.addAll(points);
		doneTypes.clear();
		doneTypes.addAll(types);
	}

	/** Hands over the raw sections from node a to node b as they are, counting any that fail the transition check. */
	private void commitRaw(int a, int b, TransitionValidator validator) {
		if (b <= a) {
			return;
		}
		List<Vec3> points = new ArrayList<>();
		List<MoveType> types = new ArrayList<>();
		points.add(PathSmoother.center(nodes.get(a)));
		for (int i = a + 1; i <= b; i++) {
			points.add(PathSmoother.center(nodes.get(i)));
			types.add(nodes.get(i).via);
		}
		List<String> problems = validator.check(new FollowPath(points, types, List.of(), false));
		invalid += problems.size();
		if (!problems.isEmpty()) {
			lastInvalid = problems.get(0);
		}
		donePoints.addAll(points.subList(1, points.size()));
		doneTypes.addAll(types);
	}

	private void rebuild() {
		List<Vec3> points = new ArrayList<>(donePoints);
		List<MoveType> types = new ArrayList<>(doneTypes);
		for (int i = frontier + 1; i < nodes.size(); i++) {
			points.add(PathSmoother.center(nodes.get(i)));
			types.add(nodes.get(i).via);
		}
		if (points.size() == 1) {
			points.add(points.get(0));
			types.add(MoveType.WALK);
		}
		path = new FollowPath(points, types, nodes, complete);
	}

	private static double distance(AStarPathfinder.Node a, AStarPathfinder.Node b) {
		double dx = b.x - a.x;
		double dz = b.z - a.z;
		double dy = b.standY - a.standY;
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
