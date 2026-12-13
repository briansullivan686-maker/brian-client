package com.pathwalker.movement;

import com.pathwalker.navigation.WorldScanner;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import java.util.Arrays;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Ticks from a place to the search's target through the route's corridor, knowing the terrain: what E13's field goals
 * (TrajectoryPlanner FIELD_GOALS) charge a plan for where it ends. Built once a search, run backwards from the target over the
 * cells a player fits in (two cells of room) within the corridor's width of the route's line:
 * <ul>
 * <li>across, a block a cell (a diagonal 1.41) at the top speed onto or off a floor, at the air speed between two cells in the
 *     air where a player can be (rising from a floor nearby, or falling);</li>
 * <li>up, a fixed price a block, and only into cells a jump could reach: within RISE of a floor in some column within REACH;</li>
 * <li>down, a smaller price a block.</li>
 * </ul>
 * The corridor is a tube, not a band: a column is open only from BELOW_ROUTE under the lowest the route goes beside it to
 * ABOVE_ROUTE over the highest, so where the route's levels stack (the caverns ascent) the field can't follow the route's
 * line along another floor (e16-caverns: 28 blocks off on a level above while navigation waited at a drop).
 * Climbing is priced by the height climbed, not the ledges: a flight that clears three 1-block steps costs what one 3-block
 * ledge does, where the route's sections price three jumps. It is an estimate, not a bound (the reference solver's
 * HeuristicField is the bound). Its prices decide how a plan ending at the foot of a climb and one ending at its top compare:
 * at 3 ticks a block up (e16-caverns) climbing looked dearer than going along, and plans braked in the air to land a step
 * higher, hopping up staircases at half E13's speed; up a staircase run well the rise costs next to nothing. Momentum it leaves out (the
 * search adds the end's lack of speed); hazards, unloaded columns and the corridor's outside are walls.
 */
final class CostToGo implements TimeField {
	/** How far above a floor a jump takes the feet (God Potion apex 4.12, from a step's top), in cells. */
	private static final int RISE = 5;
	/** How far across a rising player can be from where it took off, in blocks. */
	private static final int REACH = 6;
	private static final float UNREACHED = Float.POSITIVE_INFINITY;
	private static final byte ROOM = 1;
	private static final byte FLOOR = 2;
	private static final byte RISEN = 4;
	/** Cells a player can rise into: within LIFT_RISE above a floor in its own column or one beside it (FIELD_LEVELS). */
	private static final byte LIFT = 8;
	private static final int LIFT_RISE = 4;
	/**
	 * E16e, PATHWALKER_TRAJECTORY_FIELD_LEVELS (default 1; 0 is E16d's field). Two changes for routes that pass over
	 * themselves. A column opens one band for each height the route passes it at (BELOW_ROUTE under to ABOVE_ROUTE over,
	 * merged only where they overlap), not one from the lowest to the highest. And rising is allowed only into LIFT cells:
	 * up from a floor at most LIFT_RISE below, in the cell's own column or one beside it (RISEN, a floor within REACH, still
	 * says where a player can move across in the air). e16d-tours, Dwarven tour 03: the route climbs a slab ramp to y 172,
	 * loops round and comes back over it at 181; the one band ran from 165 to 186, and RISEN let the field climb the wall
	 * between from the ramp's floors 6 blocks off. The field put the window's target 3.5 ticks from the ramp's foot, a
	 * whole loop away for a player, and the plans ended there out of states, round and round (28.70 s over e13olc's 34.70).
	 */
	private static final boolean LEVELS = !"0".equals(System.getenv("PATHWALKER_TRAJECTORY_FIELD_LEVELS"));
	/** How far below the route's lowest beside a column, and above its highest, the column is open (feet heights). */
	private static final double BELOW_ROUTE = 4.0;
	private static final double ABOVE_ROUTE = 5.0;

	private final int x0, y0, z0, nx, ny, nz;
	private final float[] dist;
	final int cells;
	final int reached;
	final double millis;

	private CostToGo(int x0, int y0, int z0, int nx, int ny, int nz, float[] dist, int cells, int reached, double millis) {
		this.x0 = x0;
		this.y0 = y0;
		this.z0 = z0;
		this.nx = nx;
		this.ny = ny;
		this.nz = nz;
		this.dist = dist;
		this.cells = cells;
		this.reached = reached;
		this.millis = millis;
	}

