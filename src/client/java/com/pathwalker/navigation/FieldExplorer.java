package com.pathwalker.navigation;

import com.pathwalker.movement.MovementProfile;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Arrays;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * NG1 (exp/nextgen): the guidance field found by exploring the ground from the destination, with no route to build round.
 *
 * <p>The band field (GuidanceField.build) covers the columns within 8 blocks of the block search's route, so it can only
 * improve on a way the route search already found. This explorer needs no route. It grows the field outward from the
 * destination over the places a player can stand, priced by the same moves (GuidanceField.Moves), and reads the world
 * only where the search goes: a column is scanned for floors when a place within a move of it is reached, and only at the
 * heights a move could come from. So it follows the ground wherever it leads, round obstacles, up and down levels, across
 * gaps a jump can clear, and is not bounded by any corridor.
 *
 * <p>The search is A* run backwards: costs are ticks from a place to the destination (exact for every place it closes,
 * whatever the heuristic), ordered by those ticks plus a lower bound on the ticks from the player to the place (straight
 * distance over the fastest a move can carry a player across). It stops once the player's place is closed and every place
 * left open would make the trip more than SLACK slower than the best, plus MARGIN ticks. What it covers is therefore the
 * ground of every way that is nearly as good as the best: competing ways round an obstacle or over another level are in
 * the field when they are close in time, and ground that can only be part of a much slower way is never read. That is
 * the adaptive coverage: wide where many ways compete, narrow where one way is clearly best, nothing where nothing helps.
 *
 * <p>Because the ticks are to the destination, they don't depend on where the player is: when the player strays beyond
 * the covered ground, retarget() moves the bound to the new place and continues the same search, keeping every place
 * already closed (the open places are re-ordered for the new place; the closed ones stay exact).
 *
 * <p>When nothing more can be reached, the outcome tells why: the destination is unreachable from here by the moves the
 * model knows (every way was followed to its end inside loaded ground), or unknown (a way ran into unloaded chunks or the
 * world's height limits), or the budget ran out.
 *
 * <p>The explorer is used on one thread at a time; the fields it makes are immutable snapshots for any thread to read.
 */
public final class FieldExplorer extends GuidanceField.Moves {
	public enum Outcome {
		/** The player's place has a value: there is a way, and the field covers the near-best ways to it. */
		REACHED,
		/** Every way from the destination was followed to its end in loaded ground; none comes from the player's place. */
		UNREACHABLE,
		/** No way found yet, but one may lead through unloaded chunks or past the height limits. */
		UNKNOWN,
		/** The node or time budget ran out first. */
		BUDGET,
		/** No place to stand at the destination. */
		NO_GOAL
	}

	/** The field covers ways up to this much slower than the best (0.3: 30%). PATHWALKER_EXPLORE_SLACK. */
	public static final double SLACK = envDouble("PATHWALKER_EXPLORE_SLACK", 0.3);
	/** ...plus this many ticks. PATHWALKER_EXPLORE_MARGIN. */
	public static final double MARGIN = envDouble("PATHWALKER_EXPLORE_MARGIN", 60.0);
	/** Places to stand the explorer may make, at most. PATHWALKER_EXPLORE_NODES. */
	public static final int NODE_BUDGET = (int) envDouble("PATHWALKER_EXPLORE_NODES", 400_000);
	/** Milliseconds a run may take, at most. PATHWALKER_EXPLORE_MS. */
	public static final double TIME_BUDGET_MS = envDouble("PATHWALKER_EXPLORE_MS", 1500.0);
	/** Jumps longer than two columns are tried from edges, as far as this. */
	private static final int JUMP_REACH = 10;
	/**
	 * Long jumps take off within this many columns of a gap, a drop or an obstacle low enough to jump onto (or anywhere onto
	 * higher ground). PATHWALKER_EXPLORE_RING. 2 cost up to 5% on jumps over fences that take off further back (lab, fences);
	 * 4 matches the band everywhere in the lab for about 5% more time.
	 */
	private static final int TAKEOFF_RING = (int) envDouble("PATHWALKER_EXPLORE_RING", 4);
	/** ...and land within this many (a flight carries on past the far edge). PATHWALKER_EXPLORE_LANDING_RING. */
	private static final int LANDING_RING = (int) envDouble("PATHWALKER_EXPLORE_LANDING_RING", 4);
	/** PATHWALKER_EXPLORE_LONG=0 leaves jumps longer than two columns out (an ablation). */
	private static final boolean LONG_JUMPS = envDouble("PATHWALKER_EXPLORE_LONG", 1) != 0;
	/** Long jumps also from and to places beside an obstacle low enough to jump onto (PATHWALKER_EXPLORE_HOPS=0: only gaps). */
	private static final boolean HOPS = envDouble("PATHWALKER_EXPLORE_HOPS", 1) != 0;
	/**
	 * A long jump is linked only where it beats what the place already has by this many ticks (PATHWALKER_EXPLORE_LONG_GAIN).
	 * At 2 a long jump found first stood against a better one up to 2 ticks shorter (16 dev worlds up to 2% slower than the
	 * band, mostly ledges and lava); 0.5 leaves 5, with the same number of jumps on the ways, for about 5% more time; 0 gains
	 * nothing more for 10%.
	 */
	private static final double LONG_GAIN = envDouble("PATHWALKER_EXPLORE_LONG_GAIN", 0.5);
	private static final double APEX_MARGIN = 0.15;
	private static final double TAKEOFF_TICKS = 1.0;
	private static final float UNREACHED = Float.POSITIVE_INFINITY;
	/** Rise buckets for the longest reach a jump can have (a quarter block each). */
	private static final double RISE_STEP = 0.25;

	private final int minY, maxY;
	private final Vec3 goal;
	private final double apex;
	/** Fastest a move carries a player across, blocks a tick: the heuristic's speed. */
	private final double topSpeed;
	private final double[] reachByRise;
	/**
	 * Whether sprint-jumping crosses flat ground faster than running (vanilla, Jump Boost without Speed): then a long jump can
	 * help anywhere, not only by gaps, and the rings are left out. With the God Potion running is faster than any jump, so
	 * the rings stay. The lab found hop chains on open ground and in mazes the band took and the explorer couldn't.
	 */
	private final boolean hopsPay;
	private final double lowestRise;

	private int count;
	private float[] g = new float[0];
	private int[] next = new int[0];
	private byte[] kind = new byte[0];
	private boolean[] closed = new boolean[0];
	/** -1 not known yet, 0 no, 1 yes: an edge has a column round it the player can't walk to on its level. */
	private byte[] edge = new byte[0];
	/** The same, -1/0/1: gapEdge and nearGap. */
	private byte[] gap = new byte[0];
	private byte[] near = new byte[0];
	private byte[] landingNear = new byte[0];
	private final Long2IntOpenHashMap nodeOf = new Long2IntOpenHashMap();
	/**
	 * Q7: the scanned columns, in tiles of 16 by 16 with the tiles used last in a small table by their place, so that a
	 * lookup needs no hashing. Each place the search closes looks at some 300 columns for jumps onto it (expand), and with
	 * the columns in two hash maps those lookups were a quarter of the search (q7p-long: 40% of the samples in that loop).
	 */
	private static final class Tile {
		final IntArrayList[] column = new IntArrayList[256];
		/** Per column, the feet heights scanned so far, as (lo << 32 | hi & 0xFFFFFFFF); NOT_SCANNED; UNLOADED. */
		final long[] range = new long[256];
		/** Per column: places not closed, and the closing count when one was last closed (0: none yet). The loops over the
		 * columns round a place skip a column on these, without touching its places (each is a cache miss or six). */
		final short[] open = new short[256];
		final int[] lastClose = new int[256];

		Tile() {
			Arrays.fill(range, NOT_SCANNED);
		}
	}

	private static final long NOT_SCANNED = Long.MIN_VALUE, UNLOADED = Long.MAX_VALUE;
	/** The tile and the column in it that scan() looked at last. */
	private Tile lastTile;
	private int lastColumn;
	private static final int RECENT_TILES = 64;
	private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
	private final Tile[] recentTiles = new Tile[RECENT_TILES];
	private final long[] recentTileKeys = new long[RECENT_TILES];
	/** Q7: the offsets a long jump can span (more than two columns, within JUMP_REACH and the longest reach), in expand's order. */
	private int[] jumpDx, jumpDz;
	private double[] jumpAcross, jumpNeed;
	private LongHeapPriorityQueue open = new LongHeapPriorityQueue();
	/**
	 * Q7: long jumps are looked at lazily (PATHWALKER_EXPLORE_LAZY=0: as each landing is closed, as before). Nearly every
	 * place on the island maps is a landing (within four columns of an edge), and each tried the jump onto it from every
	 * place within ten columns the search had not closed yet: 2.1 million jumps worked out on one Dwarven leg (arc, run-up,
	 * take-off ring), of which 1,834 ended on a way, because the walk arrives a few ticks later and is faster. Now a landing
	 * only notes, for each such take-off, the least a jump from it could come to (pendG, and an entry in the queue at that
	 * many ticks, marked PENDING). If walking has closed the take-off when the entry comes up, no jump from it could have
	 * been better, and none is worked out. If not, the jumps from it to the landings closed since it was last looked at are
	 * worked out, the least first (pull). A* stays exact: a jump that would give a place fewer ticks has an entry before
	 * the place is closed, and its landing is closed by then.
	 */
	static final boolean LAZY_JUMPS = envDouble("PATHWALKER_EXPLORE_LAZY", 1) != 0;
	private static final int PENDING = 1 << 30;
	private static final float NO_PENDING = Float.POSITIVE_INFINITY;
	/** Per place: the least ticks a jump from it noted and not yet looked at could give it, or NO_PENDING. */
	private float[] pendG = new float[0];
	/** Per place: when it was closed, counted in closings (0: not closed yet); and the count when its jumps were last looked at. */
	private int[] closeSeq = new int[0], pullSeq = new int[0];
	private int closings;
	private int pulls, jumpsTried;
	/** Q7: h per place for the target as it is (NaN: not worked out yet). Math.hypot is slow, and h is asked several times a place. */
	private double[] hOf = new double[0];
	/** Q7: profile.airTicks by rise (it plays the jump tick by tick): the rises last asked, by sixteenths. */
	private final double[] airRise = new double[256];
	private final int[] airTicksOf = new int[256];
	/** Q7: the two-column offsets (a jump over one column), for the lazy look from the take-off's side. */
	private static final int[] SHORT_DX = new int[16], SHORT_DZ = new int[16];
	private static final double[] SHORT_ACROSS = new double[16];

	static {
		int k = 0;
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				if (Math.max(Math.abs(dx), Math.abs(dz)) == 2) {
					SHORT_DX[k] = dx;
					SHORT_DZ[k] = dz;
					SHORT_ACROSS[k++] = Math.hypot(dx, dz);
				}
			}
		}
	}

	private long[] pullKeys = new long[64];
	private int[] pullN = new int[64], pullO = new int[64];

	private Vec3 target;
	private int targetNode = -1;
	private double bound = Double.POSITIVE_INFINITY;
	private boolean sawUnloaded;
	private boolean sawLimit;
	private int closedCount;
	private int longLinks;
	private int scannedColumns;
	private double millis;
	private Outcome outcome;
	private boolean goalSeeded;
	/** P7: jump links the flight check couldn't fly (verifyWay), as linkKey values: relax never takes them. */
	private LongOpenHashSet bannedJumps;

	public FieldExplorer(WorldScanner scanner, MovementProfile profile, Vec3 goal, double maxFall, int minY, int maxY) {
		super(scanner, profile, maxFall);
		this.goal = goal;
		this.minY = minY;
		this.maxY = maxY;
		this.apex = profile.jumpApex() - APEX_MARGIN;
		nodeOf.defaultReturnValue(-1);
		Arrays.fill(airRise, Double.NaN);
		nodeX = new int[0];
		nodeZ = new int[0];
		floor = new double[0];
		water = new boolean[0];
		climbable = new boolean[0];
		nearHazard = new boolean[0];
		confine = new float[0];
		// The longest reach for each rise, with the longest run-up: a cheap test before the real one, and the heuristic.
		lowestRise = -Math.ceil(maxFall / RISE_STEP) * RISE_STEP;
		int buckets = (int) Math.ceil((apex - lowestRise) / RISE_STEP) + 2;
		reachByRise = new double[buckets];
		double startMove = profile.moveAfterRunUp(4);
		double fastest = 1.0 / walkTicks;
		for (int i = 0; i < buckets; i++) {
			double rise = lowestRise + i * RISE_STEP;
			double reach = rise > apex ? Double.NaN : profile.jumpReach(rise, startMove);
			reachByRise[i] = Double.isNaN(reach) ? -1.0 : reach;
			if (!Double.isNaN(reach)) {
				// The heuristic must not overstate how fast a jump covers ground: the longest jump at this rise, at any angle.
				for (int a = 1; a <= JUMP_REACH; a++) {
					for (int b = 0; b <= a; b++) {
						double across = Math.hypot(a, b);
						if (GuidanceField.reachNeeded(a, b, across, profile.width) <= reach) {
							fastest = Math.max(fastest, across / jumpTicks(rise, across, reach));
						}
					}
				}
			}
		}
		this.topSpeed = fastest * 1.01;
		this.hopsPay = profile.hopSpeedPerTick() > profile.steadyMovePerTick();
	}

	public Outcome outcome() {
		return outcome;
	}

	public int closed() {
		return closedCount;
	}

	public int nodes() {
		return count;
	}

	public int scannedColumns() {
		return scannedColumns;
	}

	public double millis() {
		return millis;
	}

	public double topSpeed() {
		return topSpeed;
	}

	/** Ticks from the target place to the destination, or NaN while it has none. */
	public double targetTicks() {
		return targetNode >= 0 && closed[targetNode] ? g[targetNode] : Double.NaN;
	}

	/**
	 * Explores until the place at target (the player's feet) is closed and every way within the slack is covered, or the
	 * budget runs out. May be called again with another target: the search goes on from where it stopped.
	 */
	public Outcome explore(Vec3 target) {
		long began = System.nanoTime();
		if (!goalSeeded) {
			goalSeeded = true;
			IntArrayList goals = goalNodes();
			if (goals.isEmpty()) {
				outcome = Outcome.NO_GOAL;
				millis += (System.nanoTime() - began) / 1.0E6;
				return outcome;
			}
			this.target = target;
			Arrays.fill(hOf, Double.NaN);
			for (int j = 0; j < goals.size(); j++) {
				int n = goals.getInt(j);
				g[n] = 0.0F;
				open.enqueue(key((float) h(n), n));
			}
		} else if (!target.equals(this.target)) {
			this.target = target;
			Arrays.fill(hOf, Double.NaN);
			// The open places' order was for the old target: order them again. The closed ones keep their exact ticks.
			LongHeapPriorityQueue again = new LongHeapPriorityQueue(Math.max(16, open.size()));
			for (int n = 0; n < count; n++) {
				if (!closed[n] && g[n] != UNREACHED) {
					again.enqueue(key((float) (g[n] + h(n)), n));
				}
				if (!closed[n] && pendG[n] != NO_PENDING) {
					again.enqueue(key((float) (pendG[n] + h(n)), n | PENDING));
				}
			}
			open = again;
		}
		targetNode = placeAt(target);
		bound = targetNode >= 0 && closed[targetNode] ? g[targetNode] * (1.0 + SLACK) + MARGIN : Double.POSITIVE_INFINITY;
		outcome = run(began);
		millis += (System.nanoTime() - began) / 1.0E6;
		return outcome;
	}

	private Outcome run(long began) {
		int sinceClock = 0;
		while (!open.isEmpty()) {
			long top = open.firstLong();
			int n = (int) top;
			float f = Float.intBitsToFloat((int) (top >>> 32));
			if (f > bound) {
				return Outcome.REACHED;
			}
			open.dequeueLong();
			if ((n & PENDING) != 0) {
				// Q7: jumps from this place were noted. An entry for a note since replaced by a lower one is passed over.
				int m = n & ~PENDING;
				if (pendG[m] != NO_PENDING && f == (float) (pendG[m] + h(m))) {
					float least = pendG[m];
					pendG[m] = NO_PENDING;
					// Walking may have given m fewer ticks than any noted jump could since: then there is nothing to look at.
					if (!closed[m] && (g[m] == UNREACHED || least < g[m])) {
						pull(m);
						if (++sinceClock >= 256 && (sinceClock = 0) == 0 && (System.nanoTime() - began) / 1.0E6 > TIME_BUDGET_MS) {
							return targetNode >= 0 && closed[targetNode] ? Outcome.REACHED : Outcome.BUDGET;
						}
					}
				}
				continue;
			}
			if (closed[n] || f > g[n] + h(n) + 1.0E-3) {
				continue;
			}
			closed[n] = true;
			closedCount++;
			closeSeq[n] = ++closings;
			columnClosed(n, closings);
			if (n == targetNode) {
				bound = g[n] * (1.0 + SLACK) + MARGIN;
			} else if (targetNode < 0 && near(n, target)) {
				// The player wasn't on a known floor when the run began (in the air, say): the first place under them will do.
				targetNode = n;
				bound = g[n] * (1.0 + SLACK) + MARGIN;
			}
			expand(n);
			if (firstOnly && n == targetNode) {
				// The player's place is closed: its way is final (A* closes a place at its best), whatever else is explored.
				return Outcome.REACHED;
			}
			if (count > NODE_BUDGET || ++sinceClock >= 256 && (sinceClock = 0) == 0 && (System.nanoTime() - began) / 1.0E6 > TIME_BUDGET_MS) {
				return targetNode >= 0 && closed[targetNode] ? Outcome.REACHED : Outcome.BUDGET;
			}
		}
		if (targetNode >= 0 && closed[targetNode]) {
			return Outcome.REACHED;
		}
		return sawUnloaded || sawLimit ? Outcome.UNKNOWN : Outcome.UNREACHABLE;
	}

	/** Every place m with a move m -> n: the columns within two of n, and from edges, jumps up to JUMP_REACH across. */
	private void expand(int n) {
		int x = nodeX[n], z = nodeZ[n];
		double fn = floor[n];
		int lo = Mth.floor(fn - apex) - 1, hi = Mth.floor(fn + maxFall) + 2;
		float gn = g[n];
		double arrive = hazardTicks(n);
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				IntArrayList column = scan(x + dx, z + dz, lo, hi);
				if (column == null) {
					continue;
				}
				for (int j = 0; j < column.size(); j++) {
					int m = column.getInt(j);
					if (m == n || closed[m]) {
						continue;
					}
					if (LAZY_JUMPS && (dx == 2 || dx == -2 || dz == 2 || dz == -2)) {
						// Q7: two columns away the only move is a jump (link). Walking there takes three ticks and the jump a dozen,
						// so it is noted like the long ones, and worked out only where walking hasn't closed m first.
						if (water[m] || climbable[m]) {
							continue;
						}
						float least = gn + (float) (airTicks(fn - floor[m]) + TAKEOFF_TICKS + arrive);
						if (g[m] == UNREACHED || least < g[m]) {
							note(m, least);
						}
						continue;
					}
					double cost = link(m, n);
					if (!Double.isNaN(cost)) {
						relax(m, n, gn + (float) (cost + arrive), lastKind);
					}
				}
			}
		}
		// Landings: edges, near gaps, and anywhere in water (a jump into a channel saves the swim to there).
		if (!LONG_JUMPS || !hopsPay && !water[n] && !isEdge(n) && !nearGap(n, LANDING_RING, landingNear)) {
			return;
		}
		if (jumpDx == null) {
			jumpOffsets();
		}
		for (int o = 0; o < jumpDx.length; o++) {
			{
				int dx = jumpDx[o], dz = jumpDz[o];
				double across = jumpAcross[o], need = jumpNeed[o];
				IntArrayList column = scan(x + dx, z + dz, lo, hi);
				if (column == null || lastTile.open[lastColumn] == 0) {
					continue;
				}
				for (int j = 0; j < column.size(); j++) {
					int m = column.getInt(j);
					if (closed[m] || water[m] || climbable[m]) {
						continue;
					}
					double rise = fn - floor[m];
					if (rise > apex || -rise > maxFall + 0.01 || need > reachFor(rise)
						|| GuidanceField.JUMP_RULES && profile.jumpApex() - rise > jumpFall() + 0.01 && !water[n]) {
						continue;
					}
					// The take-off from m runs toward n: (-dx, -dz) is n's offset from m.
					float flight = (float) (airTicks(rise) + TAKEOFF_TICKS + arrive);
					if (g[m] != UNREACHED && gn + flight > g[m] - LONG_GAIN) {
						continue;
					}
					if (LAZY_JUMPS) {
						// Q7: noted, at the least the jump could come to; worked out only if that comes up before m is closed.
						note(m, gn + flight);
						continue;
					}
					tryJump(m, n, -dx, -dz, rise, across, need, gn, arrive);
				}
			}
		}
	}

	/** Q7: a jump from m might give it as few as least ticks: an entry in the queue there, unless one as low waits already. */
	private void note(int m, float least) {
		if (least < pendG[m]) {
			pendG[m] = least;
			open.enqueue(key((float) (least + h(m)), m | PENDING));
		}
	}

	private int airTicks(double rise) {
		int slot = (int) Math.floor(rise * 16.0) & 255;
		if (airRise[slot] == rise) {
			return airTicksOf[slot];
		}
		airRise[slot] = rise;
		return airTicksOf[slot] = profile.airTicks(rise);
	}

	/** The long jump from m to n ((dx, dz) is n's offset from m), taken where it is one and gives m fewer ticks by LONG_GAIN. */
	private void tryJump(int m, int n, int dx, int dz, double rise, double across, double need, float gn, double arrive) {
		// From near a gap or drop, or from anywhere onto higher ground (a jump up has a short reach, so few qualify).
		if (!hopsPay && rise <= profile.stepHeight && !nearGap(m, TAKEOFF_RING, near) && !crossesBreak(m, dx, dz, false)) {
			return;
		}
		jumpsTried++;
		double cost = jump(m, n, dx, dz, rise, across);
		if (!Double.isNaN(cost) && gn + cost + arrive < g[m] - LONG_GAIN) {
			// P7: a jump near the apex or near its reach is where the move model's approximations (the body's width,
			// whole-tick take-offs, the landing tick) decide it: flown before it is taken, when a flight check is set.
			if (this.flight != null && (rise > profile.jumpApex() - RISKY_RISE || need > reachFor(rise) - RISKY_REACH) && !flies(m, n)) {
				return;
			}
			relax(m, n, gn + (float) (cost + arrive), GuidanceField.JUMP);
			longLinks++;
		}
	}

	/**
	 * Q7: the long jumps from m to the landings closed since m was last looked at, the least first, until none left could
	 * give m fewer ticks. The same jumps expand tried from the landing's side: the landing a landing (an edge, near a gap,
	 * in water), within the apex, the safe fall and the reach. Only scanned columns are read (a closed landing's is).
	 */
	private void pull(int m) {
		pulls++;
		int since = pullSeq[m];
		pullSeq[m] = closings;
		if (water[m] || climbable[m]) {
			return;
		}
		int x = nodeX[m], z = nodeZ[m];
		double fm = floor[m];
		int found = 0;
		// No landing closed yet (or long jumps off): the offsets were never made, and there is no long jump to look for.
		int longs = !LONG_JUMPS || jumpDx == null ? 0 : jumpDx.length;
		for (int o = 0; o < longs; o++) {
			// As in expand: m is at the landing's column plus the offset.
			IntArrayList column = closedSince(x - jumpDx[o], z - jumpDz[o], since);
			if (column == null) {
				continue;
			}
			for (int j = 0; j < column.size(); j++) {
				int n = column.getInt(j);
				if (!closed[n] || closeSeq[n] <= since) {
					continue;
				}
				double rise = floor[n] - fm;
				if (rise > apex || -rise > maxFall + 0.01 || jumpNeed[o] > reachFor(rise)
					|| GuidanceField.JUMP_RULES && profile.jumpApex() - rise > jumpFall() + 0.01 && !water[n]) {
					continue;
				}
				if (!hopsPay && !water[n] && !isEdge(n) && !nearGap(n, LANDING_RING, landingNear)) {
					continue;
				}
				float least = g[n] + (float) (airTicks(rise) + TAKEOFF_TICKS + hazardTicks(n));
				if (g[m] != UNREACHED && least > g[m] - LONG_GAIN) {
					continue;
				}
				found = found(found, least, n, o);
			}
		}
		// The landings two columns away: any closed place, by a jump over the column between (link's last case).
		for (int o = 0; o < SHORT_DX.length; o++) {
			IntArrayList column = closedSince(x - SHORT_DX[o], z - SHORT_DZ[o], since);
			if (column == null) {
				continue;
			}
			for (int j = 0; j < column.size(); j++) {
				int n = column.getInt(j);
				if (!closed[n] || closeSeq[n] <= since) {
					continue;
				}
				float least = g[n] + (float) (airTicks(floor[n] - fm) + TAKEOFF_TICKS + hazardTicks(n));
				if (g[m] != UNREACHED && least >= g[m]) {
					continue;
				}
				found = found(found, least, n, -1 - o);
			}
		}
		if (found == 0) {
			return;
		}
		Arrays.sort(pullKeys, 0, found);
		for (int i = 0; i < found; i++) {
			float least = Float.intBitsToFloat((int) (pullKeys[i] >>> 32));
			if (g[m] != UNREACHED && least >= g[m]) {
				break;
			}
			int at = (int) pullKeys[i];
			int n = pullN[at], o = pullO[at];
			if (o < 0) {
				int s = -1 - o;
				jumpsTried++;
				double cost = jump(m, n, -SHORT_DX[s], -SHORT_DZ[s], floor[n] - fm, SHORT_ACROSS[s]);
				if (!Double.isNaN(cost)) {
					relax(m, n, g[n] + (float) (cost + hazardTicks(n)), GuidanceField.JUMP);
				}
				continue;
			}
			if (g[m] != UNREACHED && least > g[m] - LONG_GAIN) {
				continue;
			}
			tryJump(m, n, -jumpDx[o], -jumpDz[o], floor[n] - fm, jumpAcross[o], jumpNeed[o], g[n], hazardTicks(n));
		}
	}

	private int found(int found, float least, int n, int o) {
		if (found == pullKeys.length) {
			pullKeys = Arrays.copyOf(pullKeys, found * 2);
			pullN = Arrays.copyOf(pullN, found * 2);
			pullO = Arrays.copyOf(pullO, found * 2);
		}
		pullKeys[found] = key(least, found);
		pullN[found] = n;
		pullO[found] = o;
		return found + 1;
	}

	/** Q7: places whose noted jumps were looked at, and jumps worked out (arc and run-up). */
	public int pulls() {
		return pulls;
	}

	public int jumpsTried() {
		return jumpsTried;
	}

	/** The long-jump offsets, in the order the loops over dx and dz had them (the order places are made in decides ties). */
	private void jumpOffsets() {
		double longest = reachFor(-maxFall);
		IntArrayList dxs = new IntArrayList(), dzs = new IntArrayList();
		it.unimi.dsi.fastutil.doubles.DoubleArrayList acrosses = new it.unimi.dsi.fastutil.doubles.DoubleArrayList(), needs = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
		for (int dx = -JUMP_REACH; dx <= JUMP_REACH; dx++) {
			for (int dz = -JUMP_REACH; dz <= JUMP_REACH; dz++) {
				if (Math.max(Math.abs(dx), Math.abs(dz)) <= 2 || dx * dx + dz * dz > JUMP_REACH * JUMP_REACH) {
					continue;
				}
				double across = Math.sqrt(dx * dx + dz * dz);
				double need = GuidanceField.reachNeeded(dx, dz, across, profile.width);
				if (need > longest) {
					continue;
				}
				dxs.add(dx);
				dzs.add(dz);
				acrosses.add(across);
				needs.add(need);
			}
		}
		jumpDx = dxs.toIntArray();
		jumpDz = dzs.toIntArray();
		jumpAcross = acrosses.toDoubleArray();
		jumpNeed = needs.toDoubleArray();
	}

	private void relax(int m, int n, float t, byte how) {
		if (how == GuidanceField.JUMP && bannedJumps != null && !bannedJumps.isEmpty()) {
			long link = linkKey(m, n);
			if (bannedJumps.contains(link)) {
				refused.add(link);
				return;
			}
		}
		if (how == GuidanceField.JUMP && suspectCheck != null && !suspects.isEmpty() && t < g[m] && suspects.contains(place(nodeX[n], floor[n], nodeZ[n]))
			&& !fliesChecked(m, n)) {
			suspectRefused++;
			return;
		}
		if (t < g[m]) {
			g[m] = t;
			next[m] = n;
			kind[m] = how;
			open.enqueue(key((float) (t + h(m)), m));
		}
	}

	/** A lower bound on the ticks from the target to place n: the straight distance at the fastest a move goes across. */
	private double h(int n) {
		if (target == null) {
			return 0.0;
		}
		double known = hOf[n];
		if (known == known) {
			return known;
		}
		return hOf[n] = Math.hypot(nodeX[n] + 0.5 - target.x, nodeZ[n] + 0.5 - target.z) / topSpeed;
	}

	private double reachFor(double rise) {
		int i = (int) Math.floor((rise - lowestRise) / RISE_STEP);
		if (i < 0) {
			i = 0;
		}
		if (i >= reachByRise.length) {
			return -1.0;
		}
		// Reach falls as the rise grows: the bucket's low end is the most it can be.
		return reachByRise[i];
	}

	private static long key(float t, int n) {
		return ((long) Float.floatToIntBits(t) << 32) | (n & 0xFFFFFFFFL);
	}

	private static long columnKey(int x, int z) {
		return ((long) x << 32) | (z & 0xFFFFFFFFL);
	}

	/** The places to stand in column (x, z), scanned at least from feet height lo to hi; null if the chunk isn't loaded. */
	private IntArrayList scan(int x, int z, int lo, int hi) {
		if (lo < minY) {
			lo = minY;
			sawLimit = true;
		}
		if (hi > maxY - 2) {
			hi = maxY - 2;
			sawLimit = true;
		}
		Tile tile = tile(x, z, true);
		int c = (z & 15) << 4 | x & 15;
		lastTile = tile;
		lastColumn = c;
		long had = tile.range[c];
		if (had == NOT_SCANNED) {
			if (!scanner.isLoaded(x, z)) {
				sawUnloaded = true;
				tile.range[c] = UNLOADED;
				return null;
			}
			scannedColumns++;
			IntArrayList made = new IntArrayList(2);
			tile.column[c] = made;
			scanRange(x, z, lo, hi, made);
			tile.range[c] = ((long) lo << 32) | (hi & 0xFFFFFFFFL);
			return made;
		}
		if (had == UNLOADED) {
			sawUnloaded = true;
			return null;
		}
		IntArrayList column = tile.column[c];
		int sLo = (int) (had >> 32), sHi = (int) had;
		if (lo < sLo || hi > sHi) {
			if (lo < sLo) {
				scanRange(x, z, lo, sLo - 1, column);
			}
			if (hi > sHi) {
				scanRange(x, z, sHi + 1, hi, column);
			}
			tile.range[c] = ((long) Math.min(lo, sLo) << 32) | (Math.max(hi, sHi) & 0xFFFFFFFFL);
		}
		return column;
	}

	/** The tile column (x, z) is in; made when there is none yet and make is set, else null. */
	private Tile tile(int x, int z, boolean make) {
		int tx = x >> 4, tz = z >> 4;
		long key = columnKey(tx, tz);
		int slot = tx & 7 | (tz & 7) << 3;
		Tile tile = recentTiles[slot];
		if (tile != null && recentTileKeys[slot] == key) {
			return tile;
		}
		tile = tiles.get(key);
		if (tile == null) {
			if (!make) {
				return null;
			}
			tile = new Tile();
			tiles.put(key, tile);
		}
		recentTiles[slot] = tile;
		recentTileKeys[slot] = key;
		return tile;
	}

	/** Column (x, z)'s places where one of them was closed after the closing count given, else null. */
	private IntArrayList closedSince(int x, int z, int since) {
		Tile tile = tile(x, z, false);
		if (tile == null) {
			return null;
		}
		int c = (z & 15) << 4 | x & 15;
		return tile.lastClose[c] > since ? tile.column[c] : null;
	}

	private void columnClosed(int n, int seq) {
		Tile tile = tile(nodeX[n], nodeZ[n], true);
		int c = (nodeZ[n] & 15) << 4 | nodeX[n] & 15;
		tile.open[c]--;
		tile.lastClose[c] = seq;
	}

	private void columnReopened(int n) {
		tile(nodeX[n], nodeZ[n], true).open[(nodeZ[n] & 15) << 4 | nodeX[n] & 15]++;
	}

	/** The places scanned so far in column (x, z), or null where it hasn't been scanned (or isn't loaded). */
	private IntArrayList columnAt(int x, int z) {
		Tile tile = tile(x, z, false);
		return tile == null ? null : tile.column[(z & 15) << 4 | x & 15];
	}

	private void scanRange(int x, int z, int lo, int hi, IntArrayList column) {
		for (int y = lo; y <= hi; y++) {
			double h = scanner.standHeight(x, y, z);
			if (Double.isNaN(h) || !scanner.fits(x, z, h)) {
				continue;
			}
			boolean same = false;
			for (int j = 0; j < column.size(); j++) {
				if (Math.abs(floor[column.getInt(j)] - h) <= 0.01) {
					same = true;
					break;
				}
			}
			if (!same) {
				add(x, y, z, h, column);
			}
		}
	}

	private void add(int x, int y, int z, double h, IntArrayList column) {
		if (count == nodeX.length) {
			int size = Math.max(1024, count * 2);
			nodeX = Arrays.copyOf(nodeX, size);
			nodeZ = Arrays.copyOf(nodeZ, size);
			floor = Arrays.copyOf(floor, size);
			water = Arrays.copyOf(water, size);
			climbable = Arrays.copyOf(climbable, size);
			nearHazard = Arrays.copyOf(nearHazard, size);
			confine = Arrays.copyOf(confine, size);
			int from = g.length;
			g = Arrays.copyOf(g, size);
			Arrays.fill(g, from, size, UNREACHED);
			next = Arrays.copyOf(next, size);
			Arrays.fill(next, from, size, -1);
			kind = Arrays.copyOf(kind, size);
			closed = Arrays.copyOf(closed, size);
			edge = Arrays.copyOf(edge, size);
			Arrays.fill(edge, from, size, (byte) -1);
			gap = Arrays.copyOf(gap, size);
			Arrays.fill(gap, from, size, (byte) -1);
			near = Arrays.copyOf(near, size);
			Arrays.fill(near, from, size, (byte) -1);
			landingNear = Arrays.copyOf(landingNear, size);
			Arrays.fill(landingNear, from, size, (byte) -1);
			hOf = Arrays.copyOf(hOf, size);
			Arrays.fill(hOf, from, size, Double.NaN);
			pendG = Arrays.copyOf(pendG, size);
			Arrays.fill(pendG, from, size, NO_PENDING);
			closeSeq = Arrays.copyOf(closeSeq, size);
			pullSeq = Arrays.copyOf(pullSeq, size);
		}
		int n = count++;
		WorldScanner.Cell here = scanner.cell(x, y, z);
		nodeX[n] = x;
		nodeZ[n] = z;
		floor[n] = h;
		water[n] = here.water();
		climbable[n] = here.climbable();
		nearHazard[n] = scanner.hazardNear(x, y, z);
		confine[n] = GuidanceField.QUALITY_COSTS ? scanner.hemmedIn(x, z, h) : 0.0F;
		// Each column's places in rising order.
		int at = column.size();
		while (at > 0 && floor[column.getInt(at - 1)] > h) {
			at--;
		}
		column.add(at, n);
		tile(x, z, true).open[(z & 15) << 4 | x & 15]++;
	}

	/**
	 * Whether the line of a jump from m to the column (dx, dz) away passes a column with no floor at m's level (a gap, a drop,
	 * a wall, a fence): something a long jump from further back than the take-off ring can be for. Over unbroken ground a
	 * walk is as fast with the God Potion. The lab's pens found the ring too tight once jumps reached as far as the route
	 * search's (EDGE_REACH). cachedOnly reads only columns already scanned (an unscanned one counts as a break).
	 */
	private boolean crossesBreak(int m, int dx, int dz, boolean cachedOnly) {
		double across = Math.hypot(dx, dz), ux = dx / across, uz = dz / across;
		double fromX = nodeX[m] + 0.5, fromZ = nodeZ[m] + 0.5;
		int lastX = nodeX[m], lastZ = nodeZ[m];
		for (double a = 0.5; a < across - 0.5; a += 0.5) {
			int cx = Mth.floor(fromX + ux * a), cz = Mth.floor(fromZ + uz * a);
			if (cx == lastX && cz == lastZ || cx == nodeX[m] + dx && cz == nodeZ[m] + dz) {
				continue;
			}
			lastX = cx;
			lastZ = cz;
			boolean level;
			if (cachedOnly) {
				IntArrayList column = columnAt(cx, cz);
				level = column != null;
				for (int j = 0; column != null && j < column.size(); j++) {
					level = Math.abs(floor[column.getInt(j)] - floor[m]) <= 0.6;
					if (level) {
						break;
					}
				}
			} else {
				level = levelNode(cx, cz, floor[m]) >= 0;
			}
			if (level) {
				continue;
			}
			// A gap or drop (open at body height), or something low enough to jump onto; not a wall no jump clears.
			int fy = Mth.floor(floor[m] + 1.0E-3);
			if (scanner.cell(cx, fy, cz).empty() && scanner.cell(cx, fy + 1, cz).empty() || !cachedOnly && lowObstacle(m, cx, cz)) {
				return true;
			}
		}
		return false;
	}

	@Override
	int levelNode(int x, int z, double level) {
		int y = Mth.floor(level);
		IntArrayList column = scan(x, z, y - 1, y + 1);
		if (column == null) {
			return -1;
		}
		for (int j = 0; j < column.size(); j++) {
			int m = column.getInt(j);
			if (Math.abs(floor[m] - level) <= 0.6) {
				return m;
			}
		}
		return -1;
	}

	/** Whether a column round n has no floor the player could walk to on n's level (a drop, a wall, a gap). */
	// For CompetingRoutes: the explored graph read forward, from the player toward the destination.

	int placeCount() {
		return count;
	}

	boolean isClosed(int n) {
		return closed[n];
	}

	float ticksAt(int n) {
		return g[n];
	}

	int nextOf(int n) {
		return next[n];
	}

	byte kindOf(int n) {
		return kind[n];
	}

	int placeFor(Vec3 p) {
		return placeAt(p);
	}

	/** Whether column (x, z) has a place to stand within 1.25 of level, not beside a hazard: ground a player can walk over. */
	boolean walkableNear(int x, int z, double level) {
		int y = Mth.floor(level);
		IntArrayList column = scan(x, z, y - 2, y + 2);
		if (column == null) {
			return false;
		}
		for (int j = 0; j < column.size(); j++) {
			int m = column.getInt(j);
			if (Math.abs(floor[m] - level) <= 1.25 && !nearHazard[m] && !water[m]) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Every move m -> n to a closed place n, with its ticks (as the backward search prices it, the time beside a hazard
	 * included) and kind, added to the lists. The same moves expand() tries, read from m's side: short moves to columns
	 * within two, long jumps only from take-offs near a gap (or up onto something) to landings at an edge, near a gap or
	 * in water. Only columns already scanned are looked at.
	 */
	void successors(int m, IntArrayList to, it.unimi.dsi.fastutil.floats.FloatArrayList ticks, it.unimi.dsi.fastutil.bytes.ByteArrayList kinds) {
		int x = nodeX[m], z = nodeZ[m];
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				IntArrayList column = columnAt(x + dx, z + dz);
				if (column == null) {
					continue;
				}
				for (int j = 0; j < column.size(); j++) {
					int n = column.getInt(j);
					if (n == m || !closed[n]) {
						continue;
					}
					double cost = link(m, n);
					if (!Double.isNaN(cost)) {
						to.add(n);
						ticks.add((float) (cost + hazardTicks(n)));
						kinds.add(lastKind);
					}
				}
			}
		}
		if (!LONG_JUMPS || water[m] || climbable[m]) {
			return;
		}
		double longest = reachFor(-maxFall);
		for (int dx = -JUMP_REACH; dx <= JUMP_REACH; dx++) {
			for (int dz = -JUMP_REACH; dz <= JUMP_REACH; dz++) {
				if (Math.max(Math.abs(dx), Math.abs(dz)) <= 2 || dx * dx + dz * dz > JUMP_REACH * JUMP_REACH) {
					continue;
				}
				double across = Math.sqrt(dx * dx + dz * dz);
				double need = GuidanceField.reachNeeded(dx, dz, across, profile.width);
				if (need > longest) {
					continue;
				}
				IntArrayList column = columnAt(x + dx, z + dz);
				if (column == null) {
					continue;
				}
				for (int j = 0; j < column.size(); j++) {
					int n = column.getInt(j);
					if (!closed[n]) {
						continue;
					}
					double rise = floor[n] - floor[m];
					if (rise > apex || -rise > maxFall + 0.01 || need > reachFor(rise)
						|| GuidanceField.JUMP_RULES && profile.jumpApex() - rise > jumpFall() + 0.01 && !water[n]) {
						continue;
					}
					if (!hopsPay && !water[n] && !isEdge(n) && !nearGap(n, LANDING_RING, landingNear)) {
						continue;
					}
					if (!hopsPay && rise <= profile.stepHeight && !nearGap(m, TAKEOFF_RING, near) && !crossesBreak(m, dx, dz, true)) {
						continue;
					}
					double cost = jump(m, n, dx, dz, rise, across);
					if (!Double.isNaN(cost)) {
						to.add(n);
						ticks.add((float) (cost + hazardTicks(n)));
						kinds.add(GuidanceField.JUMP);
					}
				}
			}
		}
	}

	private boolean isEdge(int n) {
		if (edge[n] >= 0) {
			return edge[n] == 1;
		}
		boolean is = false;
		int y = Mth.floor(floor[n]);
		for (int dx = -1; dx <= 1 && !is; dx++) {
			for (int dz = -1; dz <= 1 && !is; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				IntArrayList column = scan(nodeX[n] + dx, nodeZ[n] + dz, y - 1, y + 1);
				boolean level = false;
				if (column != null) {
					for (int j = 0; j < column.size(); j++) {
						if (Math.abs(floor[column.getInt(j)] - floor[n]) <= profile.stepHeight + 0.01) {
							level = true;
							break;
						}
					}
				}
				is = !level;
			}
		}
		edge[n] = (byte) (is ? 1 : 0);
		return is;
	}

	/**
	 * Whether a column beside n is open at n's level with no floor on it: a gap or a drop (a wall is not one). Only from
	 * near these does a jump longer than two columns get anywhere walking wouldn't.
	 */
	/**
	 * Whether column (x, z), blocked at n's body height, has a top a jump from n gets onto (higher than a step, no higher than
	 * the apex less its margin) and nothing at n's level: an obstacle to jump over.
	 */
	private boolean lowObstacle(int n, int x, int z) {
		IntArrayList column = scan(x, z, Mth.floor(floor[n]) - 1, Mth.floor(floor[n] + apex) + 1);
		if (column == null) {
			return false;
		}
		boolean top = false;
		for (int j = 0; j < column.size(); j++) {
			double rise = floor[column.getInt(j)] - floor[n];
			if (Math.abs(rise) <= profile.stepHeight + 0.01) {
				return false;
			}
			top |= rise > profile.stepHeight && rise <= apex;
		}
		return top;
	}

	private boolean gapEdge(int n) {
		if (gap[n] >= 0) {
			return gap[n] == 1;
		}
		boolean is = false;
		int y = Mth.floor(floor[n]);
		for (int dx = -1; dx <= 1 && !is; dx++) {
			for (int dz = -1; dz <= 1 && !is; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				int x = nodeX[n] + dx, z = nodeZ[n] + dz;
				IntArrayList column = scan(x, z, y - 1, y + 1);
				// Open at body height (air, water or lava: nothing to bump into), else it is a wall, not a gap.
				int fy = Mth.floor(floor[n] + 1.0E-3);
				if (column == null) {
					continue;
				}
				if (!scanner.cell(x, fy, z).empty() || !scanner.cell(x, fy + 1, z).empty()) {
					// A wall low enough to jump onto is something to jump over too (a fence, a low wall, a step of a staircase).
					is = HOPS && lowObstacle(n, x, z);
					continue;
				}
				boolean level = false;
				for (int j = 0; j < column.size(); j++) {
					int m = column.getInt(j);
					// A shore counts as a gap, from either side: swimming is slower than flying over the water.
					if (Math.abs(floor[m] - floor[n]) <= profile.stepHeight + 0.01 && water[n] == water[m]) {
						level = true;
						break;
					}
				}
				is = !level;
			}
		}
		gap[n] = (byte) (is ? 1 : 0);
		return is;
	}

	/**
	 * Whether n is within TAKEOFF_RING columns of a gap or drop on its own level: where long jumps take off and land. Not
	 * only the edge itself: the best take-off is often a block back (out of a hazard's margin, or for the run-up), and the
	 * best landing a block or two past the far edge.
	 */
	private boolean nearGap(int n, int ring, byte[] cache) {
		if (cache[n] >= 0) {
			return cache[n] == 1;
		}
		boolean is = gapEdge(n);
		for (int dx = -ring; dx <= ring && !is; dx++) {
			for (int dz = -ring; dz <= ring && !is; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				int m = levelNode(nodeX[n] + dx, nodeZ[n] + dz, floor[n]);
				is = m >= 0 && gapEdge(m);
			}
		}
		cache[n] = (byte) (is ? 1 : 0);
		return is;
	}

	/** Within a column and a fall of p, below it: the place a player there is over. */
	private boolean near(int n, Vec3 p) {
		return nodeX[n] == Mth.floor(p.x) && nodeZ[n] == Mth.floor(p.z) && floor[n] <= p.y + 0.6 && p.y - floor[n] <= maxFall + 0.6;
	}

	/** Half the body's width, a hair less: the columns a player's feet can stand in are those within this of their centre. */
	static final double BODY_EDGE = 0.2999;

	/**
	 * The place a player at p stands on (within 0.6 of the feet) or is over (within a safe fall). Q6 (F024): where the column
	 * under their centre has neither (the centre over a drop deeper than a safe fall, the feet still on a ledge beside, as on
	 * the mushroom cap's edge at Galatea's lake dock), the floor at their feet in another column their body is over is
	 * theirs. The explorer looked only under the centre, found nothing, and explored on for the player until its budget ran
	 * out, while the block search (resolveStart, which checks every column the body touches) found a way. Where the centre
	 * column has a place, it is the answer as before.
	 */
	private int placeAt(Vec3 p) {
		int n = placeInColumn(p, Mth.floor(p.x), Mth.floor(p.z));
		if (n >= 0) {
			return n;
		}
		int best = -1;
		double bestD = Double.POSITIVE_INFINITY;
		for (double ox : new double[] {-BODY_EDGE, BODY_EDGE}) {
			for (double oz : new double[] {-BODY_EDGE, BODY_EDGE}) {
				int x = Mth.floor(p.x + ox), z = Mth.floor(p.z + oz);
				if (x == Mth.floor(p.x) && z == Mth.floor(p.z)) {
					continue;
				}
				int m = placeInColumn(p, x, z);
				if (m >= 0 && p.y - floor[m] <= 0.6 && floor[m] <= p.y + 0.6) {
					double d = Math.hypot(x + 0.5 - p.x, z + 0.5 - p.z);
					if (d < bestD) {
						bestD = d;
						best = m;
					}
				}
			}
		}
		return best;
	}

	/** placeAt's search of one column: the floor at the feet or the highest within a safe fall below, else a floor just over the feet. */
	private int placeInColumn(Vec3 p, int x, int z) {
		int y = Mth.floor(p.y);
		IntArrayList column = scan(x, z, y - Mth.ceil(maxFall) - 1, y + 1);
		if (column == null) {
			return -1;
		}
		int best = -1;
		for (int j = 0; j < column.size(); j++) {
			int m = column.getInt(j);
			if (floor[m] <= p.y + 0.6) {
				best = m;
			}
		}
		if (best >= 0 && p.y - floor[best] <= maxFall + 0.6) {
			return best;
		}
		// Sunk up to a block into the ground (a block placed on the player, a stale position): the floor just over the feet.
		for (int j = 0; j < column.size(); j++) {
			int m = column.getInt(j);
			if (floor[m] > p.y + 0.6 && floor[m] <= p.y + 1.1) {
				return m;
			}
		}
		return -1;
	}

	/** The places within a block across and a block up or down of the destination; else the nearest within two columns. */
	private IntArrayList goalNodes() {
		IntArrayList goals = new IntArrayList();
		int gx = Mth.floor(goal.x), gy = Mth.floor(goal.y), gz = Mth.floor(goal.z);
		int best = -1;
		double bestDistance = 9.0;
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				IntArrayList column = scan(gx + dx, gz + dz, gy - 3, gy + 3);
				if (column == null) {
					continue;
				}
				for (int j = 0; j < column.size(); j++) {
					int n = column.getInt(j);
					double across = Math.hypot(nodeX[n] + 0.5 - goal.x, nodeZ[n] + 0.5 - goal.z);
					double up = Math.abs(floor[n] - goal.y);
					if (across <= 1.0 && up <= 1.0) {
						goals.add(n);
					}
					double d = across * across + up * up;
					if (d < bestDistance) {
						bestDistance = d;
						best = n;
					}
				}
			}
		}
		if (goals.isEmpty() && best >= 0) {
			goals.add(best);
		}
		return goals;
	}

	/**
	 * The field as it stands: every place found, with its ticks where the search reached it (exact where closed, the best
	 * found so far where still open), laid out as GuidanceField reads them. A snapshot: exploring on doesn't change it.
	 */
	public GuidanceField field() {
		long began = System.nanoTime();
		GuidanceField.Builder b = new GuidanceField.Builder(scanner, profile, maxFall);
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (int n = 0; n < count; n++) {
			minX = Math.min(minX, nodeX[n]);
			maxX = Math.max(maxX, nodeX[n]);
			minZ = Math.min(minZ, nodeZ[n]);
			maxZ = Math.max(maxZ, nodeZ[n]);
		}
		if (count == 0) {
			minX = maxX = Mth.floor(goal.x);
			minZ = maxZ = Mth.floor(goal.z);
		}
		b.x0 = minX;
		b.z0 = minZ;
		b.nx = maxX - minX + 1;
		b.nz = maxZ - minZ + 1;
		b.minY = minY;
		b.maxY = maxY;
		int columnsTotal = b.nx * b.nz;
		int[] perColumn = new int[columnsTotal + 1];
		for (int n = 0; n < count; n++) {
			perColumn[(nodeX[n] - minX) * b.nz + (nodeZ[n] - minZ) + 1]++;
		}
		for (int c = 0; c < columnsTotal; c++) {
			perColumn[c + 1] += perColumn[c];
		}
		b.columnStart = perColumn.clone();
		// Each column's places go in rising order, as the column lists have them.
		int[] newIndex = new int[count];
		int[] fill = Arrays.copyOf(perColumn, columnsTotal);
		for (Tile tile : tiles.values()) {
			for (IntArrayList column : tile.column) {
				for (int j = 0; column != null && j < column.size(); j++) {
					int n = column.getInt(j);
					int c = (nodeX[n] - minX) * b.nz + (nodeZ[n] - minZ);
					newIndex[n] = fill[c]++;
				}
			}
		}
		b.count = count;
		b.nodeX = new int[count];
		b.nodeZ = new int[count];
		b.floor = new double[count];
		b.water = new boolean[count];
		b.climbable = new boolean[count];
		b.nearHazard = new boolean[count];
		b.confine = new float[count];
		b.ticks = new float[count];
		b.next = new int[count];
		b.kind = new byte[count];
		b.width = new float[count];
		for (int n = 0; n < count; n++) {
			int k = newIndex[n];
			b.nodeX[k] = nodeX[n];
			b.nodeZ[k] = nodeZ[n];
			b.floor[k] = floor[n];
			b.water[k] = water[n];
			b.climbable[k] = climbable[n];
			b.nearHazard[k] = nearHazard[n];
			b.confine[k] = confine[n];
			b.ticks[k] = g[n];
			b.next[k] = next[n] < 0 ? -1 : newIndex[next[n]];
			b.kind[k] = kind[n];
		}
		b.goal = goal;
		b.longLinks = longLinks;
		b.widths();
		return GuidanceField.of(b, millis + (System.nanoTime() - began) / 1.0E6);
	}

	/**
	 * The reached place nearest p across, as "x y z ticks", or "none": where a search that never got to p stopped, for
	 * finding the move the model lacks.
	 */
	public String nearestReached(Vec3 p) {
		int best = -1;
		double bestDistance = Double.POSITIVE_INFINITY;
		for (int n = 0; n < count; n++) {
			if (g[n] == UNREACHED) {
				continue;
			}
			double d = Math.hypot(nodeX[n] + 0.5 - p.x, nodeZ[n] + 0.5 - p.z);
			if (d < bestDistance) {
				bestDistance = d;
				best = n;
			}
		}
		return best < 0 ? "none" : String.format(java.util.Locale.ROOT, "%d %.2f %d (%.1f ticks, %.1f across from the place)", nodeX[best], floor[best], nodeZ[best], g[best], bestDistance);
	}

	/**
	 * For a search that never got to p: from the reached place nearest p, why each of the unreached places nearer p within
	 * a jump isn't linked to it (up to five, nearest p first). The lab's tool for telling a missing move from a missing way.
	 */
	public String whyStopped(Vec3 p) {
		int n = -1;
		double nearest = Double.POSITIVE_INFINITY;
		for (int k = 0; k < count; k++) {
			double d = distance3(k, p);
			if (g[k] != UNREACHED && d < nearest) {
				nearest = d;
				n = k;
			}
		}
		if (n < 0) {
			return "nothing reached";
		}
		final int landing = n;
		IntArrayList candidates = new IntArrayList();
		for (int k = 0; k < count; k++) {
			double d = distance3(k, p);
			if (g[k] == UNREACHED && d < nearest && Math.hypot(nodeX[k] - nodeX[n], nodeZ[k] - nodeZ[n]) <= JUMP_REACH) {
				candidates.add(k);
			}
		}
		candidates.sort((a, b) -> Double.compare(Math.hypot(nodeX[a] - nodeX[landing], nodeZ[a] - nodeZ[landing]), Math.hypot(nodeX[b] - nodeX[landing], nodeZ[b] - nodeZ[landing])));
		StringBuilder b = new StringBuilder(String.format(java.util.Locale.ROOT, "from %d %.2f %d:", nodeX[n], floor[n], nodeZ[n]));
		for (int j = 0; j < Math.min(5, candidates.size()); j++) {
			int m = candidates.getInt(j);
			b.append(String.format(java.util.Locale.ROOT, "%n    %d %.2f %d -> %s", nodeX[m], floor[m], nodeZ[m], explainJump(m, n)));
		}
		return candidates.isEmpty() ? b.append(" no unreached place within a jump").toString() : b.toString();
	}

	private double distance3(int k, Vec3 p) {
		return Math.sqrt(Math.pow(nodeX[k] + 0.5 - p.x, 2) + Math.pow(nodeZ[k] + 0.5 - p.z, 2) + Math.pow(floor[k] - p.y, 2));
	}

	/** One line for logs: the outcome and what it cost. */
	public String summary() {
		return String.format(java.util.Locale.ROOT, "explore %s: %d closed of %d places, %d columns, %d long jumps, %.0f ms, target %.1f ticks, bound %.1f",
			outcome, closedCount, count, scannedColumns, longLinks, millis, targetTicks(), bound);
	}

	private static double envDouble(String name, double fallback) {
		String value = System.getenv(name);
		if (value == null) {
			return fallback;
		}
		try {
			return Double.parseDouble(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	/** P7: rises within this of the apex, and jumps needing within RISKY_REACH of the most they can reach, are flown first. */
	static final double RISKY_RISE = envDouble("PATHWALKER_FIELD_RISKY_RISE", 1.25);
	static final double RISKY_REACH = envDouble("PATHWALKER_FIELD_RISKY_REACH", 0.75);
	private FlightCheck flight;
	private Long2ByteOpenHashMap flown;
	private int riskyFlown;

	/** P7: risky long jumps are flown before they are taken (results cached in flown, shared across explorers). */
	public void useFlightCheck(FlightCheck flight, Long2ByteOpenHashMap flown) {
		this.flight = flight;
		this.flown = flown;
	}

	/** Risky jumps flown while exploring (not counting cached ones). */
	public int riskyFlown() {
		return riskyFlown;
	}

	private boolean flies(int m, int n) {
		long key = linkKey(m, n);
		byte result = flown.get(key);
		if (result == 0) {
			Vec3 a = new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5), b = new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5);
			result = flight.jump(a, b).flyable() ? (byte) 1 : (byte) 2;
			flown.put(key, result);
			riskyFlown++;
		}
		return result == 1;
	}

	/** Jump links not to take (shared across a trip's explorers): set before the first explore. */
	/** exp/quality: ticks to add at these places (block keys at feet height), where a way failed this trip. Set before exploring. */
	public void avoid(it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap places) {
		this.avoided = places == null || places.isEmpty() ? null : places;
	}

	public void banJumps(LongOpenHashSet bans) {
		this.bannedJumps = bans;
	}

	/** The jump link from the place standing at a to the place at b (column centres at floor height), as a key. */
	public static long linkKey(Vec3 a, Vec3 b) {
		return linkKey(Mth.floor(a.x), a.y, Mth.floor(a.z), Mth.floor(b.x), b.y, Mth.floor(b.z));
	}

	private long linkKey(int m, int n) {
		return linkKey(nodeX[m], floor[m], nodeZ[m], nodeX[n], floor[n], nodeZ[n]);
	}

	private static long linkKey(int ax, double ay, int az, int bx, double by, int bz) {
		return place(ax, ay, az) * 0x9E3779B97F4A7C15L + Long.rotateLeft(place(bx, by, bz), 29);
	}

	private static long place(int x, double y, int z) {
		return ((long) (x & 0x1FFFFF) << 43) | ((long) (z & 0x1FFFFF) << 22) | (Math.round(y * 16.0) & 0x3FFFFFL);
	}

	/**
	 * P7: flies every jump on the way from target (the explorer's own links, place to place) with the flight check, and adds
	 * those no approach lands to bans. Returns how many it added: 0 is a way whose every jump flies. flown caches the
	 * results (1 flies, 2 doesn't) across calls and explorers.
	 */
	public int verifyWay(Vec3 target, FlightCheck flight, LongOpenHashSet bans, Long2ByteOpenHashMap flown) {
		int n = placeAt(target);
		int added = 0, guard = 0;
		while (n >= 0 && next[n] >= 0 && guard++ < 100_000) {
			int m = next[n];
			if (kind[n] == GuidanceField.JUMP) {
				long key = linkKey(n, m);
				byte result = flown.get(key);
				if (result == 0) {
					Vec3 a = new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5), b = new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5);
					result = flight.jump(a, b).flyable() ? (byte) 1 : (byte) 2;
					flown.put(key, result);
					flightsChecked++;
				}
				if (result == 2 && bans.add(key)) {
					added++;
					if (DEBUG_BANS) {
						Vec3 a = new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5), b = new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5);
						System.out.printf(java.util.Locale.ROOT, "    banned: %d %.2f %d -> %d %.2f %d (across %.2f, rise %+.2f, run-up %d, %.0f ticks from the goal): %s; model: %s%n", nodeX[n], floor[n], nodeZ[n], nodeX[m], floor[m], nodeZ[m], Math.hypot(nodeX[m] - nodeX[n], nodeZ[m] - nodeZ[n]), floor[m] - floor[n], runUp(n, nodeX[m] - nodeX[n], nodeZ[m] - nodeZ[n]), g[n], flight.jump(a, b).summary(), explainJump(n, m));
					}
					if (SUSPECT) {
						suspect(new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5), flight, flown);
					}
				}
			}
			n = m;
		}
		if (added > 0 && SUSPECT && SUSPECT_SWEEP) {
			// Q7: every jump the search already has into a suspect place is flown now, and banned with the rest. New jumps into
			// one are flown before they are taken (relax), but the take-offs that had theirs before the landing was suspect kept
			// them: the repaired way took the next of them, verifying banned it, and so on a round each (q6-tours, Dwarven King
			// to Forge: 13 take-offs onto one ledge under a roof, 12 rounds, and the trip left to the block search).
			for (int p = 0; p < count; p++) {
				int q = next[p];
				if (q < 0 || kind[p] != GuidanceField.JUMP || g[p] == UNREACHED || !suspects.contains(place(nodeX[q], floor[q], nodeZ[q]))) {
					continue;
				}
				long key = linkKey(p, q);
				if (!bans.contains(key) && !fliesChecked(p, q) && bans.add(key)) {
					added++;
					swept++;
				}
			}
		}
		return added;
	}

	/** PATHWALKER_FIELD_SUSPECT_SWEEP=0: jumps already linked into a suspect place are left for verifying to find. */
	static final boolean SUSPECT_SWEEP = !"0".equals(System.getenv("PATHWALKER_FIELD_SUSPECT_SWEEP"));
	private int swept;

	/** Jumps banned by the sweep of links into suspect places. */
	public int swept() {
		return swept;
	}

	private int flightsChecked;
	/** -Dpw.bans=1 (the bench): each jump the flight check bans is printed, with why. */
	private static final boolean DEBUG_BANS = System.getProperty("pw.bans") != null;

	/** Jumps the flight check flew for verifyWay (not counting cached ones). */
	public int flightsChecked() {
		return flightsChecked;
	}

	/** Whether verified flies risky jumps while exploring (PATHWALKER_FIELD_RISKY=1; off by default: dev split 61 s to 233 s, 82 budget misses). */
	static final boolean RISKY_FIRST = "1".equals(System.getenv("PATHWALKER_FIELD_RISKY"));

	/** What verified gives: the last explorer, its outcome, how many rounds of bans it took, and the jumps banned. */
	public record Verified(FieldExplorer explorer, Outcome outcome, int rounds, int banned, int flown, double millis) {
	}

	/**
	 * P7: explores from target with make's explorer; while the way it finds has jumps the flight check can't fly, bans them
	 * and explores again with a fresh explorer (the old one's ticks were built on those links), up to rounds times.
	 */
	public static Verified verified(java.util.function.Supplier<FieldExplorer> make, Vec3 target, FlightCheck flight, LongOpenHashSet bans,
		Long2ByteOpenHashMap flown, int rounds) {
		long began = System.nanoTime();
		FieldExplorer ex = make.get();
		ex.banJumps(bans);
		if (RISKY_FIRST) {
			ex.useFlightCheck(flight, flown);
		}
		Outcome outcome = ex.explore(target);
		int round = 0, banned = 0, checked = 0;
		while (outcome == Outcome.REACHED && round < rounds) {
			int added = ex.verifyWay(target, flight, bans, flown);
			checked += ex.flightsChecked() + ex.riskyFlown();
			if (added == 0) {
				break;
			}
			banned += added;
			round++;
			ex = make.get();
			ex.banJumps(bans);
			if (RISKY_FIRST) {
				ex.useFlightCheck(flight, flown);
			}
			outcome = ex.explore(target);
		}
		return new Verified(ex, outcome, round, banned, checked, (System.nanoTime() - began) / 1.0E6);
	}

	// ---- exp/adaptive: incremental repair after bans ----

	/** Banned links relax() refused: ways the search would have taken but for a ban. */
	private final LongOpenHashSet refused = new LongOpenHashSet();
	private int repairs, invalidated, reopened;

	/** The banned links the search has refused so far (the ways that needed them). */
	public LongSet refusedBans() {
		return refused;
	}

	/** Repairs made, places that lost their ticks in them, and closed places opened again to reach those. */
	public int repairs() {
		return repairs;
	}

	public int invalidated() {
		return invalidated;
	}

	public int reopened() {
		return reopened;
	}

	/**
	 * Bans links and takes back what the search learned through them, without starting over. A ban can only make ways longer,
	 * so a place whose way doesn't go through a banned link keeps its ticks, and they stay exact (A* closes a place at its
	 * best). The places whose way does (the link's take-off, and every place whose way runs through it) lose their ticks.
	 * The places beside them that kept theirs (within a short move, or a jump for the places a jump may land on) are opened
	 * again, so the search goes on from there as it would have. What is kept: the scanned columns, the edge and gap caches,
	 * and the whole destination side. Returns how many places lost their ticks (0: no way went through the links).
	 */
	public int repair(LongSet links) {
		if (bannedJumps == null) {
			bannedJumps = new LongOpenHashSet();
		}
		bannedJumps.addAll(links);
		if (!goalSeeded || count == 0) {
			return 0;
		}
		IntArrayList seeds = new IntArrayList();
		for (int p = 0; p < count; p++) {
			if (next[p] >= 0 && kind[p] == GuidanceField.JUMP && g[p] != UNREACHED && bannedJumps.contains(linkKey(p, next[p]))) {
				seeds.add(p);
			}
		}
		return takeBack(seeds);
	}

	/**
	 * exp/quality: places to avoid added to a field already explored, without starting over (as repair does for banned
	 * jumps; a new explorer took 3 s on galatea-long-06, and the walker stood that long): coming to an avoided place costs
	 * more (hazardTicks), so the places whose next is one of the added places, and every place whose way runs through them,
	 * lose their ticks, the places beside them are opened again, and explore goes on from there. places: every place to
	 * avoid and its ticks; added: the places whose ticks went up since the explorer last had the map. Returns how many
	 * places lost their ticks.
	 */
	public int avoidMore(it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap places, LongSet added) {
		avoid(places);
		if (!goalSeeded || count == 0 || added.isEmpty()) {
			return 0;
		}
		IntArrayList seeds = new IntArrayList();
		for (int p = 0; p < count; p++) {
			int q = next[p];
			if (q >= 0 && g[p] != UNREACHED && added.contains(net.minecraft.core.BlockPos.asLong(nodeX[q], Mth.floor(floor[q] + 0.01), nodeZ[q]))) {
				seeds.add(p);
			}
		}
		return takeBack(seeds);
	}

	/** The seeds and every place whose way runs through one lose their ticks; the places beside them are opened again. */
	private int takeBack(IntArrayList seeds) {
		if (seeds.isEmpty()) {
			return 0;
		}
		// Every place's children: the places whose next is it.
		int[] head = new int[count];
		Arrays.fill(head, -1);
		int[] sibling = new int[count];
		for (int p = 0; p < count; p++) {
			int q = next[p];
			if (q >= 0 && g[p] != UNREACHED) {
				sibling[p] = head[q];
				head[q] = p;
			}
		}
		boolean[] dead = new boolean[count];
		IntArrayList stack = new IntArrayList();
		for (int i = 0; i < seeds.size(); i++) {
			int p = seeds.getInt(i);
			if (!dead[p]) {
				dead[p] = true;
				stack.add(p);
			}
		}
		int lost = 0;
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		while (!stack.isEmpty()) {
			int p = stack.popInt();
			lost++;
			minX = Math.min(minX, nodeX[p]);
			maxX = Math.max(maxX, nodeX[p]);
			minZ = Math.min(minZ, nodeZ[p]);
			maxZ = Math.max(maxZ, nodeZ[p]);
			for (int c = head[p]; c >= 0; c = sibling[c]) {
				if (!dead[c]) {
					dead[c] = true;
					stack.add(c);
				}
			}
		}
		for (int p = 0; p < count; p++) {
			if (dead[p]) {
				if (closed[p]) {
					closed[p] = false;
					closedCount--;
					columnReopened(p);
				}
				g[p] = UNREACHED;
				next[p] = -1;
				kind[p] = 0;
				// Q7: its jumps are looked at afresh (the landings in reach of it are opened again below, and note them again).
				pendG[p] = NO_PENDING;
				pullSeq[p] = 0;
			}
		}
		// Where the dead places stand, as a summed-area table over their box and a jump's reach round it.
		int x0 = minX - JUMP_REACH, z0 = minZ - JUMP_REACH;
		int w = maxX - minX + 2 * JUMP_REACH + 1, d = maxZ - minZ + 2 * JUMP_REACH + 1;
		int[] sat = new int[(w + 1) * (d + 1)];
		boolean[] column = new boolean[w * d];
		for (int p = 0; p < count; p++) {
			if (dead[p]) {
				column[(nodeX[p] - x0) + (nodeZ[p] - z0) * w] = true;
			}
		}
		for (int j = 0; j < d; j++) {
			int row = 0;
			for (int i = 0; i < w; i++) {
				row += column[i + j * w] ? 1 : 0;
				sat[(i + 1) + (j + 1) * (w + 1)] = sat[(i + 1) + j * (w + 1)] + row;
			}
		}
		LongHeapPriorityQueue again = new LongHeapPriorityQueue(Math.max(16, open.size()));
		for (int q = 0; q < count; q++) {
			if (dead[q] || g[q] == UNREACHED) {
				continue;
			}
			if (!closed[q]) {
				again.enqueue(key((float) (g[q] + h(q)), q));
				continue;
			}
			int x = nodeX[q], z = nodeZ[q];
			if (x < x0 || x >= x0 + w || z < z0 || z >= z0 + d) {
				continue;
			}
			boolean reaches = deadIn(sat, w, d, x - x0 - 2, z - z0 - 2, x - x0 + 2, z - z0 + 2) > 0;
			if (!reaches && LONG_JUMPS && deadIn(sat, w, d, x - x0 - JUMP_REACH, z - z0 - JUMP_REACH, x - x0 + JUMP_REACH, z - z0 + JUMP_REACH) > 0) {
				reaches = hopsPay || water[q] || isEdge(q) || nearGap(q, LANDING_RING, landingNear);
			}
			if (reaches) {
				closed[q] = false;
				closedCount--;
				columnReopened(q);
				again.enqueue(key((float) (g[q] + h(q)), q));
				reopened++;
			}
		}
		for (int p = 0; p < count; p++) {
			if (!closed[p] && pendG[p] != NO_PENDING) {
				again.enqueue(key((float) (pendG[p] + h(p)), p | PENDING));
			}
		}
		open = again;
		repairs++;
		invalidated += lost;
		return lost;
	}

	/** How many dead columns in [i0, i1] x [j0, j1] of the table's box (clipped to it). */
	private static int deadIn(int[] sat, int w, int d, int i0, int j0, int i1, int j1) {
		i0 = Math.max(0, i0);
		j0 = Math.max(0, j0);
		i1 = Math.min(w - 1, i1);
		j1 = Math.min(d - 1, j1);
		if (i0 > i1 || j0 > j1) {
			return 0;
		}
		int W = w + 1;
		return sat[(i1 + 1) + (j1 + 1) * W] - sat[i0 + (j1 + 1) * W] - sat[(i1 + 1) + j0 * W] + sat[i0 + j0 * W];
	}

	/** verifyWay, also collecting the links it banned. */
	public int verifyWay(Vec3 target, FlightCheck flight, LongOpenHashSet bans, Long2ByteOpenHashMap flown, LongSet added) {
		LongOpenHashSet before = new LongOpenHashSet(bans);
		int n = verifyWay(target, flight, bans, flown);
		if (n > 0) {
			bans.forEach((long k) -> {
				if (!before.contains(k)) {
					added.add(k);
				}
			});
		}
		return n;
	}

	/** Jump links on the way from target, take-off first: [from place index, to place index] pairs as keys. */
	public it.unimi.dsi.fastutil.longs.LongArrayList wayJumps(Vec3 target) {
		it.unimi.dsi.fastutil.longs.LongArrayList out = new it.unimi.dsi.fastutil.longs.LongArrayList();
		int n = placeAt(target), guard = 0;
		while (n >= 0 && next[n] >= 0 && guard++ < 100_000) {
			if (kind[n] == GuidanceField.JUMP) {
				out.add(linkKey(n, next[n]));
			}
			n = next[n];
		}
		return out;
	}

	/**
	 * exp/adaptive lazy validation: explores from target, then flies the jumps on the way found (only those: the search
	 * itself prices jumps with the cheap model), bans the ones no approach lands, and repairs the field in place, until the
	 * way's every jump flies or rounds run out. Flight results are cached in flown (by link) across calls. Unlike verified,
	 * the same explorer is kept: each round re-explores only what the bans took back.
	 */
	public static Verified verifyRepaired(FieldExplorer ex, Vec3 target, FlightCheck flight, LongOpenHashSet bans, Long2ByteOpenHashMap flown, int rounds) {
		return verifyRepaired(ex, target, flight, bans, flown, rounds, false);
	}

	/** verifyRepaired, each explore stopping at the first answer (exploreFirst) when first. */
	public static Verified verifyRepaired(FieldExplorer ex, Vec3 target, FlightCheck flight, LongOpenHashSet bans, Long2ByteOpenHashMap flown, int rounds, boolean first) {
		long began = System.nanoTime();
		if (ex.bannedJumps != bans) {
			ex.banJumps(bans);
		}
		Outcome outcome = first ? ex.exploreFirst(target) : ex.explore(target);
		int round = 0, banned = 0, checkedBefore = ex.flightsChecked();
		while (outcome == Outcome.REACHED) {
			LongOpenHashSet added = new LongOpenHashSet();
			int n = ex.verifyWay(target, flight, bans, flown, added);
			if (n == 0) {
				break;
			}
			banned += n;
			if (round >= VERIFY_MAX_ROUNDS || round >= rounds && (System.nanoTime() - began) / 1.0E6 > VERIFY_MS) {
				// Out of rounds with a jump on the way that can't be flown: say so rather than hand on a way known to fail.
				outcome = Outcome.BUDGET;
				break;
			}
			round++;
			ex.repair(added);
			outcome = first ? ex.exploreFirst(target) : ex.explore(target);
		}
		return new Verified(ex, outcome, round, banned, ex.flightsChecked() - checkedBefore, (System.nanoTime() - began) / 1.0E6);
	}

	private boolean firstOnly;
	/** exp/adaptive: PATHWALKER_FIELD_SUSPECT=0 stops verifyWay marking the landings it bans as suspect. */
	static final boolean SUSPECT = !"0".equals(System.getenv("PATHWALKER_FIELD_SUSPECT"));
	/** How far round a banned jump's landing the places are made suspect (PATHWALKER_FIELD_SUSPECT_RADIUS, default 2: a trap five blocks across took a round a column with 1). */
	static final int SUSPECT_RADIUS = Integer.parseInt(System.getenv().getOrDefault("PATHWALKER_FIELD_SUSPECT_RADIUS", "2"));
	/** Rounds past rounds that verifyRepaired goes on with while it has had less than this many ms (physics is never skipped: out of both, BUDGET). */
	static final double VERIFY_MS = 800.0;
	static final int VERIFY_MAX_ROUNDS = 48;

	/**
	 * exp/adaptive: explores only until the place at target is closed, and returns. Its way (and every closed place's) is
	 * final then: a later explore(target) goes on to the slack's bound from where this stopped and adds ways round it, but
	 * never changes a closed place's ticks or next. So a trip can start on the first answer and take the fuller field when
	 * it comes, with the way being walked the same in both (no stale-field switch). In the game the full explore took 1.4 to
	 * 1.5 s at each leg's start (ng4-islands: 114 s of the run standing, against 47 s for fx4).
	 */
	public Outcome exploreFirst(Vec3 target) {
		firstOnly = true;
		try {
			return explore(target);
		} finally {
			firstOnly = false;
		}
	}


	/** One move of the explorer's way: from a place to the next (column centres at floor height), its kind (GuidanceField.WALK...), its ticks. */
	public record Step(Vec3 from, Vec3 to, byte kind, double ticks) {
	}

	/** The explorer's way from the place at target to the destination, move by move (empty where it has none yet). */
	public java.util.List<Step> steps(Vec3 target) {
		java.util.List<Step> out = new java.util.ArrayList<>();
		int n = placeAt(target), guard = 0;
		if (n < 0 || !closed[n]) {
			return out;
		}
		while (next[n] >= 0 && guard++ < 100_000) {
			int m = next[n];
			out.add(new Step(new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5), new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5), kind[n], g[n] - g[m]));
			n = m;
		}
		return out;
	}

	/**
	 * The explorer's own jump a failed one was: the first jump within three moves on the explorer's way from the place under
	 * from or a place beside it, landing nearest aim (within 1.6 across and 1.1 up or down). The game's route points are the
	 * field's places, tidied a little off them; null where no jump of the explorer's is near (then from and aim are placed as
	 * they are).
	 */
	public Step jumpNear(Vec3 from, Vec3 aim) {
		Step best = null;
		double bestD = Double.POSITIVE_INFINITY;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				int n = placeAt(new Vec3(from.x + dx, from.y + 0.01, from.z + dz));
				for (int k = 0; k < 3 && n >= 0 && closed[n] && next[n] >= 0; k++) {
					int m = next[n];
					if (kind[n] == GuidanceField.JUMP) {
						double across = Math.hypot(nodeX[m] + 0.5 - aim.x, nodeZ[m] + 0.5 - aim.z), up = Math.abs(floor[m] - aim.y);
						double d = across + up + 0.3 * (Math.abs(dx) + Math.abs(dz) + k);
						if (across <= 1.6 && up <= 1.1 && d < bestD) {
							bestD = d;
							best = new Step(new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5), new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5), kind[n], g[n] - g[m]);
						}
						break;
					}
					n = m;
				}
			}
		}
		return best;
	}

	/** The place under p (its column centre at floor height), or null where there is none to stand on within a fall. */
	public Vec3 placeUnder(Vec3 p) {
		int n = placeAt(p);
		return n < 0 ? null : new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5);
	}

	/** Ticks to the destination from the place under p, NaN where the search hasn't closed it. */
	public double ticksFrom(Vec3 p) {
		int n = placeAt(p);
		return n >= 0 && closed[n] ? g[n] : Double.NaN;
	}


	// ---- exp/adaptive: suspect landings ----

	/** Places (place keys) a jump into which is flown before it is taken: round landings shown unflyable. */
	private final LongOpenHashSet suspects = new LongOpenHashSet();
	private FlightCheck suspectCheck;
	private Long2ByteOpenHashMap suspectFlown;
	private int suspectFlights, suspectRefused;

	/**
	 * A jump into the place at landing failed (the flight check, or the game): it, and the places beside it at its height
	 * (a block to each side: a jump that fails onto a ledge fails the same way a block along it), become suspect. Every jump
	 * link into a suspect place is flown before the search takes it: verifying the way afterwards found these one by one, a
	 * round each, the ban only moving the jump a block along (the multilevel +4 jumps under the pre-P7 model: 12 rounds and
	 * still not done).
	 */
	public void suspect(Vec3 landing, FlightCheck flight, Long2ByteOpenHashMap flown) {
		this.suspectCheck = flight;
		this.suspectFlown = flown;
		int x = Mth.floor(landing.x), z = Mth.floor(landing.z);
		for (int dx = -SUSPECT_RADIUS; dx <= SUSPECT_RADIUS; dx++) {
			for (int dz = -SUSPECT_RADIUS; dz <= SUSPECT_RADIUS; dz++) {
				suspects.add(place(x + dx, landing.y, z + dz));
			}
		}
	}

	/** Jumps flown because they landed on a suspect place, and how many of them the search refused. */
	public int suspectFlights() {
		return suspectFlights;
	}

	public int suspectRefused() {
		return suspectRefused;
	}

	private boolean fliesChecked(int m, int n) {
		long key = linkKey(m, n);
		byte result = suspectFlown.get(key);
		if (result == 0) {
			Vec3 a = new Vec3(nodeX[m] + 0.5, floor[m], nodeZ[m] + 0.5), b = new Vec3(nodeX[n] + 0.5, floor[n], nodeZ[n] + 0.5);
			result = suspectCheck.jump(a, b).flyable() ? (byte) 1 : (byte) 2;
			suspectFlown.put(key, result);
			suspectFlights++;
		}
		return result == 1;
	}

}
