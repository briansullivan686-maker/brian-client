package com.pathwalker.navigation;

import com.pathwalker.movement.MovementProfile;
import net.minecraft.world.phys.Vec3;

/**
 * P7, an independent check: can a jump the field links be flown? The player's box (width x height) is moved tick by tick
 * through the world as the scanner reads it (WorldScanner cells: one box a block, from minY to maxY) with the game's movement rules (input push, the sprint jump's push, gravity,
 * drag on the ground and in the air, collision axis by axis, the step up), by a plain controller: run from the ground behind
 * the take-off toward the landing's centre holding forward, and jump on one ground tick. Every take-off tick is tried; the
 * jump is flyable if at least one lands on the landing block, and comfortable if two or more in a row do.
 *
 * <p>It shares nothing with the field's move model but the profile's constants (speeds, drag, jump power, gravity): no reach
 * table, no centre-to-centre or edge-to-edge measure, no arc sampling. Where the two disagree one of them is wrong, and the
 * flight check is the one that plays the physics.
 */
public final class FlightCheck {
	/** How a jump went: flyable, how many take-off ticks landed, the longest run of them, and why the best try failed. */
	public record Result(boolean flyable, int landed, int bestRun, int tried, String why, double takeoffSpeed, Approach approach) {
		public Result(boolean flyable, int landed, int bestRun, int tried, String why) {
			this(flyable, landed, bestRun, tried, why, Double.NaN, null);
		}

		public String summary() {
			return flyable ? String.format(java.util.Locale.ROOT, "flies (from %d of %d approaches, up to %d take-off ticks in a row)", landed, tried, bestRun) : "can't fly: " + why;
		}
	}

	private static final double EPS = 1.0E-7;
	private static final int MAX_TAKEOFF_TICKS = 40;
	private static final int MAX_FLIGHT_TICKS = 80;
	private static final boolean TRACE = System.getenv("PATHWALKER_FLY_TRACE") != null;
	/** A touch-down at the landing's height, at most WALK_ON_REACH from its place, may walk on to it within WALK_ON_TICKS. */
	private static final int WALK_ON_TICKS = 12;
	private static final double WALK_ON_REACH = 2.0;

	private final WorldScanner world;
	private final MovementProfile p;
	private final double half, height;

	public FlightCheck(WorldScanner world, MovementProfile profile) {
		this.world = world;
		this.p = profile;
		this.half = profile.width / 2.0;
		this.height = profile.height;
	}

	/**
	 * A jump from the place standing at (from: column centre, floor height) to the place at (to). The run-up is the level
	 * ground straight behind the take-off, away from the landing, up to 4 blocks, as far as the box fits.
	 */
	public Result jump(Vec3 from, Vec3 to) {
		double dx = to.x - from.x, dz = to.z - from.z, across = Math.hypot(dx, dz);
		if (across < 1.0E-6) {
			return new Result(false, 0, 0, 0, "no distance");
		}
		double ux = dx / across, uz = dz / across;
		// The run-ups: straight along the jump's line, or along either axis that heads toward the landing (a ledge or a
		// strip is run along, the turn made at the take-off). Each as long as the ground behind allows, up to 4 blocks.
		java.util.List<double[]> runs = new java.util.ArrayList<>();
		runs.add(new double[] {ux, uz, runUp(from, ux, uz)});
		if (Math.abs(ux) > 0.3 && Math.abs(uz) > 1.0E-6) {
			runs.add(new double[] {Math.signum(ux), 0.0, runUp(from, Math.signum(ux), 0.0)});
		}
		if (Math.abs(uz) > 0.3 && Math.abs(ux) > 1.0E-6) {
			runs.add(new double[] {0.0, Math.signum(uz), runUp(from, 0.0, Math.signum(uz))});
		}
		// The plain way first: run in from the back of the run-up holding forward, jump on some tick, hold forward in the air.
		Tries first = null;
		double[] run = runs.get(0);
		for (double[] r : runs) {
			Tries t = tries(from, to, r[2], r[0], r[1], 0, Integer.MAX_VALUE);
			if (first == null || t.landed > first.landed) {
				first = t;
				run = r;
			}
		}
		double back = run[2];
		ux = run[0];
		uz = run[1];
		if (first.landed > 0) {
			// Comfortable when at least half the approaches land; else the jump needs its approach just so.
			return new Result(true, first.landed, first.bestRun, first.tried, first.landed * 2 >= first.tried ? ""
				: String.format(java.util.Locale.ROOT, "only with care: %d of %d approaches land", first.landed, first.tried), first.minSpeed, first.approach);
		}
		// Then the careful ways a player has: a shorter run-up (from the take-off's centre), letting go of forward some ticks
		// into the jump, or jumping first and pushing a few ticks later. Flyable, but not comfortable.
		int[][] policies = {{0, Integer.MAX_VALUE}, {0, 3}, {0, 5}, {0, 7}, {0, 9}, {0, 12}, {2, Integer.MAX_VALUE}, {4, Integer.MAX_VALUE}, {6, Integer.MAX_VALUE}};
		for (double b : new double[] {back, 0.0}) {
			for (int[] policy : policies) {
				if (b == back && policy[0] == 0 && policy[1] == Integer.MAX_VALUE) {
					continue;
				}
				Tries t = tries(from, to, b, ux, uz, policy[0], policy[1]);
				if (t.landed > 0) {
					return new Result(true, t.landed, t.bestRun, t.tried, String.format(java.util.Locale.ROOT, "only with care: run-up %.2f, push ticks %d-%s", b, policy[0],
						policy[1] == Integer.MAX_VALUE ? "end" : String.valueOf(policy[1])), t.minSpeed, t.approach);
				}
			}
		}
		return new Result(false, 0, 0, first.tried, first.why);
	}

