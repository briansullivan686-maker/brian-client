package com.pathwalker.navigation;

import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/**
 * NG P5: substantially different ways to the destination, from an explored field (FieldExplorer), compared on what they
 * cost and what they ask of the player.
 *
 * The field gives every closed place its ticks to the destination (g). A search forward from the player over the same
 * moves gives every place its ticks from the player (d). The best way through a place v costs d(v) + g(v): the way from
 * the player to v (the forward search's tree) and on from v (the field's). Places whose best way through them is within
 * the stretch of the best way are candidates, cheapest first; a candidate's way is kept when it shares less than maxShare of
 * its length with the best way and with every way kept so far, and doesn't turn back on itself (a spur out and back,
 * which a way through a place off to one side can be). This is the via-node method of road routing (Abraham et al.,
 * "Alternative routes in road networks"), with the local-optimality test replaced by the turn-back test.
 *
 * Every place a way within the stretch passes has d + g within it, and so g + (straight distance ÷ top speed) within it
 * too: it is closed in the explorer when the stretch is within the explorer's slack. The forward search is bounded the
 * same way (a place with d + g over the limit leads to no candidate), so it covers the ellipse, not the field.
 */
public final class CompetingRoutes {
	/** One way, from the player to the destination. */
	public record Route(List<Vec3> points, byte[] kinds, double ticks, double stretch, double length, int jumps, int longJumps,
		double up, double down, int besideHazard, int inWater, double sharedWithBest) {
		/** One line for logs and the lab. */
		public String summary() {
			return String.format(java.util.Locale.ROOT, "%.1f ticks (x%.3f), %.1f long, %d jumps (%d long), up %.1f down %.1f, %d beside a hazard, %d in water, %.0f%% shared",
				ticks, stretch, length, jumps, longJumps, up, down, besideHazard, inWater, sharedWithBest * 100.0);
		}
	}

	/** What a search found: the best way first, then the alternatives, and what the search cost. */
	public record Result(List<Route> routes, int reached, int candidates, double millis) {}

	private static final float NONE = Float.POSITIVE_INFINITY;
	/** Places within this many blocks across (and a block up or down) of a way's place count as on that way. */
	private static final int SHARE_RADIUS = 1;
	/** A way passing within SHARE_RADIUS of a place it passed more than this many places before turns back on itself. */
	private static final int TURN_BACK_GAP = 4;
	/**
	 * Where two ways are furthest apart they must be at least this far (blocks across, or this share of the best way's length
	 * if more), with something between them a player can't walk straight across: a wall, a hazard, water, a gap, or a level
	 * apart. Two ways across the same open ground are one way.
	 */
	private static final double MIN_DEVIATION = 3.0;
	private static final double DEVIATION_SHARE = 0.05;
	/** Ways on another level than this far up or down are a level apart. */
	private static final double LEVEL_APART = 2.5;
	/** Candidates looked at (ways built and compared) at most. */
	private static final int MAX_LOOKED = 400;

	private CompetingRoutes() {
	}