	/**
	 * The field over the corridor (x, z pairs along the route, heights corridorY) out to width either side, from below blocks
	 * under its lowest point to above over its highest, to the target (within targetRadius across and 0.6 up or down).
	 * Speeds in blocks a tick, up and down in ticks a block.
	 */
	static CostToGo build(WorldScanner scanner, int minBuildY, int maxBuildY, double[] corridor, double[] corridorY, double width, Vec3 target,
		double targetRadius, double topSpeed, double airSpeed, double up, double down, int below, int above) {
		long began = System.nanoTime();
		double minX = target.x, maxX = target.x, minZ = target.z, maxZ = target.z;
		double lowY = target.y, highY = target.y;
		for (int i = 0; i + 1 < corridor.length; i += 2) {
			minX = Math.min(minX, corridor[i]);
			maxX = Math.max(maxX, corridor[i]);
			minZ = Math.min(minZ, corridor[i + 1]);
			maxZ = Math.max(maxZ, corridor[i + 1]);
		}
		for (double y : corridorY) {
			lowY = Math.min(lowY, y);
			highY = Math.max(highY, y);
		}
		int margin = Mth.ceil(width) + 2;
		int x0 = Mth.floor(minX) - margin, z0 = Mth.floor(minZ) - margin;
		int nx = Mth.floor(maxX) + margin - x0 + 1, nz = Mth.floor(maxZ) + margin - z0 + 1;
		int y0 = Math.max(minBuildY, Mth.floor(lowY) - below);
		int ny = Math.min(maxBuildY, Mth.floor(highY) + above) - y0 + 1;
		int size = nx * ny * nz;
		byte[] kind = new byte[size];
		for (int i = 0; i < nx; i++) {
			for (int k = 0; k < nz; k++) {
				double cx = x0 + i + 0.5, cz = z0 + k + 0.5;
				double[] bands = LEVELS ? levels(corridor, corridorY, cx, cz, width + 0.75) : heights(corridor, corridorY, cx, cz, width + 0.75);
				if (bands == null || !scanner.isLoaded(x0 + i, z0 + k)) {
					continue;
				}
				for (int n = 0; n + 1 < bands.length; n += 2) {
					int jLow = Math.max(0, Mth.floor(bands[n] - BELOW_ROUTE) - y0), jHigh = Math.min(ny - 1, Mth.floor(bands[n + 1] + ABOVE_ROUTE) + 1 - y0);
					for (int j = jLow; j <= jHigh; j++) {
						WorldScanner.Cell c = scanner.cell(x0 + i, y0 + j, z0 + k);
						if (c.loaded() && !c.hazard() && (c.empty() || c.climbable() || c.maxY() <= 0.6F || c.minY() >= 0.5F)) {
							kind[(i * ny + j) * nz + k] = ROOM;
						}
					}
				}
			}
		}
		int cells = 0;
		for (int i = 0; i < nx; i++) {
			for (int k = 0; k < nz; k++) {
				for (int j = 1; j + 1 < ny; j++) {
					int at = (i * ny + j) * nz + k;
					if ((kind[at] & ROOM) == 0 || (kind[at + nz] & ROOM) == 0) {
						continue;
					}
					cells++;
					WorldScanner.Cell here = scanner.cell(x0 + i, y0 + j, z0 + k);
					WorldScanner.Cell under = scanner.cell(x0 + i, y0 + j - 1, z0 + k);
					if ((kind[at - nz] & ROOM) == 0 || here.climbable() || here.water() || under.water() || under.climbable()
						|| !here.empty() && here.maxY() <= 0.6F) {
						kind[at] |= FLOOR;
					}
				}
			}
		}
		for (int i = 0; i < nx; i++) {
			for (int k = 0; k < nz; k++) {
				for (int j = 0; j < ny; j++) {
					if ((kind[(i * ny + j) * nz + k] & FLOOR) == 0) {
						continue;
					}
					for (int di = -REACH; di <= REACH; di++) {
						for (int dk = -REACH; dk <= REACH; dk++) {
							int a = i + di, b = k + dk;
							if (a < 0 || b < 0 || a >= nx || b >= nz || di * di + dk * dk > REACH * REACH) {
								continue;
							}
							for (int u = 0; u <= RISE && j + u < ny; u++) {
								kind[(a * ny + j + u) * nz + b] |= RISEN;
								if (u <= LIFT_RISE && di * di + dk * dk <= 2) {
									kind[(a * ny + j + u) * nz + b] |= LIFT;
								}
							}
						}
					}
				}
			}
		}
		float[] dist = new float[size];
		Arrays.fill(dist, UNREACHED);
		LongHeapPriorityQueue open = new LongHeapPriorityQueue();
		int gx0 = Mth.floor(target.x - targetRadius) - x0, gx1 = Mth.floor(target.x + targetRadius) - x0;
		int gz0 = Mth.floor(target.z - targetRadius) - z0, gz1 = Mth.floor(target.z + targetRadius) - z0;
		int gy0 = Mth.floor(target.y - 0.6) - y0, gy1 = Mth.floor(target.y + 0.6) - y0;
		for (int i = Math.max(0, gx0); i <= Math.min(nx - 1, gx1); i++) {
			for (int k = Math.max(0, gz0); k <= Math.min(nz - 1, gz1); k++) {
				for (int j = Math.max(1, gy0); j <= Math.min(ny - 2, gy1); j++) {
					int at = (i * ny + j) * nz + k;
					if (fits(kind, at, nz, ny)) {
						dist[at] = 0.0F;
						open.enqueue(key(0.0F, at));
					}
				}
			}
		}
		float ground = (float) (1.0 / topSpeed), air = (float) (1.0 / airSpeed), diagonal = (float) Math.sqrt(2.0);
		float upCost = (float) up, downCost = (float) down;
		int reached = 0;
		while (!open.isEmpty()) {
			long top = open.dequeueLong();
			int at = (int) top;
			float d = Float.intBitsToFloat((int) (top >>> 32));
			if (d > dist[at]) {
				continue;
			}
			reached++;
			int i = at / (ny * nz), j = at / nz % ny, k = at % nz;
			// Across, from a neighbour at this height: at the top speed from its floor, at the air speed from mid-air (only where
			// a player can be in the air: rising from a floor nearby, never in the open far above every floor).
			for (int di = -1; di <= 1; di++) {
				for (int dk = -1; dk <= 1; dk++) {
					if (di == 0 && dk == 0) {
						continue;
					}
					int a = i + di, b = k + dk;
					if (a < 0 || b < 0 || a >= nx || b >= nz) {
						continue;
					}
					int from = (a * ny + j) * nz + b;
					if (!fits(kind, from, nz, ny) || (kind[from] & (FLOOR | RISEN)) == 0) {
						continue;
					}
					float step = (di != 0 && dk != 0 ? diagonal : 1.0F) * (((kind[from] | kind[at]) & FLOOR) != 0 ? ground : air);
					relax(dist, open, from, d + step);
				}
			}
			// From the cell below, rising into this one, where a jump reaches.
			if (j - 1 >= 1 && (kind[at] & (LEVELS ? LIFT : RISEN)) != 0 && fits(kind, at - nz, nz, ny)) {
				relax(dist, open, at - nz, d + upCost);
			}
			// From the cell above, falling into this one.
			if (j + 2 < ny && fits(kind, at + nz, nz, ny)) {
				relax(dist, open, at + nz, d + downCost);
			}
		}
		return new CostToGo(x0, y0, z0, nx, ny, nz, dist, cells, reached, (System.nanoTime() - began) / 1.0E6);
	}

