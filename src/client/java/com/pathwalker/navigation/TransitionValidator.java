package com.pathwalker.navigation;

import com.pathwalker.movement.MovementProfile;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Checks a finished route, section by section, against the world and the player's movement, independently of how the route
 * was built. Each section's move type has to match what it really asks of the player: walking stays on continuous ground
 * that ends on the next point's own floor, a drop goes down no further than is safe, a jump up rises no higher than the jump
 * reaches. A section that fails is a route the player can't follow, like the Barn stretch that was labelled walking while
 * dropping 7.5 blocks from a loft to the floor beneath it.
 */
public final class TransitionValidator {
	private static final double SAMPLE_STEP = 0.25;
	private static final double FLOOR_TOLERANCE = 0.05;
	private static final double BODY_HALF_WIDTH = 0.29;
	private static final double WALK_STEP_DOWN = 1.0;

	private final WorldScanner scanner;
	private final MovementProfile profile;
	private final double maxFall;

	public TransitionValidator(WorldScanner scanner, MovementProfile profile, double maxFall) {
		this.scanner = scanner;
		this.profile = profile;
		this.maxFall = maxFall;
	}

	/** One problem per section that fails, with its index and the reason, for logs and the debug overlay. */
	public List<String> check(FollowPath path) {
		List<String> problems = new ArrayList<>();
		for (int i = 0; i < path.size() - 1; i++) {
			String problem = checkSection(path.point(i), path.point(i + 1), path.segmentType(i));
			if (problem != null) {
				Vec3 a = path.point(i);
				Vec3 b = path.point(i + 1);
				problems.add(String.format("section %d %s (%.2f %.2f %.2f -> %.2f %.2f %.2f): %s", i, path.segmentType(i), a.x, a.y, a.z, b.x, b.y, b.z, problem));
			}
		}
		return problems;
	}

	private String checkSection(Vec3 from, Vec3 to, MoveType type) {
		double rise = to.y - from.y;
		switch (type) {
			case WALK -> {
				return walkProblem(from, to);
			}
			case DROP -> {
				if (rise > profile.stepHeight + FLOOR_TOLERANCE) {
					return String.format("goes up %.2f", rise);
				}
				if (-rise > maxFall + FLOOR_TOLERANCE) {
					return String.format("falls %.2f, more than the safe %.2f", -rise, maxFall);
				}
			}
			case JUMP_UP -> {
				if (rise > profile.jumpApex() + FLOOR_TOLERANCE) {
					return String.format("rises %.2f, higher than the jump's %.2f", rise, profile.jumpApex());
				}
				if (rise < -FLOOR_TOLERANCE) {
					return String.format("goes down %.2f", -rise);
				}
				return headroomProblem(from, to);
			}
			case GAP_JUMP -> {
				if (rise > profile.jumpApex() + FLOOR_TOLERANCE) {
					return String.format("rises %.2f, higher than the jump's %.2f", rise, profile.jumpApex());
				}
				// From the top of the arc: the drop and the jump's own height. Into water, any fall will do.
				boolean intoWater = scanner.cell(Mth.floor(to.x), Mth.floor(to.y + FLOOR_TOLERANCE), Mth.floor(to.z)).water();
				if (!intoWater && profile.jumpApex() - rise > maxFall + FLOOR_TOLERANCE) {
					return String.format("falls %.2f from the top of the jump, more than the safe %.2f", profile.jumpApex() - rise, maxFall);
				}
				String corner = cornerProblem(from, to);
				return corner != null ? corner : headroomProblem(from, to);
			}
			case CLIMB -> {
				return climbOffProblem(from, to);
			}
			default -> {
			}
		}
		return null;
	}

	/**
	 * Climbing gets the feet to the top of the last ladder or vine block and no higher, since nobody can jump while hanging on
	 * one, whatever the potion: stepping off into the next column, the landing can be a step above that at most. On Galatea's
	 * west hill, with Jump Boost IV, a route climbed a vine that ends in block 128 and stepped off onto 130, and the player
	 * bobbed at the top of the vine for seven seconds. Standing on the ground in a ladder or vine block, a jump is possible, so
	 * only climbs that start hanging are checked.
	 */
	private String climbOffProblem(Vec3 from, Vec3 to) {
		int x = Mth.floor(from.x);
		int z = Mth.floor(from.z);
		if (x == Mth.floor(to.x) && z == Mth.floor(to.z)) {
			return null;
		}
		int y = Mth.floor(from.y + FLOOR_TOLERANCE);
		if (!scanner.cell(x, y, z).climbable()) {
			return null;
		}
		WorldScanner.Cell below = scanner.cell(x, y - 1, z);
		if (!below.empty() && !below.climbable() && below.maxY() >= 0.99F) {
			return null;
		}
		while (scanner.cell(x, y + 1, z).climbable()) {
			y++;
		}
		double reach = y + 1.0 + profile.stepHeight;
		if (to.y > reach + FLOOR_TOLERANCE) {
			return String.format("steps off at %.2f, but the ladder or vine ends in block %d, so the feet get no higher than %.2f", to.y, y, reach);
		}
		return null;
	}