	private record Tries(int landed, int bestRun, int tried, String why, double closest, double minSpeed, Approach approach) {
	}

	/** One way to fly a jump: the run-up's direction and length behind the take-off's centre, the take-off tick, the push window. */
	public record Approach(double rx, double rz, double back, int jumpAt, int pushFrom, int pushUntil) {
	}

	/** One flight as flown: landed or why not, where the body ended, whether it hit something in the air, its path tick by tick. */
	public record Flight(boolean landed, String result, Vec3 end, boolean hit, double takeoffSpeed, java.util.List<Vec3> path, Vec3 takeoff, Vec3 velocity, Vec3 hitAt) {
	}

	/**
	 * A player jumps on whole ticks, so where the last take-off before the edge falls depends on where the run-up began: up
	 * to a tick's travel (0.73 blocks at a God Potion sprint) short of the edge. A player (and the movement planner) shifts
	 * the approach to put it at the edge; PHASES are those shifts. Landed counts the phases from which some take-off tick
	 * lands: all of them is a comfortable jump, one of them a jump that needs the approach just so.
	 */
	private static final double[] PHASES = {0.0, 0.12, 0.24, 0.36, 0.48, 0.60};

	private Tries tries(Vec3 from, Vec3 to, double back, double ux, double uz, int pushFrom, int pushUntil) {
		int landed = 0, bestRun = 0, tried = 0;
		String why = "never on the ground at the take-off";
		double closest = Double.MAX_VALUE, minSpeed = Double.NaN;
		Approach approach = null;
		for (double phase : PHASES) {
			if (phase > back + 1.0E-9 && phase > 0.0) {
				break;
			}
			Tries t = triesFrom(from, to, back - phase, ux, uz, pushFrom, pushUntil);
			tried++;
			if (t.landed > 0) {
				landed++;
				bestRun = Math.max(bestRun, t.bestRun);
				minSpeed = Double.isNaN(minSpeed) ? t.minSpeed : Math.min(minSpeed, t.minSpeed);
				if (approach == null) {
					approach = t.approach;
				}
			} else if (tried == 1 || t.closest < closest) {
				closest = t.closest;
				why = t.why;
			}
		}
		return new Tries(landed, bestRun, tried, why, closest, minSpeed, approach);
	}