	public static Result find(FieldExplorer ex, Vec3 start, int wanted, double stretch, double maxShare) {
		long began = System.nanoTime();
		int s = ex.placeFor(start);
		if (s < 0 || !ex.isClosed(s)) {
			return new Result(List.of(), 0, 0, millisSince(began));
		}
		double best = ex.ticksAt(s);
		double limit = best * (1.0 + stretch) + 1.0e-3;
		int count = ex.placeCount();
		float[] d = new float[count];
		int[] pred = new int[count];
		byte[] predKind = new byte[count];
		Arrays.fill(d, NONE);
		Arrays.fill(pred, -1);
		boolean[] done = new boolean[count];
		LongHeapPriorityQueue open = new LongHeapPriorityQueue();
		d[s] = 0.0F;
		open.enqueue(key(0.0F, s));
		IntArrayList to = new IntArrayList();
		FloatArrayList ticks = new FloatArrayList();
		ByteArrayList kinds = new ByteArrayList();
		IntArrayList reachedOrder = new IntArrayList();
		while (!open.isEmpty()) {
			long top = open.dequeueLong();
			int m = (int) top;
			if (done[m]) {
				continue;
			}
			done[m] = true;
			reachedOrder.add(m);
			to.clear();
			ticks.clear();
			kinds.clear();
			ex.successors(m, to, ticks, kinds);
			for (int i = 0; i < to.size(); i++) {
				int n = to.getInt(i);
				float t = d[m] + ticks.getFloat(i);
				if (t < d[n] && t + ex.ticksAt(n) <= limit) {
					d[n] = t;
					pred[n] = m;
					predKind[n] = kinds.getByte(i);
					open.enqueue(key(t, n));
				}
			}
		}
		List<Route> routes = new ArrayList<>();
		IntArrayList bestWay = backward(ex, s);
		if (bestWay == null) {
			return new Result(List.of(), reachedOrder.size(), 0, millisSince(began));
		}
		routes.add(route(ex, bestWay, kindsOf(ex, bestWay, -1, null, null), best, best, null));
		List<LongOpenHashSet> kept = new ArrayList<>();
		List<IntArrayList> keptWays = new ArrayList<>();
		kept.add(around(ex, bestWay));
		keptWays.add(bestWay);
		LongOpenHashSet onKept = new LongOpenHashSet(kept.get(0));
		// Places on ways already looked at and turned down: a candidate there would give much the same way again.
		LongOpenHashSet turnedDown = new LongOpenHashSet();
		double minDeviation = Math.max(MIN_DEVIATION, DEVIATION_SHARE * routes.get(0).length());
		int looked = 0;
		// Candidates, cheapest way through them first.
		IntArrayList candidates = new IntArrayList();
		for (int i = 0; i < reachedOrder.size(); i++) {
			int v = reachedOrder.getInt(i);
			if (d[v] + ex.ticksAt(v) <= limit && !onKept.contains(placeKey(ex, v))) {
				candidates.add(v);
			}
		}
		candidates.sort((a, b) -> Float.compare(d[a] + ex.ticksAt(a), d[b] + ex.ticksAt(b)));
		for (int c = 0; c < candidates.size() && routes.size() < wanted + 1; c++) {
			int v = candidates.getInt(c);
			if (onKept.contains(placeKey(ex, v)) || turnedDown.contains(placeKey(ex, v))) {
				continue;
			}
			if (++looked > MAX_LOOKED) {
				break;
			}
			IntArrayList way = new IntArrayList();
			for (int u = v; u >= 0; u = pred[u]) {
				way.add(u);
			}
			java.util.Collections.reverse(way);
			int join = way.size() - 1;
			IntArrayList on = backward(ex, v);
			if (on == null) {
				continue;
			}
			for (int i = 1; i < on.size(); i++) {
				way.add(on.getInt(i));
			}
			if (turnsBack(ex, way)) {
				turnDown(ex, way, turnedDown);
				continue;
			}
			boolean distinct = true;
			double sharedBest = 0.0;
			for (int k = 0; k < kept.size() && distinct; k++) {
				double share = shared(ex, way, kept.get(k));
				if (k == 0) {
					sharedBest = share;
				}
				distinct = share < maxShare && separated(ex, way, keptWays.get(k), minDeviation);
			}
			if (!distinct) {
				turnDown(ex, way, turnedDown);
				continue;
			}
			double t = d[v] + ex.ticksAt(v);
			routes.add(route(ex, way, kindsOf(ex, way, join, pred, predKind), t, best, sharedBest));
			LongOpenHashSet set = around(ex, way);
			kept.add(set);
			keptWays.add(way);
			onKept.addAll(set);
		}
		return new Result(routes, reachedOrder.size(), candidates.size(), millisSince(began));
	}

	/** The field's way from n to the destination, as places; null if it doesn't get there. */
	private static IntArrayList backward(FieldExplorer ex, int n) {
		IntArrayList way = new IntArrayList();
		int guard = ex.placeCount() + 1;
		for (int u = n; u >= 0 && guard-- > 0; u = ex.nextOf(u)) {
			way.add(u);
			if (ex.ticksAt(u) == 0.0F) {
				return way;
			}
		}
		return null;
	}