	/**
	 * A jump up has to lift the feet to the landing's height before the body crosses into the landing block, so the block it
	 * crosses from needs room there for the whole body. On Galatea's west hill, with Jump Boost IV, a route went up a tree in
	 * 2-block jumps between its leaves with a leaf a block over the head: the jump stopped there, a block short, and the
	 * player fell back through the branches. A block with something in it at take-off height is one the jump goes over, so
	 * it is left to the route builder's own arc check.
	 */
	private String headroomProblem(Vec3 from, Vec3 to) {
		if (to.y - from.y <= profile.stepHeight + FLOOR_TOLERANCE) {
			return null;
		}
		int[] last = lastBlockBeforeLanding(from, to);
		if (last == null) {
			return null;
		}
		if (scanner.clear(last[0], last[1], from.y, profile.height) && !scanner.clear(last[0], last[1], to.y, profile.height)) {
			return String.format("no room for the body at the landing's height %.2f in the block jumped from, %d %d", to.y, last[0], last[1]);
		}
		return null;
	}

	/**
	 * Going diagonally, the last step into the landing passes the corners of the two blocks beside it, and a body 0.6 wide
	 * brushes both. On Galatea a 3-block diagonal jump clipped a wall's corner there, fell short into the gap beneath, and was
	 * tried again after a run-up, into the same corner: the walker looked to be trying to go through the wall.
	 */
	private String cornerProblem(Vec3 from, Vec3 to) {
		int[] last = lastBlockBeforeLanding(from, to);
		int landingX = Mth.floor(to.x);
		int landingZ = Mth.floor(to.z);
		if (last == null || last[0] == landingX || last[1] == landingZ) {
			return null;
		}
		double room = Math.max(from.y, to.y) + profile.height - to.y;
		if (!scanner.clear(landingX, last[1], to.y, room)) {
			return String.format("the body clips the corner of %d %d on the way into the landing", landingX, last[1]);
		}
		if (!scanner.clear(last[0], landingZ, to.y, room)) {
			return String.format("the body clips the corner of %d %d on the way into the landing", last[0], landingZ);
		}
		return null;
	}

	/** The last block the straight line from one point to the other crosses before the landing's, or null if they share one. */
	private static int[] lastBlockBeforeLanding(Vec3 from, Vec3 to) {
		int landingX = Mth.floor(to.x);
		int landingZ = Mth.floor(to.z);
		int lastX = Mth.floor(from.x);
		int lastZ = Mth.floor(from.z);
		if (lastX == landingX && lastZ == landingZ) {
			return null;
		}
		double dx = to.x - from.x;
		double dz = to.z - from.z;
		int steps = Math.max(1, (int) Math.ceil(Math.sqrt(dx * dx + dz * dz) / SAMPLE_STEP));
		for (int i = 1; i <= steps; i++) {
			double along = (double) i / steps;
			int x = Mth.floor(from.x + dx * along);
			int z = Mth.floor(from.z + dz * along);
			if (x == landingX && z == landingZ) {
				break;
			}
			lastX = x;
			lastZ = z;
		}
		return new int[] {lastX, lastZ};
	}

	/**
	 * Walks the straight line between the two points along its centre, following the floor one step at a time, and requires it
	 * to arrive on the end point's own floor. Any step bigger than the player's step height, or a gap, means it isn't walking.
	 */
	private String walkProblem(Vec3 from, Vec3 to) {
		double dx = to.x - from.x;
		double dz = to.z - from.z;
		double length = Math.sqrt(dx * dx + dz * dz);
		double floor = from.y;
		int steps = Math.max(1, (int) Math.ceil(length / SAMPLE_STEP));
		for (int i = 1; i <= steps; i++) {
			double along = (double) i / steps;
			double px = from.x + dx * along;
			double pz = from.z + dz * along;
			double next = supportNear(px, pz, floor);
			if (Double.isNaN(next)) {
				return String.format("no walkable ground under %.2f, %.2f near y %.1f", px, pz, floor);
			}
			floor = next;
		}
		if (Math.abs(floor - to.y) > profile.stepHeight + FLOOR_TOLERANCE) {
			return String.format("ends on a floor at %.2f, not the end point's %.2f", floor, to.y);
		}
		return null;
	}

	/**
	 * The highest floor under any part of the player's body at this spot that a step can reach. A player stands on whatever
	 * is under their 0.6-wide box: a diagonal step crosses the shared corner of four blocks, where the two blocks it doesn't
	 * enter may be empty without the player ever dropping.
	 */
	private double supportNear(double px, double pz, double previous) {
		double best = Double.NaN;
		for (double ox = -BODY_HALF_WIDTH; ox <= BODY_HALF_WIDTH; ox += 2.0 * BODY_HALF_WIDTH) {
			for (double oz = -BODY_HALF_WIDTH; oz <= BODY_HALF_WIDTH; oz += 2.0 * BODY_HALF_WIDTH) {
				double floor = floorNear(Mth.floor(px + ox), Mth.floor(pz + oz), previous);
				if (!Double.isNaN(floor) && (Double.isNaN(best) || floor > best)) {
					best = floor;
				}
			}
		}
		return best;
	}

	/**
	 * The floor a step can reach from the previous one in this column, highest first, or NaN. Up by the step height at most,
	 * since more needs a jump; down by up to a block, which walking simply steps off, as down a staircase.
	 */
	private double floorNear(int x, int z, double previous) {
		int base = Mth.floor(previous);
		for (int y = base + 1; y >= base - 2; y--) {
			double stand = scanner.standHeight(x, y, z);
			if (!Double.isNaN(stand) && stand - previous <= profile.stepHeight + FLOOR_TOLERANCE && previous - stand <= WALK_STEP_DOWN + FLOOR_TOLERANCE) {
				return stand;
			}
		}
		return Double.NaN;
	}
}