	private Tries triesFrom(Vec3 from, Vec3 to, double back, double ux, double uz, int pushFrom, int pushUntil) {
		int fromX = (int) Math.floor(from.x), fromZ = (int) Math.floor(from.z);
		int toX = (int) Math.floor(to.x), toZ = (int) Math.floor(to.z);
		int landed = 0, run = 0, bestRun = 0, tried = 0;
		String why = "never on the ground at the take-off";
		double closest = Double.MAX_VALUE, minSpeed = Double.NaN;
		Approach approach = null;
		for (int jumpAt = 0; jumpAt < MAX_TAKEOFF_TICKS; jumpAt++) {
			Sim sim = new Sim(from.x - ux * back, from.y, from.z - uz * back, ux, uz);
			String result = sim.fly(to, jumpAt, fromX, fromZ, toX, toZ, from.y, pushFrom, pushUntil);
			if (TRACE) {
				System.out.printf(java.util.Locale.ROOT, "  try back %.2f push %d-%d jumpAt %d: %s (ended at %.3f %.3f %.3f)%n", back, pushFrom, pushUntil, jumpAt, result, sim.x, sim.y, sim.z);
			}
			if (result == null) {
				// The take-off tick came after the player had left the take-off block: later ticks can only be worse.
				break;
			}
			tried++;
			if (result.equals("landed")) {
				landed++;
				run++;
				bestRun = Math.max(bestRun, run);
				minSpeed = Double.isNaN(minSpeed) ? sim.takeoffSpeed : Math.min(minSpeed, sim.takeoffSpeed);
				if (approach == null) {
					approach = new Approach(ux, uz, back, jumpAt, pushFrom, pushUntil);
				}
			} else {
				run = 0;
				double miss = Math.hypot(sim.x - to.x, sim.z - to.z) + Math.abs(sim.y - to.y);
				if (miss < closest) {
					closest = miss;
					why = result;
				}
			}
		}
		return new Tries(landed, bestRun, tried, why, closest, minSpeed, approach);
	}

	/** How far back from the take-off's centre, along -(rx, rz), there is floor at its height and room for the box. */
	private double runUp(Vec3 from, double rx, double rz) {
		double back = 0.0;
		for (double b = 0.25; b <= 4.0; b += 0.25) {
			if (!standable(from.x - rx * b, from.y, from.z - rz * b)) {
				break;
			}
			back = b;
		}
		return back;
	}

	/** Whether the box stands at (x, y, z): its feet on a block top at y under it, nothing in the box. */
	private boolean standable(double x, double y, double z) {
		Box b = new Box(x - half, y, z - half, x + half, y + height, z + half);
		if (collides(b)) {
			return false;
		}
		return collides(new Box(b.minX, y - 0.01, b.minZ, b.maxX, y, b.maxZ));
	}

	/** One try: the player's state as the game keeps it. */
	private final class Sim {
		double x, y, z, vx, vy, vz;
		boolean onGround = true;
		/** The horizontal speed on the take-off tick, before the sprint jump's push; whether the body hit anything in the air. */
		double takeoffSpeed = Double.NaN;
		boolean bumped;
		/** Where and how fast the body was on the take-off tick (before the jump's push), and where it first hit something in the air. */
		Vec3 takeoffAt, takeoffVelocity, hitAt;
		/** Where the body was each tick from the take-off on, when asked for (null: not kept). */
		java.util.List<Vec3> path;

		/** The run-up's direction: pushed along on the ground before the take-off. */
		final double rx, rz;

		Sim(double x, double y, double z, double rx, double rz) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.rx = rx;
			this.rz = rz;
			// Standing still, as the game leaves it: gravity pulls each tick and the ground stops it.
			this.vy = -p.gravity * p.verticalDragFactor();
		}