	/** Each move's kind along way: before join from the forward tree, after it from the field. */
	private static byte[] kindsOf(FieldExplorer ex, IntArrayList way, int join, int[] pred, byte[] predKind) {
		byte[] kinds = new byte[Math.max(0, way.size() - 1)];
		for (int i = 0; i + 1 < way.size(); i++) {
			kinds[i] = i < join ? predKind[way.getInt(i + 1)] : ex.kindOf(way.getInt(i));
		}
		return kinds;
	}

	private static Route route(FieldExplorer ex, IntArrayList way, byte[] kinds, double ticks, double best, Double sharedBest) {
		List<Vec3> points = new ArrayList<>(way.size());
		double length = 0.0, up = 0.0, down = 0.0;
		int jumps = 0, longJumps = 0, hazard = 0, wet = 0;
		for (int i = 0; i < way.size(); i++) {
			int n = way.getInt(i);
			points.add(new Vec3(ex.nodeX[n] + 0.5, ex.floor[n], ex.nodeZ[n] + 0.5));
			if (ex.nearHazard[n]) {
				hazard++;
			}
			if (ex.water[n]) {
				wet++;
			}
			if (i > 0) {
				int m = way.getInt(i - 1);
				double across = Math.hypot(ex.nodeX[n] - ex.nodeX[m], ex.nodeZ[n] - ex.nodeZ[m]);
				double rise = ex.floor[n] - ex.floor[m];
				length += Math.sqrt(across * across + rise * rise);
				up += Math.max(0.0, rise);
				down += Math.max(0.0, -rise);
				if (kinds[i - 1] == GuidanceField.JUMP) {
					jumps++;
					if (across > 2.9) {
						longJumps++;
					}
				}
			}
		}
		return new Route(points, kinds, ticks, best > 0.0 ? ticks / best : 1.0, length, jumps, longJumps, up, down, hazard, wet,
			sharedBest == null ? 1.0 : sharedBest);
	}

	private static void turnDown(FieldExplorer ex, IntArrayList way, LongOpenHashSet turnedDown) {
		for (int i = 0; i < way.size(); i++) {
			turnedDown.add(placeKey(ex, way.getInt(i)));
		}
	}

	/**
	 * Whether way and other are apart: at the place of way furthest from other (across, on its level), at least minDeviation
	 * away and with ground between that can't be walked straight across; or on a level of its own there.
	 */
	private static boolean separated(FieldExplorer ex, IntArrayList way, IntArrayList other, double minDeviation) {
		// Only places with nothing of the other way on their level within minDeviation can be the furthest: find those first by
		// the columns round them, then measure just those against the whole other way.
		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<IntArrayList> columns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
		for (int j = 0; j < other.size(); j++) {
			int b = other.getInt(j);
			columns.computeIfAbsent(((long) ex.nodeX[b] << 32) | (ex.nodeZ[b] & 0xFFFFFFFFL), k -> new IntArrayList()).add(b);
		}
		int reach = (int) Math.ceil(minDeviation);
		int far = -1, farOther = -1;
		double farthest = -1.0;
		for (int i = 0; i < way.size(); i++) {
			int a = way.getInt(i);
			boolean close = false;
			for (int dx = -reach; dx <= reach && !close; dx++) {
				for (int dz = -reach; dz <= reach && !close; dz++) {
					IntArrayList column = columns.get(((long) (ex.nodeX[a] + dx) << 32) | ((ex.nodeZ[a] + dz) & 0xFFFFFFFFL));
					if (column == null || Math.hypot(dx, dz) >= minDeviation) {
						continue;
					}
					for (int j = 0; j < column.size() && !close; j++) {
						close = Math.abs(ex.floor[a] - ex.floor[column.getInt(j)]) <= LEVEL_APART;
					}
				}
			}
			if (close) {
				continue;
			}
			double nearest = Double.POSITIVE_INFINITY;
			int nearestOther = -1;
			for (int j = 0; j < other.size(); j++) {
				int b = other.getInt(j);
				if (Math.abs(ex.floor[a] - ex.floor[b]) > LEVEL_APART) {
					continue;
				}
				double across = Math.hypot(ex.nodeX[a] - ex.nodeX[b], ex.nodeZ[a] - ex.nodeZ[b]);
				if (across < nearest) {
					nearest = across;
					nearestOther = b;
				}
			}
			if (nearestOther < 0) {
				// Nothing of the other way on this level: the ways are a level apart here.
				return true;
			}
			if (nearest > farthest) {
				farthest = nearest;
				far = a;
				farOther = nearestOther;
			}
		}
		if (far < 0 || farthest < minDeviation) {
			return false;
		}
		// Walk the straight line between the two places: any column on it with no ground at the level in between is in the way.
		double x0 = ex.nodeX[far] + 0.5, z0 = ex.nodeZ[far] + 0.5, x1 = ex.nodeX[farOther] + 0.5, z1 = ex.nodeZ[farOther] + 0.5;
		int steps = (int) Math.ceil(farthest / 0.5);
		for (int k = 1; k < steps; k++) {
			double t = (double) k / steps;
			int cx = (int) Math.floor(x0 + (x1 - x0) * t), cz = (int) Math.floor(z0 + (z1 - z0) * t);
			double level = ex.floor[far] + (ex.floor[farOther] - ex.floor[far]) * t;
			if (!ex.walkableNear(cx, cz, level)) {
				return true;
			}
		}
		return false;
	}