	/**
	 * The cell a player at height y stands in: the one whose floor is the nearest block boundary. The feet of a player on a
	 * floor lower than a full block (a dirt path at .9375, soul sand .875, a bottom slab .5, snow layers) are inside the
	 * floor's own block, which is solid: read there, the field had no value and every such state paid FIELD_MISSING (30
	 * ticks). e16c-tours: Galatea's paths and the Dwarven Mines' slabs and stairs read missing, the plans kept off the
	 * route's own floor and went round at its edge (38 hangs, +98.75 s on e13olc); full stone blocks in the caverns never
	 * showed it.
	 */
	static int cellY(double y) {
		return Mth.floor(y + 0.5);
	}

	/**
	 * Ticks on from (x, y, z), between the cells' centres across (bilinear, where all four have a value; the cell's own
	 * otherwise), or NaN outside the field or in a cell it never reached.
	 */
	@Override
	public double ticks(double x, double y, double z) {
		int j = cellY(y) - y0;
		if (j < 1 || j + 1 >= ny) {
			return Double.NaN;
		}
		int i = Mth.floor(x) - x0, k = Mth.floor(z) - z0;
		float own = value(i, j, k);
		if (own == UNREACHED) {
			return Double.NaN;
		}
		double fx = x - x0 - 0.5, fz = z - z0 - 0.5;
		int i0 = Mth.floor(fx), k0 = Mth.floor(fz);
		double tx = fx - i0, tz = fz - k0;
		float a = value(i0, j, k0), b = value(i0 + 1, j, k0), c = value(i0, j, k0 + 1), d = value(i0 + 1, j, k0 + 1);
		if (a == UNREACHED || b == UNREACHED || c == UNREACHED || d == UNREACHED) {
			return own;
		}
		return (a * (1 - tx) + b * tx) * (1 - tz) + (c * (1 - tx) + d * tx) * tz;
	}