		/**
		 * Runs toward to and jumps on tick jumpAt. Returns "landed", a reason for a miss, or null if by tick jumpAt the player
		 * was no longer over the take-off block (or the run-up) on the ground.
		 */
		String fly(Vec3 to, int jumpAt, int fromX, int fromZ, int toX, int toZ, double fromY, int pushFrom, int pushUntil) {
			int tookOffAt = -1, landedAt = -1;
			// A landing in water (the field lands jumps in a channel to save the swim): reached once the body is in it over the
			// landing's column. The check doesn't swim, so water elsewhere is no landing.
			int ty = (int) Math.floor(to.y + 1.0E-3);
			boolean waterLanding = world.cell(toX, ty, toZ).water() || world.cell(toX, ty - 1, toZ).water();
			// exp/adaptive: a landing on a ladder or vine (the field's way climbs from there). The game holds a player whose feet
			// are in a climbable block (onClimbable: the block at the feet), so the jump is caught once the feet are in that
			// column's climbable blocks, at any height: the multilevel jumps onto a ladder's foot read as falls without this.
			boolean ladderLanding = world.cell(toX, ty, toZ).climbable();
			for (int tick = 0; tick < jumpAt + MAX_FLIGHT_TICKS; tick++) {
				double tx = to.x - x, tz = to.z - z, d = Math.hypot(tx, tz);
				double fx = d < 1.0E-6 ? 0.0 : tx / d, fz = d < 1.0E-6 ? 0.0 : tz / d;
				boolean wasOnGround = onGround;
				// In the air the push only within its window (ticks after the take-off); on the ground, before and after, always.
				boolean pushing = tookOffAt < 0 && tick != jumpAt || landedAt >= 0
					|| tick - (tookOffAt < 0 ? tick : tookOffAt) >= pushFrom && tick - (tookOffAt < 0 ? tick : tookOffAt) < pushUntil;
				if (tick == jumpAt) {
					if (!onGround || Math.abs(y - fromY) > 0.01 || !overOrBehind(fromX, fromZ, rx, rz)) {
						return null;
					}
					takeoffSpeed = Math.hypot(vx, vz);
					takeoffAt = new Vec3(x, y, z);
					takeoffVelocity = new Vec3(vx, 0.0, vz);
					vy = p.jumpPower();
					if (p.canSprint && pushFrom == 0) {
						vx += fx * 0.2;
						vz += fz * 0.2;
					}
					tookOffAt = tick;
					if (TRACE) {
						System.out.printf(java.util.Locale.ROOT, "  jump tick %d at %.3f %.3f %.3f, moving %.3f %.3f (%.3f b/t)%n", tick, x, y, z, vx, vz, Math.hypot(vx, vz));
					}
				}
				double push = !pushing ? 0.0 : wasOnGround ? p.groundAccelPerTick() : p.airAccelPerTick();
				// On the run-up, along it; from the take-off on, toward the landing.
				boolean runningUp = tookOffAt < 0 && tick != jumpAt;
				vx += (runningUp ? rx : fx) * push;
				vz += (runningUp ? rz : fz) * push;
				double[] moved = move(vx, vy, vz, wasOnGround);
				if (tookOffAt >= 0 && landedAt < 0 && hitAt == null && (Math.abs(moved[0] - vx) > EPS || Math.abs(moved[2] - vz) > EPS)) {
					hitAt = new Vec3(x, y, z);
				}
				if (Math.abs(moved[0] - vx) > EPS) {
					vx = 0.0;
					bumped |= tookOffAt >= 0;
				}
				if (Math.abs(moved[2] - vz) > EPS) {
					vz = 0.0;
					bumped |= tookOffAt >= 0;
				}
				onGround = vy < 0.0 && Math.abs(moved[1] - vy) > EPS;
				if (Math.abs(moved[1] - vy) > EPS) {
					vy = 0.0;
				}
				vy = (vy - p.gravity) * p.verticalDragFactor();
				if (path != null && tookOffAt >= 0) {
					path.add(new Vec3(x, y, z));
				}
				double drag = wasOnGround ? p.groundDragFactor() : p.airDragFactor();
				vx *= drag;
				vz *= drag;
				if (tookOffAt < 0) {
					if (!onGround) {
						// Walked off before the jump: this take-off tick is too late.
						return null;
					}
					continue;
				}
				if (landedAt >= 0) {
					// Walking on from the touch-down to the landing's place, on its level: done once over it, failed off the level.
					if (Math.abs(y - to.y) > 0.01) {
						return String.format(java.util.Locale.ROOT, "came down at the landing's height but left it walking on, at %.2f %.2f %.2f", x, y, z);
					}
					if (over(toX, toZ)) {
						return "landed";
					}
					if (tick - landedAt > WALK_ON_TICKS) {
						return String.format(java.util.Locale.ROOT, "came down at the landing's height but couldn't walk on to it, at %.2f %.2f %.2f", x, y, z);
					}
					continue;
				}
				if (onGround && tick > tookOffAt) {
					if (Math.abs(y - to.y) < 0.01) {
						if (over(toX, toZ)) {
							return "landed";
						}
						if (Math.hypot(x - to.x, z - to.z) > WALK_ON_REACH) {
							return String.format(java.util.Locale.ROOT, "came down at the landing's height %.2f from it, at %.2f %.2f %.2f", Math.hypot(x - to.x, z - to.z), x, y, z);
						}
						landedAt = tick;
						continue;
					}
					return String.format(java.util.Locale.ROOT, "came down at %.2f %.2f %.2f (%+.2f from the landing's height)%s", x, y, z, y - to.y, bumped ? " after hitting something" : "");
				}
				if (waterLanding && tookOffAt >= 0 && tick > tookOffAt && vy < 0.0 && y <= to.y + 0.01 && over(toX, toZ)) {
					return "landed";
				}
				if (ladderLanding && tookOffAt >= 0 && tick > tookOffAt) {
					int bx = (int) Math.floor(x), by = (int) Math.floor(y + 1.0E-3), bz = (int) Math.floor(z);
					if (bx == toX && bz == toZ && world.cell(bx, by, bz).climbable()) {
						return "landed";
					}
				}
				if (y < Math.min(fromY, to.y) - 3.0) {
					return "fell" + (bumped ? " after hitting something" : "");
				}
			}
			return "still in the air";
		}