	/** The places within SHARE_RADIUS of the way's places, a block up or down included. */
	private static LongOpenHashSet around(FieldExplorer ex, IntArrayList way) {
		LongOpenHashSet set = new LongOpenHashSet();
		for (int i = 0; i < way.size(); i++) {
			int n = way.getInt(i);
			int y = (int) Math.floor(ex.floor[n] + 0.5);
			for (int dx = -SHARE_RADIUS; dx <= SHARE_RADIUS; dx++) {
				for (int dz = -SHARE_RADIUS; dz <= SHARE_RADIUS; dz++) {
					for (int dy = -1; dy <= 1; dy++) {
						set.add(key3(ex.nodeX[n] + dx, y + dy, ex.nodeZ[n] + dz));
					}
				}
			}
		}
		return set;
	}

	/** The share of the way's length (each move counted at its landing) that lands on a place in the set. */
	private static double shared(FieldExplorer ex, IntArrayList way, LongOpenHashSet set) {
		double total = 0.0, on = 0.0;
		for (int i = 1; i < way.size(); i++) {
			int m = way.getInt(i - 1), n = way.getInt(i);
			double step = Math.hypot(ex.nodeX[n] - ex.nodeX[m], ex.nodeZ[n] - ex.nodeZ[m]) + Math.abs(ex.floor[n] - ex.floor[m]);
			total += step;
			if (set.contains(placeKey(ex, n))) {
				on += step;
			}
		}
		return total <= 0.0 ? 1.0 : on / total;
	}

	/** Whether the way comes back within SHARE_RADIUS of a place it passed more than TURN_BACK_GAP places before. */
	private static boolean turnsBack(FieldExplorer ex, IntArrayList way) {
		Long2IntOpenHashMap last = new Long2IntOpenHashMap();
		last.defaultReturnValue(-1);
		for (int i = 0; i < way.size(); i++) {
			int n = way.getInt(i);
			int y = (int) Math.floor(ex.floor[n] + 0.5);
			for (int dx = -SHARE_RADIUS; dx <= SHARE_RADIUS; dx++) {
				for (int dz = -SHARE_RADIUS; dz <= SHARE_RADIUS; dz++) {
					int seen = last.get(key3(ex.nodeX[n] + dx, y, ex.nodeZ[n] + dz));
					if (seen >= 0 && i - seen > TURN_BACK_GAP) {
						return true;
					}
				}
			}
			long k = key3(ex.nodeX[n], y, ex.nodeZ[n]);
			if (last.get(k) < 0) {
				last.put(k, i);
			}
		}
		return false;
	}

	private static long placeKey(FieldExplorer ex, int n) {
		return key3(ex.nodeX[n], (int) Math.floor(ex.floor[n] + 0.5), ex.nodeZ[n]);
	}

	private static long key3(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
	}

	private static long key(float t, int n) {
		return ((long) Float.floatToIntBits(t) << 32) | (n & 0xFFFFFFFFL);
	}

	private static double millisSince(long began) {
		return (System.nanoTime() - began) / 1.0e6;
	}
}