	/** The way on from (x, y, z) at its height, as a unit (x, z): toward its lowest neighbour; null where none is lower. */
	@Override
	public double[] downhill(double x, double y, double z) {
		int i = Mth.floor(x) - x0, j = cellY(y) - y0, k = Mth.floor(z) - z0;
		if (j < 1 || j + 1 >= ny) {
			return null;
		}
		float own = value(i, j, k);
		float best = own;
		int bi = 0, bk = 0;
		for (int di = -1; di <= 1; di++) {
			for (int dk = -1; dk <= 1; dk++) {
				float v = value(i + di, j, k + dk);
				if ((di != 0 || dk != 0) && v < best) {
					best = v;
					bi = di;
					bk = dk;
				}
			}
		}
		if (bi == 0 && bk == 0) {
			return null;
		}
		double length = Math.hypot(bi, bk);
		return new double[] {bi / length, bk / length};
	}

	private float value(int i, int j, int k) {
		if (i < 0 || k < 0 || i >= nx || k >= nz || j < 1 || j + 1 >= ny) {
			return UNREACHED;
		}
		return dist[(i * ny + j) * nz + k];
	}

	private static boolean fits(byte[] kind, int at, int nz, int ny) {
		int j = at / nz % ny;
		return j >= 1 && j + 1 < ny && (kind[at] & ROOM) != 0 && (kind[at + nz] & ROOM) != 0;
	}

	private static void relax(float[] dist, LongHeapPriorityQueue open, int at, float d) {
		if (d < dist[at]) {
			dist[at] = d;
			open.enqueue(key(d, at));
		}
	}

	/** Non-negative floats order as their bits do, so the distance's bits over the index sort by distance. */
	private static long key(float d, int at) {
		return (long) Float.floatToIntBits(d) << 32 | at & 0xFFFFFFFFL;
	}

	/**
	 * The lowest and highest the route goes (its points' heights, between them as the line runs) on the parts of its line
	 * within reach of (x, z); null where none is.
	 */
	/**
	 * The heights the route passes (x, z) at within reach, as bands [low, high, low, high, ...] sorted and merged where their
	 * open cells (BELOW_ROUTE under to ABOVE_ROUTE over) would overlap or touch; null when the route passes nowhere near.
	 */
	private static double[] levels(double[] corridor, double[] corridorY, double x, double z, double reach) {
		java.util.List<double[]> near = new java.util.ArrayList<>();
		for (int i = 0, p = 0; i + 3 < corridor.length; i += 2, p++) {
			double ax = corridor[i], az = corridor[i + 1], bx = corridor[i + 2], bz = corridor[i + 3];
			double dx = bx - ax, dz = bz - az;
			double length = dx * dx + dz * dz;
			double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
			if (Math.hypot(x - (ax + t * dx), z - (az + t * dz)) <= reach) {
				double y = corridorY[p] + t * (corridorY[p + 1] - corridorY[p]);
				near.add(new double[] {Math.min(y, Math.min(corridorY[p], corridorY[p + 1])), Math.max(y, Math.max(corridorY[p], corridorY[p + 1]))});
			}
		}
		if (near.isEmpty()) {
			return null;
		}
		near.sort((a, b) -> Double.compare(a[0], b[0]));
		double[] out = new double[near.size() * 2];
		int n = 0;
		for (double[] band : near) {
			// Open cells run from floor(low - BELOW_ROUTE) to floor(high + ABOVE_ROUTE) + 1: bands whose cells meet are one.
			if (n > 0 && Mth.floor(band[0] - BELOW_ROUTE) <= Mth.floor(out[n - 1] + ABOVE_ROUTE) + 2) {
				out[n - 1] = Math.max(out[n - 1], band[1]);
			} else {
				out[n++] = band[0];
				out[n++] = band[1];
			}
		}
		return java.util.Arrays.copyOf(out, n);
	}

	private static double[] heights(double[] corridor, double[] corridorY, double x, double z, double reach) {
		double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
		for (int i = 0, p = 0; i + 3 < corridor.length; i += 2, p++) {
			double ax = corridor[i], az = corridor[i + 1], bx = corridor[i + 2], bz = corridor[i + 3];
			double dx = bx - ax, dz = bz - az;
			double length = dx * dx + dz * dz;
			double t = length < 1.0E-9 ? 0.0 : Mth.clamp(((x - ax) * dx + (z - az) * dz) / length, 0.0, 1.0);
			if (Math.hypot(x - (ax + t * dx), z - (az + t * dz)) <= reach) {
				double y = corridorY[p] + t * (corridorY[p + 1] - corridorY[p]);
				low = Math.min(low, Math.min(y, Math.min(corridorY[p], corridorY[p + 1])));
				high = Math.max(high, Math.max(y, Math.max(corridorY[p], corridorY[p + 1])));
			}
		}
		return low > high ? null : new double[] {low, high};
	}
}