		/** Whether the box overlaps block column (bx, bz) horizontally: standing on its top if the feet are there. */
		boolean over(int bx, int bz) {
			return x + half > bx + EPS && x - half < bx + 1 - EPS && z + half > bz + EPS && z - half < bz + 1 - EPS;
		}

		/** On the take-off block, or still behind it on the run-up (not past it). */
		boolean overOrBehind(int bx, int bz, double fx, double fz) {
			if (over(bx, bz)) {
				return true;
			}
			double cx = bx + 0.5 - x, cz = bz + 0.5 - z;
			return cx * fx + cz * fz > 0.0;
		}

		/** Moves the box by (dx, dy, dz) as the game does: y first, then the larger horizontal axis, with the step up. */
		double[] move(double dx, double dy, double dz, boolean wasOnGround) {
			Box b = box();
			double my = clipY(b, dy);
			Box after = b.offset(0, my, 0);
			double[] h = horizontal(after, dx, dz);
			boolean blocked = Math.abs(h[0] - dx) > EPS || Math.abs(h[1] - dz) > EPS;
			if (blocked && (wasOnGround || my != dy && dy < 0.0) && p.stepHeight > 0.0) {
				// The step up: rise by up to the step height, go across, come back down.
				double up = clipY(b, p.stepHeight);
				Box raised = b.offset(0, up, 0);
				double[] h2 = horizontal(raised, dx, dz);
				Box across = raised.offset(h2[0], 0, h2[1]);
				double down = clipY(across, -up + Math.min(0.0, dy));
				if (h2[0] * h2[0] + h2[1] * h2[1] > h[0] * h[0] + h[1] * h[1] + EPS) {
					x += h2[0];
					z += h2[1];
					y += up + down;
					return new double[] {h2[0], up + down, h2[1]};
				}
			}
			x += h[0];
			z += h[1];
			y += my;
			return new double[] {h[0], my, h[1]};
		}

		double[] horizontal(Box b, double dx, double dz) {
			if (Math.abs(dx) >= Math.abs(dz)) {
				double mx = clipX(b, dx);
				double mz = clipZ(b.offset(mx, 0, 0), dz);
				return new double[] {mx, mz};
			}
			double mz = clipZ(b, dz);
			double mx = clipX(b.offset(0, 0, mz), dx);
			return new double[] {mx, mz};
		}

		Box box() {
			return new Box(x - half, y, z - half, x + half, y + height, z + half);
		}
	}

	private record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		Box offset(double dx, double dy, double dz) {
			return new Box(minX + dx, minY + dy, minZ + dz, maxX + dx, maxY + dy, maxZ + dz);
		}
	}

	/** The collision box of a cell, as {bottom, top} within the block, or null where it has none. */
	private double[] shape(int x, int y, int z) {
		WorldScanner.Cell c = world.cell(x, y, z);
		if (c.empty() || c.climbable() || c.maxY() <= c.minY()) {
			return null;
		}
		return new double[] {y + c.minY(), y + c.maxY()};
	}

	private boolean collides(Box b) {
		for (int x = fl(b.minX); x <= fl(b.maxX - EPS); x++) {
			for (int z = fl(b.minZ); z <= fl(b.maxZ - EPS); z++) {
				for (int y = fl(b.minY) - 1; y <= fl(b.maxY - EPS); y++) {
					double[] s = shape(x, y, z);
					if (s != null && s[1] > b.minY + EPS && s[0] < b.maxY - EPS) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private double clipY(Box b, double dy) {
		int y0 = fl(Math.min(b.minY + dy, b.minY)) - 1, y1 = fl(Math.max(b.maxY + dy, b.maxY));
		for (int x = fl(b.minX + EPS); x <= fl(b.maxX - EPS); x++) {
			for (int z = fl(b.minZ + EPS); z <= fl(b.maxZ - EPS); z++) {
				for (int y = y0; y <= y1; y++) {
					double[] s = shape(x, y, z);
					if (s == null) {
						continue;
					}
					if (dy < 0.0 && s[1] <= b.minY + EPS) {
						dy = Math.max(dy, s[1] - b.minY);
					} else if (dy > 0.0 && s[0] >= b.maxY - EPS) {
						dy = Math.min(dy, s[0] - b.maxY);
					}
				}
			}
		}
		return dy;
	}

	private double clipX(Box b, double dx) {
		int x0 = fl(Math.min(b.minX + dx, b.minX)), x1 = fl(Math.max(b.maxX + dx, b.maxX));
		for (int z = fl(b.minZ + EPS); z <= fl(b.maxZ - EPS); z++) {
			for (int y = fl(b.minY) - 1; y <= fl(b.maxY - EPS); y++) {
				for (int x = x0; x <= x1; x++) {
					double[] s = shape(x, y, z);
					if (s == null || s[1] <= b.minY + EPS || s[0] >= b.maxY - EPS) {
						continue;
					}
					if (dx > 0.0 && x >= b.maxX - EPS) {
						dx = Math.min(dx, x - b.maxX);
					} else if (dx < 0.0 && x + 1 <= b.minX + EPS) {
						dx = Math.max(dx, x + 1 - b.minX);
					}
				}
			}
		}
		return dx;
	}

	private double clipZ(Box b, double dz) {
		int z0 = fl(Math.min(b.minZ + dz, b.minZ)), z1 = fl(Math.max(b.maxZ + dz, b.maxZ));
		for (int x = fl(b.minX + EPS); x <= fl(b.maxX - EPS); x++) {
			for (int y = fl(b.minY) - 1; y <= fl(b.maxY - EPS); y++) {
				for (int z = z0; z <= z1; z++) {
					double[] s = shape(x, y, z);
					if (s == null || s[1] <= b.minY + EPS || s[0] >= b.maxY - EPS) {
						continue;
					}
					if (dz > 0.0 && z >= b.maxZ - EPS) {
						dz = Math.min(dz, z - b.maxZ);
					} else if (dz < 0.0 && z + 1 <= b.minZ + EPS) {
						dz = Math.max(dz, z + 1 - b.minZ);
					}
				}
			}
		}
		return dz;
	}

	private static int fl(double v) {
		return (int) Math.floor(v);
	}

	// ---- exp/adaptive: one flight at a time ----

	/** The careful ways of flying from a set take-off: push windows (the same as jump's). */
	private static final int[][] POLICIES = {{0, Integer.MAX_VALUE}, {0, 3}, {0, 5}, {0, 7}, {0, 9}, {0, 12}, {2, Integer.MAX_VALUE}, {4, Integer.MAX_VALUE}, {6, Integer.MAX_VALUE}};

	/**
	 * Whether a jump taken from this state (on the ground at at, moving at velocity, jumping this tick) can land on to with
	 * some way of pushing in the air: the take-off the player actually made, judged on its own. Flyable here and a miss in
	 * the game is a miss made in the air (or a world the check doesn't read right); not flyable is the take-off's fault.
	 */
	public Result fromState(Vec3 at, Vec3 velocity, Vec3 to) {
		int fromX = (int) Math.floor(at.x), fromZ = (int) Math.floor(at.z);
		int toX = (int) Math.floor(to.x), toZ = (int) Math.floor(to.z);
		double speed = Math.hypot(velocity.x, velocity.z);
		double rx = speed < 1.0E-6 ? 0.0 : velocity.x / speed, rz = speed < 1.0E-6 ? 0.0 : velocity.z / speed;
		int landed = 0;
		String why = "";
		for (int[] policy : POLICIES) {
			Sim sim = new Sim(at.x, at.y, at.z, rx, rz);
			sim.vx = velocity.x;
			sim.vz = velocity.z;
			String r = sim.fly(to, 0, fromX, fromZ, toX, toZ, at.y, policy[0], policy[1]);
			if ("landed".equals(r)) {
				landed++;
				if (landed == 1) {
					why = policy[0] == 0 && policy[1] == Integer.MAX_VALUE ? "" : String.format(java.util.Locale.ROOT, "only with care: push ticks %d-%s", policy[0],
						policy[1] == Integer.MAX_VALUE ? "end" : String.valueOf(policy[1]));
				}
			} else if (why.isEmpty() && landed == 0) {
				why = r == null ? "not on the ground at the take-off" : r;
			}
		}
		return new Result(landed > 0, landed, landed, POLICIES.length, why, speed, null);
	}

	/** One approach flown again (a retry made the way the check found landing), with its path. */
	public Flight replay(Vec3 from, Vec3 to, Approach a) {
		Sim sim = new Sim(from.x - a.rx() * a.back(), from.y, from.z - a.rz() * a.back(), a.rx(), a.rz());
		sim.path = new java.util.ArrayList<>();
		String r = sim.fly(to, a.jumpAt(), (int) Math.floor(from.x), (int) Math.floor(from.z), (int) Math.floor(to.x), (int) Math.floor(to.z), from.y, a.pushFrom(), a.pushUntil());
		return new Flight("landed".equals(r), r == null ? "never took off" : r, new Vec3(sim.x, sim.y, sim.z), sim.bumped, sim.takeoffSpeed, sim.path,
			sim.takeoffAt == null ? from : sim.takeoffAt, sim.takeoffVelocity == null ? Vec3.ZERO : sim.takeoffVelocity, sim.hitAt);
	}

	/**
	 * A plain player's jump: the full run-up along the jump's line, started phase short of its back (a run-up rarely starts
	 * just so), holding forward, jumping on the last tick still on the take-off block (at the edge), holding forward in the
	 * air. What a walker does without a plan for this jump: the lab's stand-in for the game.
	 */
	public Flight edgeTakeoff(Vec3 from, Vec3 to, double phase) {
		double dx = to.x - from.x, dz = to.z - from.z, across = Math.hypot(dx, dz);
		if (across < 1.0E-6) {
			return new Flight(false, "no distance", from, false, Double.NaN, java.util.List.of(), from, Vec3.ZERO, null);
		}
		double ux = dx / across, uz = dz / across;
		double back = Math.max(0.0, runUp(from, ux, uz) - phase);
		int fromX = (int) Math.floor(from.x), fromZ = (int) Math.floor(from.z), toX = (int) Math.floor(to.x), toZ = (int) Math.floor(to.z);
		int last = -1;
		for (int jumpAt = 0; jumpAt < MAX_TAKEOFF_TICKS; jumpAt++) {
			Sim sim = new Sim(from.x - ux * back, from.y, from.z - uz * back, ux, uz);
			if (sim.fly(to, jumpAt, fromX, fromZ, toX, toZ, from.y, 0, Integer.MAX_VALUE) == null) {
				break;
			}
			last = jumpAt;
		}
		if (last < 0) {
			return new Flight(false, "never on the ground at the take-off", from, false, Double.NaN, java.util.List.of(), from, Vec3.ZERO, null);
		}
		return replay(from, to, new Approach(ux, uz, back, last, 0, Integer.MAX_VALUE));
	}

}
